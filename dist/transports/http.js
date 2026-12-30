import express from 'express';
import cookieParser from 'cookie-parser';
import { existsSync, statSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { Readable } from 'node:stream';
import { randomUUID, timingSafeEqual } from 'node:crypto';
import { isIP } from 'node:net';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { buildServer } from '../server.js';
import { logMcpHttpCall } from '../logging.js';
import { setActiveToolPrefs } from '../tool-descriptions.js';
import { getEffectiveToolPrefs } from '../presets-runtime.js';
import { dbPool, ensureDbReady } from '../db.js';
import { buildAdminRouter } from '../admin.js';
import { VeniceClient } from '../venice-client.js';
import { loadConfig } from '../config.js';
import { buildAuthRouter, buildDeviceRouter, isAnyGoogleSignInConfigured } from '../auth.js';
import { isS3Configured } from '../storage.js';
import { buildVoiceRouters } from '../voice/routes.js';
import { buildAgentRouters } from '../agent/routes.js';
import { buildTelegramRouter } from '../telegram/routes.js';
import { isTelegramConfigured } from '../telegram/bot.js';
import { ensureSkillsSeeded } from '../agent/skills.js';
const DEFAULT_MAX_HTTP_SESSIONS = 100;
const DEFAULT_SESSION_TTL_MS = 30 * 60 * 1000;
const MIN_EXPOSED_AUTH_TOKEN_LENGTH = 16;
export function isAuthorizedBearerHeader(header, expectedToken) {
    if (!expectedToken)
        return true;
    if (!header?.startsWith('Bearer '))
        return false;
    const actual = Buffer.from(header.slice('Bearer '.length));
    const expected = Buffer.from(expectedToken);
    return actual.length === expected.length && timingSafeEqual(actual, expected);
}
export function isLoopbackHost(host) {
    const normalized = host.trim().toLowerCase();
    if (normalized === 'localhost' || normalized.endsWith('.localhost'))
        return true;
    if (normalized === '::1' || normalized === '[::1]')
        return true;
    if (normalized === '')
        return false;
    const withoutBrackets = normalized.replace(/^\[(.*)\]$/, '$1');
    const version = isIP(withoutBrackets);
    if (version === 4) {
        const first = Number(withoutBrackets.split('.')[0]);
        return first === 127;
    }
    if (version === 6)
        return withoutBrackets === '::1';
    return false;
}
function parsePositiveInt(value, fallback) {
    const parsed = Number(value);
    return Number.isInteger(parsed) && parsed > 0 ? parsed : fallback;
}
export function validateHttpAuthConfig(host, authToken, allowUnauthenticated = process.env.VENICE_MCP_ALLOW_UNAUTHENTICATED_HTTP === '1') {
    if (isLoopbackHost(host))
        return;
    if (allowUnauthenticated)
        return;
    const token = authToken?.trim();
    if (!token) {
        throw new Error('VENICE_MCP_AUTH_TOKEN is required when HTTP mode binds to a non-loopback host. ' +
            'Set VENICE_MCP_ALLOW_UNAUTHENTICATED_HTTP=1 only behind a trusted authenticated proxy.');
    }
    if (token.length < MIN_EXPOSED_AUTH_TOKEN_LENGTH) {
        throw new Error(`VENICE_MCP_AUTH_TOKEN must be at least ${MIN_EXPOSED_AUTH_TOKEN_LENGTH} characters when HTTP mode is exposed.`);
    }
}
export function isValidSessionId(sessionId) {
    return /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(sessionId);
}
function closeTransport(transport) {
    const close = transport.close;
    if (typeof close === 'function')
        void close.call(transport);
}
/**
 * Run the server over Streamable HTTP for hosted deployments
 * (Smithery, internal Cloud Run, etc.). Sessionful.
 */
export async function runHttp(opts = {}) {
    const app = express();
    app.set('trust proxy', 1);
    app.use(cookieParser());
    app.use(express.json({ limit: '10mb' }));
    const sessions = new Map();
    const maxSessions = parsePositiveInt(process.env.VENICE_MCP_MAX_SESSIONS, DEFAULT_MAX_HTTP_SESSIONS);
    const sessionTtlMs = parsePositiveInt(process.env.VENICE_MCP_SESSION_TTL_MS, DEFAULT_SESSION_TTL_MS);
    // Boot DB & seed default Hermes skills lazily (don't delay listener if DATABASE_URL not set).
    void ensureDbReady()
        .then(() => ensureSkillsSeeded())
        .catch((err) => {
        // eslint-disable-next-line no-console
        console.error('[venice-mcp] ensureDbReady failed:', err);
    });
    const cleanupExpiredSessions = () => {
        const now = Date.now();
        for (const [sid, entry] of sessions) {
            if (now - entry.lastSeen > sessionTtlMs) {
                sessions.delete(sid);
                closeTransport(entry.transport);
            }
        }
    };
    app.get('/healthz', (_req, res) => res.json({
        ok: true,
        name: 'medha',
        version: '1.0.0',
        dbReady: dbPool() != null,
        s3Ready: isS3Configured(),
        googleAuthReady: isAnyGoogleSignInConfigured(),
        telegramReady: isTelegramConfigured(),
    }));
    const cfg = loadConfig();
    const veniceClient = new VeniceClient(cfg);
    // ─── Auth, Devices, Voice Notes, Hermes Agent, Skills, Telegram ───
    app.use('/auth', buildAuthRouter());
    app.use('/api/devices', buildDeviceRouter());
    const { recordingsRouter, notesRouter, actionItemsRouter } = buildVoiceRouters(veniceClient, cfg);
    app.use('/api/recordings', recordingsRouter);
    app.use('/api/notes', notesRouter);
    app.use('/api/action-items', actionItemsRouter);
    const { agentRouter, skillsRouter } = buildAgentRouters(veniceClient, cfg);
    app.use('/api/agent', agentRouter);
    app.use('/api/skills', skillsRouter);
    app.use('/api/telegram', buildTelegramRouter(veniceClient, cfg));
    // ─── APK downloads (serves local dist-apks/ if present, else streams from `apks` branch) ───
    app.get('/downloads/:filename', async (req, res) => {
        const allowed = new Set(['medha-wear.apk', 'medha-mobile.apk']);
        const filename = req.params.filename;
        if (!allowed.has(filename)) {
            res.status(404).json({ error: 'Unknown download artifact.' });
            return;
        }
        const localFile = join(resolve(process.env.MEDHA_APK_DIR || './dist-apks'), filename);
        if (existsSync(localFile) && statSync(localFile).isFile()) {
            res.setHeader('Content-Type', 'application/vnd.android.package-archive');
            res.download(localFile, filename);
            return;
        }
        const repo = process.env.MEDHA_RELEASE_REPO || 'vivmuk/medha-mcp';
        const upstreamUrl = `https://raw.githubusercontent.com/${repo}/apks/${filename}`;
        try {
            const upstream = await fetch(upstreamUrl, { method: req.method === 'HEAD' ? 'HEAD' : 'GET' });
            if (!upstream.ok) {
                res.status(502).json({ error: `Upstream APK unavailable (${upstream.status})` });
                return;
            }
            res.setHeader('Content-Type', 'application/vnd.android.package-archive');
            res.setHeader('Content-Disposition', `attachment; filename="${filename}"`);
            const len = upstream.headers.get('content-length');
            if (len)
                res.setHeader('Content-Length', len);
            if (req.method === 'HEAD' || !upstream.body) {
                res.status(200).end();
                return;
            }
            Readable.fromWeb(upstream.body).pipe(res);
        }
        catch (err) {
            res.status(502).json({ error: err.message });
        }
    });
    // ─── /admin  ──────────────────────────────────────────────
    // REST API (admin/*.ts) and SPA (public/index.html + assets).
    app.use('/admin/api', buildAdminRouter(veniceClient));
    const publicDir = process.env.MEDHA_PUBLIC_DIR || resolve('./public');
    const indexPath = join(publicDir, 'index.html');
    const appPath = join(publicDir, 'app.html');
    app.use('/art', express.static(join(publicDir, 'art'), { maxAge: '7d' }));
    if (existsSync(appPath) && statSync(appPath).isFile()) {
        app.get('/', (_req, res) => res.sendFile(appPath));
    }
    else {
        app.get('/', (_req, res) => res.redirect(302, '/admin'));
    }
    if (existsSync(indexPath) && statSync(indexPath).isFile()) {
        app.use('/admin/assets', express.static(join(publicDir, 'assets'), { maxAge: '1h' }));
        app.get('/admin', (_req, res) => res.sendFile(indexPath));
        app.get('/admin/', (_req, res) => res.sendFile(indexPath));
    }
    else {
        app.get('/admin', (_req, res) => {
            res.status(503).type('text/plain').send('admin SPA not built — `npm run build` and redeploy.');
        });
    }
    app.all('/mcp', async (req, res) => {
        try {
            const authToken = process.env.VENICE_MCP_AUTH_TOKEN;
            if (!isAuthorizedBearerHeader(req.header('authorization'), authToken)) {
                res.setHeader('WWW-Authenticate', 'Bearer');
                res.status(401).json({ error: 'unauthorized' });
                return;
            }
            cleanupExpiredSessions();
            const sessionHeader = req.header('mcp-session-id');
            let entry = sessionHeader ? sessions.get(sessionHeader) : undefined;
            if (sessionHeader && !isValidSessionId(sessionHeader)) {
                res.status(400).json({ error: 'invalid MCP session id' });
                return;
            }
            if (sessionHeader && !entry) {
                res.status(404).json({ error: 'unknown MCP session id; initialize a new session without the mcp-session-id header' });
                return;
            }
            if (!entry) {
                if (sessions.size >= maxSessions) {
                    res.status(503).json({ error: 'too many active MCP sessions' });
                    return;
                }
                const sessionId = randomUUID();
                // Refresh dynamic preset overlay on every new session so admin
                // edits in the last few seconds land on the new MCP session's
                // tools/list descriptions automatically.
                try {
                    setActiveToolPrefs(await getEffectiveToolPrefs());
                }
                catch (err) {
                    // eslint-disable-next-line no-console
                    console.error('[venice-mcp] failed to load dynamic presets:', err);
                }
                const newTransport = new StreamableHTTPServerTransport({
                    sessionIdGenerator: () => sessionId,
                    onsessioninitialized: (sid) => {
                        sessions.set(sid, { transport: newTransport, lastSeen: Date.now() });
                    },
                    enableJsonResponse: true,
                });
                newTransport.onclose = () => {
                    sessions.delete(sessionId);
                };
                const server = buildServer();
                await server.connect(newTransport);
                entry = { transport: newTransport, lastSeen: Date.now() };
            }
            entry.lastSeen = Date.now();
            logMcpHttpCall(req, entry.transport, async () => {
                await entry.transport.handleRequest(req, res, req.body);
            });
        }
        catch (err) {
            // eslint-disable-next-line no-console
            console.error('[venice-mcp] /mcp error', err);
            if (!res.headersSent) {
                res.status(500).json({ error: 'internal' });
            }
        }
    });
    const port = opts.port ?? Number(process.env.PORT ?? 3333);
    // Default to loopback-only for safety. Opt in to all-interfaces via VENICE_MCP_HOST=0.0.0.0
    // (useful for Docker containers and intentional LAN exposure).
    const host = opts.host ?? process.env.VENICE_MCP_HOST ?? '127.0.0.1';
    validateHttpAuthConfig(host, process.env.VENICE_MCP_AUTH_TOKEN);
    await new Promise((resolve, reject) => {
        const listener = app.listen(port, host);
        listener.once('listening', () => resolve());
        listener.once('error', reject);
    });
    // eslint-disable-next-line no-console
    console.error(`[venice-mcp] listening on http://${host}:${port}/mcp`);
    // eslint-disable-next-line no-console
    console.error(`[venice-mcp] admin SPA + API at http://${host}:${port}/admin (set ADMIN_TOKEN env to enable)`);
    if (!isLoopbackHost(host)) {
        // eslint-disable-next-line no-console
        console.error(`[venice-mcp] WARNING: bound to ${host} — server is reachable beyond loopback. Keep VENICE_MCP_AUTH_TOKEN and ADMIN_TOKEN set or use a trusted authenticated proxy.`);
    }
}
//# sourceMappingURL=http.js.map