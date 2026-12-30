/**
 * Authentication & device pairing for Medhā.
 *
 * - Web sessions: HMAC-SHA256 signed HTTP-only cookie (`medha_session`, 30-day TTL).
 * - Google OAuth 2.0: locked strictly to `ALLOWED_GOOGLE_EMAIL`.
 * - Operator fallback: `/auth/admin-login` unlocks via `ADMIN_TOKEN` or `VENICE_MCP_AUTH_TOKEN`
 *   while Google OAuth credentials are being configured.
 * - Watches / Phones: revocable per-device bearer tokens (`mdh_<64-hex>`) minted via
 *   short-lived 6-digit pairing codes (`/api/devices/pair-code` -> `/api/devices/exchange`).
 */
import express, { Router, type Request, type Response, type NextFunction } from 'express'
import { createHash, createHmac, randomBytes, randomInt, randomUUID, timingSafeEqual } from 'node:crypto'
import { dbEnabled, ensureDbReady, queryDb } from './db.js'

export const SESSION_COOKIE = 'medha_session'
const SESSION_TTL_SEC = 30 * 24 * 60 * 60 // 30 days
const PAIR_CODE_TTL_MIN = 15

export interface SessionPayload {
  uid: string
  email: string
  name: string
  avatarUrl?: string
  method: 'google' | 'admin'
  exp: number
}

export interface AuthContext {
  kind: 'session' | 'device' | 'admin'
  email: string
  name: string
  avatarUrl?: string
  deviceId?: string
  deviceType?: string
}

declare global {
  namespace Express {
    interface Request {
      medhaAuth?: AuthContext
    }
  }
}

let ephemeralSecret: string | null = null
function getSessionSecret(): string {
  const fromEnv = process.env.SESSION_SECRET?.trim() || process.env.ADMIN_TOKEN?.trim() || process.env.VENICE_MCP_AUTH_TOKEN?.trim()
  if (fromEnv) return fromEnv
  if (!ephemeralSecret) {
    ephemeralSecret = randomBytes(32).toString('hex')
    // eslint-disable-next-line no-console
    console.error('[medha-auth] WARNING: SESSION_SECRET not set; using ephemeral secret (sessions reset on restart).')
  }
  return ephemeralSecret
}

export function getAllowedEmail(): string {
  return (process.env.ALLOWED_GOOGLE_EMAIL || '').trim().toLowerCase()
}

export function isGoogleOAuthConfigured(): boolean {
  return Boolean(process.env.GOOGLE_CLIENT_ID?.trim() && process.env.GOOGLE_CLIENT_SECRET?.trim())
}

export interface FirebaseWebConfig {
  apiKey: string
  authDomain: string
  projectId: string
  appId?: string
}

export function getFirebaseWebConfig(): FirebaseWebConfig | null {
  const apiKey = process.env.FIREBASE_WEB_API_KEY?.trim()
  const authDomain = process.env.FIREBASE_AUTH_DOMAIN?.trim()
  const projectId = process.env.FIREBASE_PROJECT_ID?.trim()
  const appId = process.env.FIREBASE_APP_ID?.trim()
  if (!apiKey || !authDomain || !projectId) return null
  return { apiKey, authDomain, projectId, ...(appId ? { appId } : {}) }
}

export function isFirebaseAuthConfigured(): boolean {
  return getFirebaseWebConfig() != null
}

export function isAnyGoogleSignInConfigured(): boolean {
  return isGoogleOAuthConfigured() || isFirebaseAuthConfigured()
}

function getAppPublicUrl(req: Request): string {
  const explicit = process.env.APP_PUBLIC_URL?.trim().replace(/\/+$/, '')
  if (explicit) return explicit
  const proto = (req.header('x-forwarded-proto') || req.protocol || 'http').split(',')[0].trim()
  const host = req.header('x-forwarded-host') || req.header('host') || 'localhost:3333'
  return `${proto}://${host}`
}

export function hashDeviceToken(raw: string): string {
  return createHash('sha256').update(raw).digest('hex')
}

function safeEqualString(a: string, b: string): boolean {
  const ba = Buffer.from(a)
  const bb = Buffer.from(b)
  return ba.length === bb.length && timingSafeEqual(ba, bb)
}

export function signSessionToken(payload: SessionPayload): string {
  const body = Buffer.from(JSON.stringify(payload), 'utf8').toString('base64url')
  const sig = createHmac('sha256', getSessionSecret()).update(body).digest('base64url')
  return `${body}.${sig}`
}

export function verifySessionToken(token: string | undefined): SessionPayload | null {
  if (!token) return null
  const parts = token.split('.')
  if (parts.length !== 2) return null
  const [body, sig] = parts
  const expected = createHmac('sha256', getSessionSecret()).update(body).digest('base64url')
  if (!safeEqualString(sig, expected)) return null
  try {
    const parsed = JSON.parse(Buffer.from(body, 'base64url').toString('utf8')) as SessionPayload
    if (!parsed || typeof parsed.exp !== 'number' || parsed.exp < Math.floor(Date.now() / 1000)) {
      return null
    }
    return parsed
  } catch {
    return null
  }
}

export function generatePairingCode(): string {
  return String(randomInt(0, 1_000_000)).padStart(6, '0')
}

function isCookieSecure(req: Request): boolean {
  const proto = (req.header('x-forwarded-proto') || req.protocol || 'http').split(',')[0].trim()
  return proto === 'https' || process.env.APP_PUBLIC_URL?.startsWith('https://') === true
}

function setSessionCookie(req: Request, res: Response, token: string): void {
  res.cookie(SESSION_COOKIE, token, {
    httpOnly: true,
    sameSite: 'lax',
    secure: isCookieSecure(req),
    maxAge: SESSION_TTL_SEC * 1000,
    path: '/',
  })
}

export async function resolveAuth(req: Request): Promise<AuthContext | null> {
  // 1. Check signed session cookie
  const cookieToken = (req as Request & { cookies?: Record<string, string> }).cookies?.[SESSION_COOKIE]
  const sess = verifySessionToken(cookieToken)
  if (sess) {
    return {
      kind: 'session',
      email: sess.email,
      name: sess.name,
      avatarUrl: sess.avatarUrl,
    }
  }

  // 2. Check Authorization: Bearer <token>
  const authHeader = req.header('authorization') || ''
  if (authHeader.toLowerCase().startsWith('bearer ')) {
    const raw = authHeader.slice(7).trim()
    if (!raw) return null

    const adminToken = process.env.ADMIN_TOKEN?.trim()
    const mcpToken = process.env.VENICE_MCP_AUTH_TOKEN?.trim()
    if ((adminToken && safeEqualString(raw, adminToken)) || (mcpToken && safeEqualString(raw, mcpToken))) {
      return {
        kind: 'admin',
        email: getAllowedEmail() || 'operator@medha.local',
        name: 'Operator',
      }
    }

    // Check paired device token in Postgres
    if (raw.startsWith('mdh_') && dbEnabled()) {
      try {
        await ensureDbReady()
        const hash = hashDeviceToken(raw)
        const r = await queryDb<{ id: string; name: string; device_type: string }>(
          `SELECT id, name, device_type FROM device_tokens
           WHERE token_hash = $1 AND revoked_at IS NULL
           LIMIT 1`,
          [hash]
        )
        if (r.rows[0]) {
          // Best-effort last_used_at update
          void queryDb('UPDATE device_tokens SET last_used_at = now() WHERE id = $1', [r.rows[0].id]).catch(() => {})
          return {
            kind: 'device',
            email: getAllowedEmail() || 'owner@medha.local',
            name: r.rows[0].name,
            deviceId: r.rows[0].id,
            deviceType: r.rows[0].device_type,
          }
        }
      } catch {
        return null
      }
    }
  }

  return null
}

export async function requireAppAuth(req: Request, res: Response, next: NextFunction): Promise<void> {
  const auth = await resolveAuth(req)
  if (!auth) {
    res.status(401).json({
      error: 'Authentication required. Sign in with Google or pair your device.',
      googleOAuthConfigured: isGoogleOAuthConfigured(),
    })
    return
  }
  req.medhaAuth = auth
  next()
}

const oauthStates = new Map<string, number>()
function cleanupOAuthStates(): void {
  const now = Date.now()
  for (const [k, exp] of oauthStates) {
    if (exp < now) oauthStates.delete(k)
  }
}

export function buildAuthRouter(): Router {
  const r = express.Router()
  r.use(express.json({ limit: '64kb' }))

  r.get('/me', async (req, res) => {
    const auth = await resolveAuth(req)
    res.json({
      authenticated: Boolean(auth),
      user: auth,
      googleOAuthConfigured: isGoogleOAuthConfigured(),
      firebaseAuthConfig: getFirebaseWebConfig(),
      googleSignInReady: isAnyGoogleSignInConfigured(),
      allowedEmail: getAllowedEmail() || null,
      adminTokenConfigured: Boolean(process.env.ADMIN_TOKEN || process.env.VENICE_MCP_AUTH_TOKEN),
      dbConfigured: dbEnabled(),
    })
  })

  r.post('/firebase', async (req, res) => {
    const fbCfg = getFirebaseWebConfig()
    if (!fbCfg) {
      res.status(503).json({ error: 'Firebase Google Sign-In not configured.' })
      return
    }
    const idToken = String((req.body as { idToken?: string } | undefined)?.idToken || '').trim()
    if (!idToken || idToken.split('.').length !== 3) {
      res.status(400).json({ error: 'Invalid ID token.' })
      return
    }
    try {
      // Check JWT aud/iss/exp before calling Identity Toolkit accounts:lookup
      const claims = JSON.parse(Buffer.from(idToken.split('.')[1], 'base64url').toString('utf8')) as {
        aud?: string
        iss?: string
        exp?: number
        sub?: string
      }
      if (
        claims.aud !== fbCfg.projectId ||
        claims.iss !== `https://securetoken.google.com/${fbCfg.projectId}` ||
        typeof claims.exp !== 'number' ||
        claims.exp < Math.floor(Date.now() / 1000)
      ) {
        res.status(401).json({ error: 'Token audience, issuer, or expiry mismatch.' })
        return
      }

      // Cryptographically verify token + revocation status via Google Identity Toolkit
      const verifyResp = await fetch(
        `https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=${encodeURIComponent(fbCfg.apiKey)}`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ idToken }),
        }
      )
      if (!verifyResp.ok) {
        res.status(401).json({ error: 'Google token verification failed.' })
        return
      }
      const data = (await verifyResp.json()) as {
        users?: Array<{
          localId?: string
          email?: string
          emailVerified?: boolean
          displayName?: string
          photoUrl?: string
        }>
      }
      const fbUser = data.users?.[0]
      const email = (fbUser?.email || '').trim().toLowerCase()
      if (!fbUser || !fbUser.emailVerified || !email) {
        res.status(401).json({ error: 'Google account email is not verified.' })
        return
      }
      const allowed = getAllowedEmail()
      if (allowed && email !== allowed) {
        res.status(403).json({
          error: `Access restricted to ${allowed}. Signed in as ${email}.`,
        })
        return
      }

      const uid = randomUUID()
      if (dbEnabled()) {
        try {
          await queryDb(
            `INSERT INTO app_users (id, google_sub, email, name, avatar_url, last_login_at)
             VALUES ($1, $2, $3, $4, $5, now())
             ON CONFLICT (email) DO UPDATE SET
               google_sub = EXCLUDED.google_sub,
               name = EXCLUDED.name,
               avatar_url = EXCLUDED.avatar_url,
               last_login_at = now()`,
            [uid, fbUser.localId || claims.sub || null, email, fbUser.displayName || email, fbUser.photoUrl || null]
          )
        } catch (err) {
          // eslint-disable-next-line no-console
          console.error('[medha-auth] app_users upsert warning:', (err as Error).message)
        }
      }

      const signed = signSessionToken({
        uid: fbUser.localId || claims.sub || uid,
        email,
        name: fbUser.displayName || email,
        avatarUrl: fbUser.photoUrl,
        method: 'google',
        exp: Math.floor(Date.now() / 1000) + SESSION_TTL_SEC,
      })
      setSessionCookie(req, res, signed)
      res.json({
        ok: true,
        user: {
          kind: 'session',
          email,
          name: fbUser.displayName || email,
          avatarUrl: fbUser.photoUrl,
        },
      })
    } catch (err) {
      // eslint-disable-next-line no-console
      console.error('[medha-auth] /auth/firebase error:', err)
      res.status(401).json({ error: 'Failed to verify Google Sign-In token.' })
    }
  })

  r.get('/google', (req, res) => {
    if (!isGoogleOAuthConfigured()) {
      res.status(503).json({
        error: 'Google OAuth not configured yet. Set GOOGLE_CLIENT_ID and GOOGLE_CLIENT_SECRET in Railway.',
      })
      return
    }
    cleanupOAuthStates()
    const state = randomBytes(24).toString('base64url')
    oauthStates.set(state, Date.now() + 10 * 60 * 1000)

    const redirectUri = `${getAppPublicUrl(req)}/auth/google/callback`
    const params = new URLSearchParams({
      client_id: process.env.GOOGLE_CLIENT_ID!.trim(),
      redirect_uri: redirectUri,
      response_type: 'code',
      scope: 'openid email profile',
      state,
      prompt: 'select_account',
      access_type: 'online',
    })
    res.redirect(302, `https://accounts.google.com/o/oauth2/v2/auth?${params.toString()}`)
  })

  r.get('/google/callback', async (req, res) => {
    const code = String(req.query.code || '')
    const state = String(req.query.state || '')
    const errParam = String(req.query.error || '')

    if (errParam) {
      res.redirect(302, `/?auth_error=${encodeURIComponent(errParam)}`)
      return
    }
    cleanupOAuthStates()
    const exp = oauthStates.get(state)
    oauthStates.delete(state)
    if (!code || !exp || exp < Date.now()) {
      res.redirect(302, '/?auth_error=invalid_state')
      return
    }

    try {
      const redirectUri = `${getAppPublicUrl(req)}/auth/google/callback`
      const tokenResp = await fetch('https://oauth2.googleapis.com/token', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({
          code,
          client_id: process.env.GOOGLE_CLIENT_ID!.trim(),
          client_secret: process.env.GOOGLE_CLIENT_SECRET!.trim(),
          redirect_uri: redirectUri,
          grant_type: 'authorization_code',
        }),
      })
      if (!tokenResp.ok) {
        const body = await tokenResp.text().catch(() => '')
        // eslint-disable-next-line no-console
        console.error('[medha-auth] Google token exchange failed:', tokenResp.status, body.slice(0, 300))
        res.redirect(302, '/?auth_error=token_exchange_failed')
        return
      }
      const tokenData = (await tokenResp.json()) as { access_token?: string }
      if (!tokenData.access_token) {
        res.redirect(302, '/?auth_error=no_access_token')
        return
      }

      const infoResp = await fetch('https://www.googleapis.com/oauth2/v3/userinfo', {
        headers: { Authorization: `Bearer ${tokenData.access_token}` },
      })
      if (!infoResp.ok) {
        res.redirect(302, '/?auth_error=userinfo_failed')
        return
      }
      const info = (await infoResp.json()) as {
        sub?: string
        email?: string
        email_verified?: boolean
        name?: string
        picture?: string
      }

      const email = (info.email || '').trim().toLowerCase()
      const allowed = getAllowedEmail()
      if (!info.email_verified || !email) {
        res.redirect(302, '/?auth_error=unverified_email')
        return
      }
      if (allowed && email !== allowed) {
        res.status(403).type('html').send(
          `<!doctype html><html><body style="font-family:system-ui;padding:40px;text-align:center;background:#f1ecf8;color:#1a3a52">` +
          `<h2>Access Restricted</h2><p>This Medhā instance is locked to the owner account. Signed in as <b>${email.replace(/[<>&]/g, '')}</b>.</p>` +
          `<p><a href="/auth/logout">Sign out</a></p></body></html>`
        )
        return
      }

      const uid = randomUUID()
      if (dbEnabled()) {
        try {
          await queryDb(
            `INSERT INTO app_users (id, google_sub, email, name, avatar_url, last_login_at)
             VALUES ($1, $2, $3, $4, $5, now())
             ON CONFLICT (email) DO UPDATE SET
               google_sub = EXCLUDED.google_sub,
               name = EXCLUDED.name,
               avatar_url = EXCLUDED.avatar_url,
               last_login_at = now()`,
            [uid, info.sub || null, email, info.name || email, info.picture || null]
          )
        } catch (err) {
          // eslint-disable-next-line no-console
          console.error('[medha-auth] app_users upsert warning:', (err as Error).message)
        }
      }

      const signed = signSessionToken({
        uid: info.sub || uid,
        email,
        name: info.name || email,
        avatarUrl: info.picture,
        method: 'google',
        exp: Math.floor(Date.now() / 1000) + SESSION_TTL_SEC,
      })
      setSessionCookie(req, res, signed)
      res.redirect(302, '/')
    } catch (err) {
      // eslint-disable-next-line no-console
      console.error('[medha-auth] callback error:', err)
      res.redirect(302, '/?auth_error=oauth_error')
    }
  })

  r.post('/admin-login', (req, res) => {
    const token = String((req.body as { token?: string } | undefined)?.token || '').trim()
    const adminToken = process.env.ADMIN_TOKEN?.trim()
    const mcpToken = process.env.VENICE_MCP_AUTH_TOKEN?.trim()
    if (!adminToken && !mcpToken) {
      res.status(503).json({ error: 'No operator token configured (set ADMIN_TOKEN or GOOGLE_CLIENT_ID).' })
      return
    }
    const ok =
      (adminToken && safeEqualString(token, adminToken)) ||
      (mcpToken && safeEqualString(token, mcpToken))
    if (!ok) {
      res.status(401).json({ error: 'Invalid operator token.' })
      return
    }
    const email = getAllowedEmail() || 'operator@medha.local'
    const signed = signSessionToken({
      uid: 'operator',
      email,
      name: 'Operator',
      method: 'admin',
      exp: Math.floor(Date.now() / 1000) + SESSION_TTL_SEC,
    })
    setSessionCookie(req, res, signed)
    res.json({ ok: true, user: { email, name: 'Operator', kind: 'admin' } })
  })

  r.post('/logout', (_req, res) => {
    res.clearCookie(SESSION_COOKIE, { path: '/' })
    res.json({ ok: true })
  })

  r.get('/logout', (_req, res) => {
    res.clearCookie(SESSION_COOKIE, { path: '/' })
    res.redirect(302, '/')
  })

  return r
}

export function buildDeviceRouter(): Router {
  const r = express.Router()
  r.use(express.json({ limit: '64kb' }))

  // Mint a device token directly from an already Google-authenticated browser session
  // (used by the native Android app's "Sign in with Google" deep-link flow).
  r.post('/mint-self', requireAppAuth, async (req, res) => {
    const body = (req.body || {}) as { device_name?: string; device_type?: string }
    const deviceType = String(body.device_type || 'android').slice(0, 32)
    const deviceName = String(body.device_name || (deviceType === 'wearos' ? 'Galaxy Watch Ultra' : 'Android Phone')).slice(0, 80)
    try {
      const rawToken = `mdh_${randomBytes(32).toString('hex')}`
      const tokenHash = hashDeviceToken(rawToken)
      const tokenPrefix = rawToken.slice(0, 12)
      const deviceId = randomUUID()
      await queryDb(
        `INSERT INTO device_tokens (id, name, device_type, token_hash, token_prefix)
         VALUES ($1, $2, $3, $4, $5)`,
        [deviceId, deviceName, deviceType, tokenHash, tokenPrefix]
      )
      res.json({
        token: rawToken,
        deviceId,
        deviceName,
        deviceType,
        serverUrl: getAppPublicUrl(req),
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  // Generate a 6-digit pairing code (authenticated user or paired mobile phone can generate one for a watch).
  r.post('/pair-code', requireAppAuth, async (req, res) => {
    const body = (req.body || {}) as { device_type?: string; device_name?: string }
    const deviceType = String(body.device_type || 'wearos').slice(0, 32)
    const deviceName = body.device_name ? String(body.device_name).slice(0, 80) : null
    try {
      // Purge expired codes
      await queryDb('DELETE FROM pairing_codes WHERE expires_at < now()')
      let code = generatePairingCode()
      for (let i = 0; i < 5; i++) {
        const existing = await queryDb('SELECT code FROM pairing_codes WHERE code = $1', [code])
        if (existing.rowCount === 0) break
        code = generatePairingCode()
      }
      const expiresAt = new Date(Date.now() + PAIR_CODE_TTL_MIN * 60 * 1000)
      await queryDb(
        `INSERT INTO pairing_codes (code, device_type, device_name, expires_at)
         VALUES ($1, $2, $3, $4)`,
        [code, deviceType, deviceName, expiresAt]
      )
      res.json({
        code,
        deviceType,
        deviceName,
        expiresAt: expiresAt.toISOString(),
        ttlMinutes: PAIR_CODE_TTL_MIN,
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  // Public exchange endpoint used by Galaxy Watch Ultra / Android app to trade 6-digit code for bearer token.
  r.post('/exchange', async (req, res) => {
    const body = (req.body || {}) as { code?: string; device_name?: string; device_type?: string }
    const code = String(body.code || '').replace(/\s+/g, '')
    if (!/^\d{6}$/.test(code)) {
      res.status(400).json({ error: 'Enter the 6-digit pairing code.' })
      return
    }
    try {
      const found = await queryDb<{ code: string; device_type: string; device_name: string | null; expires_at: Date; consumed_at: Date | null }>(
        `SELECT code, device_type, device_name, expires_at, consumed_at
         FROM pairing_codes WHERE code = $1 LIMIT 1`,
        [code]
      )
      const row = found.rows[0]
      if (!row || row.consumed_at || new Date(row.expires_at).getTime() < Date.now()) {
        res.status(401).json({ error: 'Pairing code is invalid or expired. Generate a fresh code in Watch & Setup.' })
        return
      }
      const consumed = await queryDb(
        `UPDATE pairing_codes SET consumed_at = now()
         WHERE code = $1 AND consumed_at IS NULL AND expires_at > now()`,
        [code]
      )
      if (consumed.rowCount === 0) {
        res.status(401).json({ error: 'Pairing code already used.' })
        return
      }

      const rawToken = `mdh_${randomBytes(32).toString('hex')}`
      const tokenHash = hashDeviceToken(rawToken)
      const tokenPrefix = rawToken.slice(0, 12)
      const deviceId = randomUUID()
      const deviceType = String(body.device_type || row.device_type || 'wearos').slice(0, 32)
      const deviceName = String(body.device_name || row.device_name || (deviceType === 'wearos' ? 'Galaxy Watch Ultra' : 'Android Phone')).slice(0, 80)

      await queryDb(
        `INSERT INTO device_tokens (id, name, device_type, token_hash, token_prefix)
         VALUES ($1, $2, $3, $4, $5)`,
        [deviceId, deviceName, deviceType, tokenHash, tokenPrefix]
      )

      res.json({
        token: rawToken,
        deviceId,
        deviceName,
        deviceType,
        allowedEmail: getAllowedEmail() || null,
        serverUrl: getAppPublicUrl(req),
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  r.get('/', requireAppAuth, async (_req, res) => {
    try {
      const r2 = await queryDb(
        `SELECT id, name, device_type, token_prefix, last_used_at, created_at, revoked_at
         FROM device_tokens ORDER BY created_at DESC`
      )
      res.json({ devices: r2.rows })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  r.delete('/:id', requireAppAuth, async (req, res) => {
    try {
      const r2 = await queryDb(
        `UPDATE device_tokens SET revoked_at = now() WHERE id = $1 AND revoked_at IS NULL`,
        [req.params.id]
      )
      if (r2.rowCount === 0) {
        res.status(404).json({ error: 'Device not found or already revoked.' })
        return
      }
      res.json({ ok: true })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  return r
}
