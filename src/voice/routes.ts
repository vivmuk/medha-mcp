/**
 * REST routes for chunked voice recordings, notes timeline, memories/RAG,
 * audio streaming (with HTTP Range support), and action items.
 */
import express, { Router, type Request, type Response } from 'express'
import multer from 'multer'
import { randomUUID } from 'node:crypto'
import type { VeniceClient } from '../venice-client.js'
import type { Config } from '../config.js'
import { queryDb } from '../db.js'
import { requireAppAuth } from '../auth.js'
import { deleteAudio, getAudioStream, putAudio } from '../storage.js'
import {
  computeEmbedding,
  cosineSimilarity,
  enrichTranscript,
  finalizeRecording,
  getAgentModel,
  storeNoteEmbedding,
  transcribeBuffer,
  transcribeChunkInBackground,
} from './pipeline.js'

const upload = multer({
  storage: multer.memoryStorage(),
  limits: { fileSize: 30 * 1024 * 1024 }, // 30 MB per chunk / single-shot upload
})

function safeExt(mime: string): string {
  const m = mime.toLowerCase()
  if (m.includes('wav')) return 'wav'
  if (m.includes('mp4') || m.includes('m4a')) return 'm4a'
  if (m.includes('ogg') || m.includes('opus')) return 'ogg'
  if (m.includes('mpeg') || m.includes('mp3')) return 'mp3'
  if (m.includes('webm')) return 'webm'
  return 'wav'
}

export function buildVoiceRouters(client: VeniceClient, cfg: Config): {
  recordingsRouter: Router
  notesRouter: Router
  actionItemsRouter: Router
} {
  // ── /api/recordings ───────────────────────────────────────────────────
  const recordingsRouter = express.Router()
  recordingsRouter.use(requireAppAuth)

  recordingsRouter.post('/start', express.json({ limit: '64kb' }), async (req, res) => {
    const body = (req.body || {}) as {
      source?: string
      mode?: string
      title?: string
      device_name?: string
    }
    const id = randomUUID()
    const source = String(body.source || req.medhaAuth?.deviceType || 'wearos').slice(0, 32)
    const mode = ['note', 'meeting', 'journal', 'agent'].includes(String(body.mode || ''))
      ? String(body.mode)
      : 'note'
    const title = body.title ? String(body.title).slice(0, 140) : 'Untitled Recording'
    const meta = body.device_name ? { device_name: String(body.device_name).slice(0, 80) } : {}
    try {
      await queryDb(
        `INSERT INTO voice_notes (id, title, status, source, mode, metadata_json)
         VALUES ($1, $2, 'recording', $3, $4, $5::jsonb)`,
        [id, title, source, mode, JSON.stringify(meta)]
      )
      res.json({
        id,
        status: 'recording',
        source,
        mode,
        maxDurationSec: 3600,
        chunkSec: 60,
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  recordingsRouter.post('/:id/chunk', upload.single('audio'), async (req: Request, res: Response) => {
    const noteId = req.params.id
    const file = req.file
    if (!file || !file.buffer || file.buffer.length === 0) {
      res.status(400).json({ error: 'Missing audio file field ("audio").' })
      return
    }
    const seq = Math.max(0, Math.floor(Number(req.body?.seq ?? 0)))
    const durationSec = Math.max(0, Math.floor(Number(req.body?.duration_sec ?? 60)))
    const mimeType = (file.mimetype || 'audio/wav').split(';')[0].trim()
    const ext = safeExt(mimeType)
    const storageKey = `recordings/${noteId}/chunk_${String(seq).padStart(4, '0')}.${ext}`

    try {
      const exists = await queryDb('SELECT id FROM voice_notes WHERE id = $1 LIMIT 1', [noteId])
      if (exists.rowCount === 0) {
        res.status(404).json({ error: 'Recording session not found.' })
        return
      }

      await putAudio(storageKey, file.buffer, mimeType)

      const inserted = await queryDb<{ id: number }>(
        `INSERT INTO audio_chunks (note_id, seq, storage_key, mime_type, duration_sec, byte_size, status)
         VALUES ($1, $2, $3, $4, $5, $6, 'uploaded')
         ON CONFLICT (note_id, seq) DO UPDATE SET
           storage_key = EXCLUDED.storage_key,
           mime_type = EXCLUDED.mime_type,
           duration_sec = EXCLUDED.duration_sec,
           byte_size = EXCLUDED.byte_size,
           status = 'uploaded',
           error_message = NULL
         RETURNING id`,
        [noteId, seq, storageKey, mimeType, durationSec, file.buffer.length]
      )
      const chunkId = inserted.rows[0].id

      await queryDb(
        `UPDATE voice_notes SET
           duration_sec = GREATEST(duration_sec, (SELECT COALESCE(SUM(duration_sec), 0) FROM audio_chunks WHERE note_id = $1)),
           audio_bytes = (SELECT COALESCE(SUM(byte_size), 0) FROM audio_chunks WHERE note_id = $1),
           updated_at = now()
         WHERE id = $1`,
        [noteId]
      )

      const countRes = await queryDb<{ cnt: string }>('SELECT COUNT(*)::text AS cnt FROM audio_chunks WHERE note_id = $1', [noteId])
      const chunkCount = Number(countRes.rows[0]?.cnt || 1)

      // Incremental background STT so finish is near-instant even for a 60-minute recording!
      void transcribeChunkInBackground(chunkId, storageKey, mimeType, file.buffer, client, cfg).catch(() => {})

      res.json({
        ok: true,
        noteId,
        chunkId,
        seq,
        byteSize: file.buffer.length,
        chunkCount,
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  recordingsRouter.post('/:id/bookmark', express.json({ limit: '32kb' }), async (req, res) => {
    const noteId = req.params.id
    const offsetSec = Math.max(0, Math.floor(Number(req.body?.offset_sec ?? 0)))
    const label = String(req.body?.label || 'Highlight').trim().slice(0, 120) || 'Highlight'
    try {
      const r = await queryDb(
        `INSERT INTO note_bookmarks (note_id, offset_sec, label)
         VALUES ($1, $2, $3) RETURNING *`,
        [noteId, offsetSec, label]
      )
      res.json({ ok: true, bookmark: r.rows[0] })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  recordingsRouter.post('/:id/finish', express.json({ limit: '32kb' }), async (req, res) => {
    const noteId = req.params.id
    const durationSec = req.body?.duration_sec != null ? Number(req.body.duration_sec) : undefined
    const title = req.body?.title ? String(req.body.title).slice(0, 140) : undefined
    const wantTts = Boolean(req.body?.want_tts)
    try {
      const result = await finalizeRecording(noteId, client, cfg, { durationSec, title, wantTts })
      res.json({
        ok: true,
        note: result.note,
        actionItems: result.actionItems,
        agentReply: result.agentReply ?? null,
        ttsAudioBase64: result.ttsAudioBase64 ?? null,
      })
    } catch (err) {
      // eslint-disable-next-line no-console
      console.error('[medha-voice] finish error:', err)
      res.status(500).json({ error: (err as Error).message })
    }
  })

  // Single-shot audio ingest (used by browser quick recorder, phone share, or simple clients).
  recordingsRouter.post('/ingest', upload.single('audio'), async (req, res) => {
    const file = req.file
    if (!file || !file.buffer || file.buffer.length === 0) {
      res.status(400).json({ error: 'Missing audio file field ("audio").' })
      return
    }
    const id = randomUUID()
    const source = String(req.body?.source || req.medhaAuth?.deviceType || 'web').slice(0, 32)
    const mode = ['note', 'meeting', 'journal', 'agent'].includes(String(req.body?.mode || ''))
      ? String(req.body.mode)
      : 'note'
    const durationSec = Math.max(0, Math.floor(Number(req.body?.duration_sec ?? 0)))
    const title = req.body?.title ? String(req.body.title).slice(0, 140) : undefined
    const wantTts = req.body?.want_tts === '1' || req.body?.want_tts === 'true'
    const mimeType = (file.mimetype || 'audio/webm').split(';')[0].trim()
    const ext = safeExt(mimeType)
    const storageKey = `recordings/${id}/chunk_0000.${ext}`

    try {
      await putAudio(storageKey, file.buffer, mimeType)
      await queryDb(
        `INSERT INTO voice_notes (id, title, status, source, mode, duration_sec, audio_key, audio_mime, audio_bytes)
         VALUES ($1, $2, 'processing', $3, $4, $5, $6, $7, $8)`,
        [id, title || 'Processing Recording…', source, mode, durationSec, storageKey, mimeType, file.buffer.length]
      )
      const transcript = await transcribeBuffer(client, cfg, file.buffer, `recording.${ext}`, mimeType)
      await queryDb(
        `INSERT INTO audio_chunks (note_id, seq, storage_key, mime_type, duration_sec, byte_size, transcript_text, status)
         VALUES ($1, 0, $2, $3, $4, $5, $6, 'transcribed')`,
        [id, storageKey, mimeType, durationSec, file.buffer.length, transcript]
      )
      const result = await finalizeRecording(id, client, cfg, { durationSec, title, wantTts })
      res.json({
        ok: true,
        note: result.note,
        actionItems: result.actionItems,
        agentReply: result.agentReply ?? null,
        ttsAudioBase64: result.ttsAudioBase64 ?? null,
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  // ── /api/notes ────────────────────────────────────────────────────────
  const notesRouter = express.Router()
  notesRouter.use(requireAppAuth)

  notesRouter.get('/memories', async (_req, res) => {
    try {
      const notesRes = await queryDb<{
        id: string
        title: string
        summary: string
        category: string
        sentiment: string
        duration_sec: number
        created_at: Date
      }>(
        `SELECT id, title, summary, category, sentiment, duration_sec, created_at
         FROM voice_notes
         ORDER BY created_at DESC
         LIMIT 5000`
      )
      const notes = notesRes.rows
      const byDay: Record<string, number> = {}
      const byCategory: Record<string, number> = {}
      let totalDurationSec = 0
      const now = new Date()
      const todayKey = now.toISOString().slice(0, 10)
      const onThisDay: typeof notes = []

      for (const n of notes) {
        const d = new Date(n.created_at)
        const key = d.toISOString().slice(0, 10)
        byDay[key] = (byDay[key] || 0) + 1
        byCategory[n.category || 'Personal'] = (byCategory[n.category || 'Personal'] || 0) + 1
        totalDurationSec += Number(n.duration_sec || 0)
        if (d.getMonth() === now.getMonth() && d.getDate() === now.getDate() && d.getFullYear() < now.getFullYear()) {
          onThisDay.push(n)
        }
      }

      // Compute current & longest daily streaks
      const sortedDays = Object.keys(byDay).sort()
      let longest = 0
      let run = 0
      let prevMs = 0
      for (const day of sortedDays) {
        const ms = Date.parse(`${day}T00:00:00Z`)
        if (prevMs && ms - prevMs === 86_400_000) run += 1
        else run = 1
        if (run > longest) longest = run
        prevMs = ms
      }
      let current = 0
      const cursor = new Date(`${todayKey}T00:00:00Z`)
      if (!byDay[todayKey]) cursor.setUTCDate(cursor.getUTCDate() - 1)
      while (byDay[cursor.toISOString().slice(0, 10)]) {
        current += 1
        cursor.setUTCDate(cursor.getUTCDate() - 1)
      }

      const openTasksRes = await queryDb<{ cnt: string }>('SELECT COUNT(*)::text AS cnt FROM action_items WHERE completed = FALSE')

      res.json({
        totalNotes: notes.length,
        totalDurationSec,
        totalDays: sortedDays.length,
        openActionItems: Number(openTasksRes.rows[0]?.cnt || 0),
        streaks: { current, longest, recordedToday: Boolean(byDay[todayKey]) },
        byDay,
        byCategory,
        onThisDay,
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.get('/export', async (req, res) => {
    const format = String(req.query.format || 'markdown').toLowerCase()
    try {
      const notes = (await queryDb<Record<string, unknown>>('SELECT * FROM voice_notes ORDER BY created_at DESC LIMIT 2000')).rows
      const tasks = (await queryDb<Record<string, unknown>>('SELECT * FROM action_items ORDER BY created_at DESC LIMIT 5000')).rows
      if (format === 'json') {
        res.setHeader('Content-Disposition', 'attachment; filename="medha-voice-notes.json"')
        res.json({ exportedAt: new Date().toISOString(), notes, actionItems: tasks })
        return
      }
      const md = [
        `# Medhā Voice Notes Export`,
        `Exported: ${new Date().toISOString()} · Notes: ${notes.length}`,
        '',
        ...notes.map((n) => {
          const items = tasks.filter((t) => t.note_id === n.id)
          const lines = [
            `## ${n.title || 'Untitled'}`,
            `*${new Date(String(n.created_at)).toISOString()} · ${n.category} · ${n.source} · ${n.duration_sec}s*`,
            '',
            n.summary ? `> ${n.summary}\n` : '',
            String(n.polished_text || n.raw_transcript || ''),
          ]
          if (items.length) {
            lines.push('', '### Action Items')
            for (const it of items) {
              lines.push(`- [${it.completed ? 'x' : ' '}] ${it.text}`)
            }
          }
          lines.push('', '---', '')
          return lines.join('\n')
        }),
      ].join('\n')
      res.setHeader('Content-Type', 'text/markdown; charset=utf-8')
      res.setHeader('Content-Disposition', 'attachment; filename="medha-voice-notes.md"')
      res.send(md)
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.get('/', async (req, res) => {
    const q = String(req.query.q || '').trim()
    const semantic = req.query.semantic === '1' || req.query.semantic === 'true'
    const category = String(req.query.category || '').trim()
    const sentiment = String(req.query.sentiment || '').trim()
    const tag = String(req.query.tag || '').trim().toLowerCase()
    const source = String(req.query.source || '').trim()
    const limit = Math.min(Math.max(Number(req.query.limit || 100), 1), 500)

    try {
      const where: string[] = []
      const params: unknown[] = []
      let p = 1
      if (category && category !== 'all') { where.push(`n.category = $${p++}`); params.push(category) }
      if (sentiment && sentiment !== 'all') { where.push(`n.sentiment = $${p++}`); params.push(sentiment) }
      if (source && source !== 'all') { where.push(`n.source = $${p++}`); params.push(source) }
      if (tag) { where.push(`$${p++} = ANY(n.tags)`); params.push(tag) }
      if (q && !semantic) {
        where.push(`(n.title ILIKE $${p} OR n.summary ILIKE $${p} OR n.polished_text ILIKE $${p} OR n.raw_transcript ILIKE $${p})`)
        params.push(`%${q}%`)
        p++
      }

      const sql = `
        SELECT n.*,
          COALESCE((SELECT COUNT(*)::int FROM audio_chunks c WHERE c.note_id = n.id), 0) AS chunk_count,
          COALESCE((SELECT COUNT(*)::int FROM action_items a WHERE a.note_id = n.id AND a.completed = FALSE), 0) AS open_tasks
        FROM voice_notes n
        ${where.length ? 'WHERE ' + where.join(' AND ') : ''}
        ORDER BY n.created_at DESC
        LIMIT ${limit}
      `
      let notes = (await queryDb<Record<string, unknown>>(sql, params)).rows

      if (q && semantic && notes.length > 0) {
        const qVec = await computeEmbedding(client, q)
        if (qVec) {
          const embRes = await queryDb<{ note_id: string; embedding: number[] }>(
            `SELECT note_id, embedding FROM note_embeddings WHERE note_id = ANY($1::text[])`,
            [notes.map((n) => String(n.id))]
          )
          const embMap = new Map(embRes.rows.map((e) => [e.note_id, e.embedding]))
          notes = notes
            .map((n): Record<string, unknown> => {
              const vec = embMap.get(String(n.id))
              const score = vec ? cosineSimilarity(qVec, vec) : 0
              return { ...n, similarity: Math.round(score * 1000) / 1000 }
            })
            .filter((n) => (n.similarity as number) > 0.15 || `${String(n.title ?? '')} ${String(n.summary ?? '')}`.toLowerCase().includes(q.toLowerCase()))
            .sort((a, b) => (b.similarity as number) - (a.similarity as number))
        }
      }

      res.json({ notes })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.post('/improve', express.json({ limit: '256kb' }), async (req, res) => {
    const rawText = String(req.body?.rawText || '').trim()
    if (!rawText) {
      res.status(400).json({ error: 'rawText is required.' })
      return
    }
    try {
      const enriched = await enrichTranscript(client, cfg, { transcript: rawText, mode: 'note' })
      res.json(enriched)
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.post('/', express.json({ limit: '512kb' }), async (req, res) => {
    const body = (req.body || {}) as {
      title?: string
      raw_text?: string
      text?: string
      category?: string
      tags?: string[]
      source?: string
      improve?: boolean
    }
    const text = String(body.raw_text ?? body.text ?? '').trim()
    if (!text) {
      res.status(400).json({ error: 'Note text is required.' })
      return
    }
    const id = randomUUID()
    try {
      let title = body.title?.trim() || text.slice(0, 64)
      let summary = text.slice(0, 220)
      let polished = text
      let category = body.category || 'Personal'
      let tags = Array.isArray(body.tags) ? body.tags.map((t) => String(t).toLowerCase()) : ['note']
      let entities: string[] = []
      let sentiment = 'neutral'
      let chapters: unknown[] = []
      let actionItemsSpec: Array<{ text: string; due_date?: string | null; priority?: string }> = []

      if (body.improve !== false) {
        const enr = await enrichTranscript(client, cfg, { transcript: text, hintTitle: body.title, mode: 'note' })
        title = enr.title
        summary = enr.summary
        polished = enr.polished_text
        category = body.category || enr.category
        tags = body.tags?.length ? body.tags : enr.tags
        entities = enr.entities
        sentiment = enr.sentiment
        chapters = enr.chapters
        actionItemsSpec = enr.action_items
      }

      const r = await queryDb<Record<string, unknown>>(
        `INSERT INTO voice_notes
          (id, title, status, source, mode, raw_transcript, polished_text, summary, category, tags, entities, sentiment, chapters_json)
         VALUES ($1, $2, 'ready', $3, 'note', $4, $5, $6, $7, $8::text[], $9::text[], $10, $11::jsonb)
         RETURNING *`,
        [
          id,
          title,
          String(body.source || req.medhaAuth?.deviceType || 'web').slice(0, 32),
          text,
          polished,
          summary,
          category,
          tags,
          entities,
          sentiment,
          JSON.stringify(chapters),
        ]
      )
      const insertedItems: unknown[] = []
      for (const a of actionItemsSpec) {
        const ar = await queryDb(
          `INSERT INTO action_items (note_id, text, due_date, priority) VALUES ($1, $2, $3, $4) RETURNING *`,
          [id, a.text, a.due_date || null, a.priority || 'normal']
        )
        if (ar.rows[0]) insertedItems.push(ar.rows[0])
      }
      void storeNoteEmbedding(client, id, `${title}\n${summary}\n${polished}\n${tags.join(' ')}`).catch(() => {})
      res.status(201).json({ note: r.rows[0], actionItems: insertedItems })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.post('/ask', express.json({ limit: '64kb' }), async (req, res) => {
    const question = String(req.body?.question || '').trim()
    if (!question) {
      res.status(400).json({ error: 'question is required.' })
      return
    }
    try {
      const notes = (
        await queryDb<{
          id: string
          title: string
          summary: string
          polished_text: string
          raw_transcript: string
          category: string
          created_at: Date
        }>(
          `SELECT id, title, summary, polished_text, raw_transcript, category, created_at
           FROM voice_notes WHERE status = 'ready' ORDER BY created_at DESC LIMIT 300`
        )
      ).rows

      if (notes.length === 0) {
        res.json({ answer: 'No voice notes saved yet. Record your first note on your Galaxy Watch Ultra or right here!', sources: [] })
        return
      }

      // Rank using embeddings first, fallback to keyword overlap.
      let ranked = notes.map((n) => ({ note: n, score: 0 }))
      const qVec = await computeEmbedding(client, question)
      if (qVec) {
        const embRes = await queryDb<{ note_id: string; embedding: number[] }>(
          'SELECT note_id, embedding FROM note_embeddings WHERE note_id = ANY($1::text[])',
          [notes.map((n) => n.id)]
        )
        const map = new Map(embRes.rows.map((e) => [e.note_id, e.embedding]))
        ranked = notes.map((n) => {
          const v = map.get(n.id)
          return { note: n, score: v ? cosineSimilarity(qVec, v) : 0 }
        })
      } else {
        const terms = question.toLowerCase().split(/\W+/).filter((w) => w.length > 2)
        ranked = notes.map((n) => {
          const hay = `${n.title} ${n.summary} ${n.polished_text}`.toLowerCase()
          const hits = terms.reduce((acc, t) => acc + (hay.includes(t) ? 1 : 0), 0)
          return { note: n, score: hits }
        })
      }

      ranked.sort((a, b) => b.score - a.score)
      const top = ranked.slice(0, 8).map((r) => r.note)
      const context = top
        .map(
          (n, i) =>
            `[${i + 1}] ${n.title} (${new Date(n.created_at).toISOString().slice(0, 10)} · ${n.category})\n${n.summary || ''}\n${(n.polished_text || n.raw_transcript || '').slice(0, 1200)}`
        )
        .join('\n\n---\n\n')

      const resp = await client.post<{ choices?: Array<{ message?: { content?: string } }> }>(
        '/v1/chat/completions',
        {
          model: getAgentModel(cfg),
          temperature: 0.4,
          max_tokens: 1200,
          messages: [
            {
              role: 'system',
              content:
                'You are Medhā, answering questions strictly from the user’s personal voice notes below. Cite relevant note titles/dates concisely.',
            },
            { role: 'user', content: `Voice Notes:\n${context}\n\nQuestion: ${question}` },
          ],
        }
      )
      const answer = resp?.choices?.[0]?.message?.content?.trim() || 'I could not generate an answer.'
      res.json({
        answer,
        sources: top.map((n) => ({
          id: n.id,
          title: n.title,
          category: n.category,
          created_at: n.created_at,
          summary: n.summary,
        })),
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.post('/reflect', express.json({ limit: '32kb' }), async (req, res) => {
    const period = req.body?.period === 'day' ? 'day' : req.body?.period === 'month' ? 'month' : 'week'
    const days = period === 'day' ? 1 : period === 'month' ? 30 : 7
    try {
      const notes = (
        await queryDb<{ title: string; summary: string; category: string; sentiment: string; created_at: Date }>(
          `SELECT title, summary, category, sentiment, created_at
           FROM voice_notes
           WHERE created_at > now() - ($1 || ' days')::interval
           ORDER BY created_at DESC LIMIT 80`,
          [String(days)]
        )
      ).rows
      if (notes.length === 0) {
        res.json({ period, reflection: `No voice notes recorded in the past ${days} day(s).` })
        return
      }
      const digest = notes
        .map((n) => `- [${new Date(n.created_at).toISOString().slice(0, 10)}] (${n.category}/${n.sentiment}) ${n.title}: ${n.summary}`)
        .join('\n')
      const resp = await client.post<{ choices?: Array<{ message?: { content?: string } }> }>(
        '/v1/chat/completions',
        {
          model: getAgentModel(cfg),
          temperature: 0.5,
          max_tokens: 1000,
          messages: [
            {
              role: 'system',
              content:
                'You are Medhā, a thoughtful personal reflection partner. Summarize themes, emotional tone, wins, recurring concerns, and 3 concrete focus priorities from these voice notes.',
            },
            { role: 'user', content: `Past ${days} day(s) of voice notes:\n${digest}` },
          ],
        }
      )
      res.json({
        period,
        noteCount: notes.length,
        reflection: resp?.choices?.[0]?.message?.content?.trim() || 'Reflection unavailable.',
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.get('/:id/audio', async (req, res) => {
    try {
      const r = await queryDb<{ audio_key: string | null; audio_mime: string | null }>(
        'SELECT audio_key, audio_mime FROM voice_notes WHERE id = $1 LIMIT 1',
        [req.params.id]
      )
      const row = r.rows[0]
      if (!row || !row.audio_key) {
        res.status(404).json({ error: 'Audio not found for this note.' })
        return
      }
      const streamed = await getAudioStream(row.audio_key, req.header('range'))
      if (!streamed) {
        res.status(404).json({ error: 'Audio object missing from storage.' })
        return
      }
      res.status(streamed.statusCode)
      res.setHeader('Content-Type', row.audio_mime || streamed.contentType || 'audio/wav')
      res.setHeader('Accept-Ranges', 'bytes')
      if (streamed.contentLength != null) res.setHeader('Content-Length', String(streamed.contentLength))
      if (streamed.contentRange) res.setHeader('Content-Range', streamed.contentRange)
      streamed.stream.pipe(res)
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.get('/:id', async (req, res) => {
    try {
      const noteRes = await queryDb('SELECT * FROM voice_notes WHERE id = $1 LIMIT 1', [req.params.id])
      if (noteRes.rowCount === 0) {
        res.status(404).json({ error: 'Note not found.' })
        return
      }
      const [chunks, bookmarks, actionItems] = await Promise.all([
        queryDb('SELECT id, seq, mime_type, duration_sec, byte_size, transcript_text, status, error_message, created_at FROM audio_chunks WHERE note_id = $1 ORDER BY seq ASC', [req.params.id]),
        queryDb('SELECT * FROM note_bookmarks WHERE note_id = $1 ORDER BY offset_sec ASC', [req.params.id]),
        queryDb('SELECT * FROM action_items WHERE note_id = $1 ORDER BY completed ASC, id ASC', [req.params.id]),
      ])
      res.json({
        note: noteRes.rows[0],
        chunks: chunks.rows,
        bookmarks: bookmarks.rows,
        actionItems: actionItems.rows,
      })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.patch('/:id', express.json({ limit: '256kb' }), async (req, res) => {
    const body = (req.body || {}) as {
      title?: string
      polished_text?: string
      summary?: string
      category?: string
      tags?: string[]
      sentiment?: string
    }
    try {
      const r = await queryDb(
        `UPDATE voice_notes SET
           title = COALESCE($2, title),
           polished_text = COALESCE($3, polished_text),
           summary = COALESCE($4, summary),
           category = COALESCE($5, category),
           tags = COALESCE($6::text[], tags),
           sentiment = COALESCE($7, sentiment),
           updated_at = now()
         WHERE id = $1
         RETURNING *`,
        [
          req.params.id,
          body.title ?? null,
          body.polished_text ?? null,
          body.summary ?? null,
          body.category ?? null,
          Array.isArray(body.tags) ? body.tags.map((t) => String(t).toLowerCase()) : null,
          body.sentiment ?? null,
        ]
      )
      if (r.rowCount === 0) {
        res.status(404).json({ error: 'Note not found.' })
        return
      }
      res.json({ note: r.rows[0] })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  notesRouter.delete('/:id', async (req, res) => {
    try {
      const noteRes = await queryDb<{ audio_key: string | null }>('SELECT audio_key FROM voice_notes WHERE id = $1', [req.params.id])
      const chunksRes = await queryDb<{ storage_key: string }>('SELECT storage_key FROM audio_chunks WHERE note_id = $1', [req.params.id])
      if (noteRes.rowCount === 0) {
        res.status(404).json({ error: 'Note not found.' })
        return
      }
      const keys = new Set<string>()
      if (noteRes.rows[0].audio_key) keys.add(noteRes.rows[0].audio_key)
      for (const c of chunksRes.rows) keys.add(c.storage_key)
      await queryDb('DELETE FROM voice_notes WHERE id = $1', [req.params.id])
      for (const k of keys) void deleteAudio(k).catch(() => {})
      res.json({ ok: true })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  // ── /api/action-items ─────────────────────────────────────────────────
  const actionItemsRouter = express.Router()
  actionItemsRouter.use(requireAppAuth)

  actionItemsRouter.get('/', async (req, res) => {
    const status = String(req.query.status || 'all')
    const where = status === 'open' ? 'WHERE a.completed = FALSE' : status === 'done' ? 'WHERE a.completed = TRUE' : ''
    try {
      const r = await queryDb(
        `SELECT a.*, n.title AS note_title, n.category AS note_category
         FROM action_items a
         LEFT JOIN voice_notes n ON n.id = a.note_id
         ${where}
         ORDER BY a.completed ASC, a.created_at DESC
         LIMIT 300`
      )
      res.json({ actionItems: r.rows })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  actionItemsRouter.post('/', express.json({ limit: '32kb' }), async (req, res) => {
    const text = String(req.body?.text || '').trim()
    if (!text) {
      res.status(400).json({ error: 'text is required.' })
      return
    }
    try {
      const r = await queryDb(
        `INSERT INTO action_items (note_id, text, due_date, priority)
         VALUES ($1, $2, $3, $4) RETURNING *`,
        [req.body?.note_id || null, text.slice(0, 280), req.body?.due_date || null, req.body?.priority || 'normal']
      )
      res.status(201).json({ actionItem: r.rows[0] })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  actionItemsRouter.patch('/:id', express.json({ limit: '32kb' }), async (req, res) => {
    const completed = typeof req.body?.completed === 'boolean' ? req.body.completed : undefined
    const text = req.body?.text != null ? String(req.body.text).trim().slice(0, 280) : undefined
    const dueDate = req.body?.due_date !== undefined ? req.body.due_date : undefined
    try {
      const r = await queryDb(
        `UPDATE action_items SET
           completed = COALESCE($2, completed),
           completed_at = CASE WHEN $2 = TRUE THEN now() WHEN $2 = FALSE THEN NULL ELSE completed_at END,
           text = COALESCE($3, text),
           due_date = COALESCE($4, due_date)
         WHERE id = $1
         RETURNING *`,
        [Number(req.params.id), completed ?? null, text ?? null, dueDate ?? null]
      )
      if (r.rowCount === 0) {
        res.status(404).json({ error: 'Action item not found.' })
        return
      }
      res.json({ actionItem: r.rows[0] })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  actionItemsRouter.delete('/:id', async (req, res) => {
    try {
      await queryDb('DELETE FROM action_items WHERE id = $1', [Number(req.params.id)])
      res.json({ ok: true })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  return { recordingsRouter, notesRouter, actionItemsRouter }
}
