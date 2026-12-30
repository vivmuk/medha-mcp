/**
 * REST routes for Hermes Agent threads, text/voice turns, and Skills CRUD.
 */
import express, { Router } from 'express'
import multer from 'multer'
import { randomUUID } from 'node:crypto'
import type { VeniceClient } from '../venice-client.js'
import type { Config } from '../config.js'
import { queryDb } from '../db.js'
import { requireAppAuth } from '../auth.js'
import { transcribeBuffer } from '../voice/pipeline.js'
import { runHermesTurn } from './harness.js'
import { deleteSkill, listSkills, upsertSkill } from './skills.js'

const upload = multer({
  storage: multer.memoryStorage(),
  limits: { fileSize: 20 * 1024 * 1024 },
})

export function buildAgentRouters(client: VeniceClient, cfg: Config): {
  agentRouter: Router
  skillsRouter: Router
} {
  const agentRouter = express.Router()
  agentRouter.use(requireAppAuth)

  let modelsCache: { fetchedAt: number; models: unknown[] } | null = null

  agentRouter.get('/models', async (req, res) => {
    const force = req.query.refresh === '1'
    if (!force && modelsCache && Date.now() - modelsCache.fetchedAt < 5 * 60 * 1000) {
      res.json({ models: modelsCache.models, cached: true })
      return
    }
    try {
      const resp = await client.get<{
        data?: Array<{
          id: string
          type?: string
          model_spec?: {
            name?: string
            availableContextTokens?: number
            capabilities?: {
              supportsFunctionCalling?: boolean
              supportsVision?: boolean
              supportsReasoning?: boolean
              supportsWebSearch?: boolean
            }
            pricing?: { input?: { usd?: number }; output?: { usd?: number } }
            traits?: string[]
          }
        }>
      }>('/v1/models?type=all')
      const all = (resp?.data || []).map((m) => ({
        id: m.id,
        type: m.type || 'text',
        name: m.model_spec?.name || m.id,
        contextTokens: m.model_spec?.availableContextTokens ?? null,
        supportsTools: Boolean(m.model_spec?.capabilities?.supportsFunctionCalling),
        supportsVision: Boolean(m.model_spec?.capabilities?.supportsVision),
        supportsReasoning: Boolean(m.model_spec?.capabilities?.supportsReasoning),
        traits: m.model_spec?.traits || [],
        inputUsd: m.model_spec?.pricing?.input?.usd ?? null,
        outputUsd: m.model_spec?.pricing?.output?.usd ?? null,
      }))
      // Sort text/chat models first alphabetically, then other types
      all.sort((a, b) => {
        if (a.type === 'text' && b.type !== 'text') return -1
        if (a.type !== 'text' && b.type === 'text') return 1
        return a.id.localeCompare(b.id)
      })
      modelsCache = { fetchedAt: Date.now(), models: all }
      res.json({ models: all, cached: false })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  agentRouter.get('/threads', async (_req, res) => {
    try {
      const r = await queryDb(
        `SELECT t.*,
           (SELECT COUNT(*)::int FROM agent_messages m WHERE m.thread_id = t.id) AS message_count
         FROM agent_threads t
         ORDER BY t.updated_at DESC
         LIMIT 50`
      )
      res.json({ threads: r.rows })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  agentRouter.post('/threads', express.json({ limit: '32kb' }), async (req, res) => {
    const id = randomUUID()
    const title = String(req.body?.title || 'New Conversation').slice(0, 100)
    const model = req.body?.model ? String(req.body.model) : null
    try {
      const r = await queryDb(
        `INSERT INTO agent_threads (id, title, model, source) VALUES ($1, $2, $3, 'web') RETURNING *`,
        [id, title, model]
      )
      res.status(201).json({ thread: r.rows[0] })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  agentRouter.get('/threads/:id', async (req, res) => {
    try {
      const t = await queryDb('SELECT * FROM agent_threads WHERE id = $1 LIMIT 1', [req.params.id])
      if (t.rowCount === 0) {
        res.status(404).json({ error: 'Thread not found.' })
        return
      }
      const msgs = await queryDb(
        'SELECT * FROM agent_messages WHERE thread_id = $1 ORDER BY created_at ASC LIMIT 200',
        [req.params.id]
      )
      res.json({ thread: t.rows[0], messages: msgs.rows })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  agentRouter.delete('/threads/:id', async (req, res) => {
    try {
      await queryDb('DELETE FROM agent_threads WHERE id = $1', [req.params.id])
      res.json({ ok: true })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  agentRouter.post('/message', express.json({ limit: '256kb' }), async (req, res) => {
    const body = (req.body || {}) as {
      threadId?: string
      message?: string
      model?: string
      skillSlug?: string
      source?: string
      mirrorTelegram?: boolean
      wantTts?: boolean
    }
    const message = String(body.message || '').trim()
    if (!message) {
      res.status(400).json({ error: 'message is required.' })
      return
    }
    try {
      const out = await runHermesTurn(client, cfg, {
        threadId: body.threadId,
        message,
        model: body.model,
        skillSlug: body.skillSlug,
        source: body.source || req.medhaAuth?.deviceType || 'web',
        mirrorTelegram: body.mirrorTelegram,
        wantTts: body.wantTts,
      })
      res.json({ ok: true, ...out })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  // Push-to-talk endpoint used directly by Galaxy Watch Ultra & Android Phone
  agentRouter.post('/voice', upload.single('audio'), async (req, res) => {
    const file = req.file
    if (!file || !file.buffer || file.buffer.length === 0) {
      res.status(400).json({ error: 'Missing audio file ("audio").' })
      return
    }
    const wantTts = req.query.tts === '1' || req.body?.wantTts === '1' || req.body?.wantTts === 'true'
    const source = String(req.body?.source || req.medhaAuth?.deviceType || 'wearos').slice(0, 32)
    try {
      const transcript = await transcribeBuffer(client, cfg, file.buffer, file.originalname || 'voice.wav', file.mimetype || 'audio/wav')
      if (!transcript) {
        res.status(422).json({ error: 'Could not transcribe any speech from that clip.' })
        return
      }
      const out = await runHermesTurn(client, cfg, {
        threadId: req.body?.threadId ? String(req.body.threadId) : undefined,
        message: transcript,
        model: req.body?.model ? String(req.body.model) : undefined,
        skillSlug: req.body?.skillSlug ? String(req.body.skillSlug) : undefined,
        source,
        mirrorTelegram: true,
        wantTts,
      })
      res.json({ ok: true, transcript, ...out })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  // ── /api/skills ───────────────────────────────────────────────────────
  const skillsRouter = express.Router()
  skillsRouter.use(requireAppAuth)

  skillsRouter.get('/', async (_req, res) => {
    try {
      const skills = await listSkills()
      res.json({ skills })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  skillsRouter.post('/', express.json({ limit: '128kb' }), async (req, res) => {
    const body = (req.body || {}) as { slug?: string; name?: string; description?: string; prompt_md?: string; enabled?: boolean }
    if (!body.slug || !body.name || !body.prompt_md) {
      res.status(400).json({ error: 'slug, name, and prompt_md are required.' })
      return
    }
    try {
      const skill = await upsertSkill({
        slug: body.slug,
        name: body.name,
        description: body.description || '',
        prompt_md: body.prompt_md,
        enabled: body.enabled ?? true,
      })
      res.status(201).json({ skill })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  skillsRouter.put('/:slug', express.json({ limit: '128kb' }), async (req, res) => {
    const body = (req.body || {}) as { name?: string; description?: string; prompt_md?: string; enabled?: boolean }
    if (!body.name || !body.prompt_md) {
      res.status(400).json({ error: 'name and prompt_md are required.' })
      return
    }
    try {
      const skill = await upsertSkill({
        slug: req.params.slug,
        name: body.name,
        description: body.description || '',
        prompt_md: body.prompt_md,
        enabled: body.enabled ?? true,
      })
      res.json({ skill })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  skillsRouter.delete('/:slug', async (req, res) => {
    try {
      const deleted = await deleteSkill(req.params.slug)
      if (!deleted) {
        res.status(404).json({ error: 'Skill not found.' })
        return
      }
      res.json({ ok: true })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  return { agentRouter, skillsRouter }
}
