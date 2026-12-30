/**
 * Medhā voice processing pipeline:
 *  - Venice Whisper STT (per-chunk and single-shot)
 *  - Venice LLM enrichment (title, summary, polished text, category, tags, entities, sentiment, chapters, action items)
 *  - Venice Embeddings for semantic search & "Ask My Voice Notes" RAG
 *  - Full recording finalization (stitches WAV chunks -> S3, runs enrichment, optional Hermes agent reply, Telegram push)
 */
import type { VeniceClient } from '../venice-client.js'
import type { Config } from '../config.js'
import { queryDb } from '../db.js'
import { getAudioBuffer, putAudio } from '../storage.js'
import { isWavBuffer, stitchWavBuffers } from './wav.js'

export const NOTE_CATEGORIES = [
  'Meeting',
  'Idea',
  'Journal',
  'Task',
  'Conversation',
  'Research',
  'Health',
  'Personal',
] as const

export interface ChapterItem {
  offset_sec: number
  title: string
  summary?: string
}

export interface EnrichmentResult {
  title: string
  summary: string
  polished_text: string
  category: string
  tags: string[]
  entities: string[]
  sentiment: 'positive' | 'neutral' | 'negative'
  chapters: ChapterItem[]
  action_items: Array<{ text: string; due_date?: string | null; priority?: string }>
}

export function getAgentModel(cfg: Config): string {
  const m = process.env.VENICE_AGENT_MODEL?.trim() || cfg.defaultChatModel || 'minimax-m3-preview'
  // Venice key policy: never silently default to claude-* or gpt-* models.
  return m
}

export function getEmbeddingModel(): string {
  return process.env.VENICE_EMBEDDING_MODEL?.trim() || 'text-embedding-qwen3-8b'
}

export function formatMmSs(totalSec: number): string {
  const s = Math.max(0, Math.floor(totalSec))
  const m = Math.floor(s / 60)
  const r = s % 60
  return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`
}

function extFromMime(mimeType: string): string {
  const m = mimeType.toLowerCase()
  if (m.includes('wav')) return 'wav'
  if (m.includes('mp4') || m.includes('m4a') || m.includes('aac')) return 'm4a'
  if (m.includes('ogg') || m.includes('opus')) return 'ogg'
  if (m.includes('mpeg') || m.includes('mp3')) return 'mp3'
  if (m.includes('webm')) return 'webm'
  return 'wav'
}

export async function transcribeBuffer(
  client: VeniceClient,
  cfg: Config,
  buffer: Buffer,
  filename?: string,
  mimeType = 'audio/wav'
): Promise<string> {
  if (!buffer || buffer.length < 256) return ''
  const form = new FormData()
  const cleanMime = mimeType.split(';')[0].trim() || 'audio/wav'
  const fname = filename || `audio.${extFromMime(cleanMime)}`
  form.set('file', new Blob([buffer], { type: cleanMime }), fname)
  form.set('model', cfg.defaultAsrModel || 'openai/whisper-large-v3')
  const resp = await client.postMultipart<{ text?: string; transcription?: string }>(
    '/v1/audio/transcriptions',
    form,
    { timeoutMs: Math.max(cfg.timeoutMs, 120_000) }
  )
  return String(resp?.text ?? resp?.transcription ?? '').trim()
}

export function extractJsonObject(raw: string): Record<string, unknown> | null {
  if (!raw) return null
  let cleaned = raw.trim()
  // Strip ```json ... ``` fences if present
  const fenceMatch = /^```(?:json)?\s*([\s\S]*?)\s*```$/i.exec(cleaned)
  if (fenceMatch) cleaned = fenceMatch[1].trim()
  try {
    const obj = JSON.parse(cleaned)
    if (obj && typeof obj === 'object' && !Array.isArray(obj)) return obj as Record<string, unknown>
  } catch {
    // Fallback: slice from first { to last }
    const start = cleaned.indexOf('{')
    const end = cleaned.lastIndexOf('}')
    if (start >= 0 && end > start) {
      try {
        const obj = JSON.parse(cleaned.slice(start, end + 1))
        if (obj && typeof obj === 'object' && !Array.isArray(obj)) return obj as Record<string, unknown>
      } catch {
        return null
      }
    }
  }
  return null
}

function fallbackEnrichment(transcript: string, fallbackTitle?: string): EnrichmentResult {
  const firstSentence = transcript.replace(/\s+/g, ' ').trim().split(/[.!?]/)[0]?.slice(0, 72) || ''
  return {
    title: fallbackTitle || firstSentence || 'Voice Note',
    summary: transcript.replace(/\s+/g, ' ').trim().slice(0, 260),
    polished_text: transcript.trim(),
    category: 'Personal',
    tags: ['voice-note'],
    entities: [],
    sentiment: 'neutral',
    chapters: [],
    action_items: [],
  }
}

export async function enrichTranscript(
  client: VeniceClient,
  cfg: Config,
  opts: {
    transcript: string
    durationSec?: number
    bookmarks?: Array<{ offset_sec: number; label: string }>
    hintTitle?: string
    mode?: string
  }
): Promise<EnrichmentResult> {
  const transcript = opts.transcript.trim()
  if (!transcript) {
    return fallbackEnrichment('', opts.hintTitle || 'Silent Recording')
  }
  const bookmarkNote = opts.bookmarks?.length
    ? `\n\nOperator pinned bookmarks during recording:\n${opts.bookmarks
        .map((b) => `- [${formatMmSs(b.offset_sec)}] ${b.label}`)
        .join('\n')}`
    : ''

  const sysPrompt = [
    'You are Medhā, an expert personal voice note editor and chief of staff.',
    'Analyze the voice transcript and return ONLY a valid JSON object (no markdown commentary) with keys:',
    '{',
    '  "title": "concise 3-7 word title",',
    '  "summary": "2-3 crisp sentences capturing the core points",',
    '  "polished_text": "clean, readable prose preserving the speaker\'s voice (fix filler words/stutters, keep every fact, add paragraph breaks)",',
    `  "category": one of ${JSON.stringify(NOTE_CATEGORIES)},`,
    '  "tags": ["3-6 lowercase short tags"],',
    '  "entities": ["people, orgs, projects, places mentioned"],',
    '  "sentiment": "positive" | "neutral" | "negative",',
    '  "chapters": [{"offset_sec": number, "title": "short chapter heading", "summary": "1 sentence"}],',
    '  "action_items": [{"text": "clear next step", "due_date": "YYYY-MM-DD or null", "priority": "high" | "normal" | "low"}]',
    '}',
    'If the transcript is short, still fill title/summary/polished_text/category/tags cleanly; chapters and action_items may be [].',
  ].join('\n')

  try {
    const resp = await client.post<{
      choices?: Array<{ message?: { content?: string } }>
    }>('/v1/chat/completions', {
      model: getAgentModel(cfg),
      temperature: 0.3,
      max_tokens: 2400,
      messages: [
        { role: 'system', content: sysPrompt },
        {
          role: 'user',
          content: `Duration: ${formatMmSs(opts.durationSec || 0)} | Mode: ${opts.mode || 'note'}${bookmarkNote}\n\nTranscript:\n${transcript.slice(0, 48_000)}`,
        },
      ],
    })
    const content = resp?.choices?.[0]?.message?.content || ''
    const parsed = extractJsonObject(content)
    if (!parsed) return fallbackEnrichment(transcript, opts.hintTitle)

    const catRaw = String(parsed.category || 'Personal')
    const category = (NOTE_CATEGORIES as readonly string[]).find(
      (c) => c.toLowerCase() === catRaw.toLowerCase()
    ) || 'Personal'

    const sentRaw = String(parsed.sentiment || 'neutral').toLowerCase()
    const sentiment: 'positive' | 'neutral' | 'negative' =
      sentRaw === 'positive' || sentRaw === 'negative' ? sentRaw : 'neutral'

    const tags = Array.isArray(parsed.tags)
      ? parsed.tags.map((t) => String(t).trim().toLowerCase()).filter(Boolean).slice(0, 10)
      : []
    const entities = Array.isArray(parsed.entities)
      ? parsed.entities.map((e) => String(e).trim()).filter(Boolean).slice(0, 15)
      : []
    const chapters: ChapterItem[] = Array.isArray(parsed.chapters)
      ? parsed.chapters
          .map((c) => {
            const obj = c as Record<string, unknown>
            return {
              offset_sec: Math.max(0, Math.floor(Number(obj.offset_sec || 0))),
              title: String(obj.title || 'Section').slice(0, 100),
              summary: obj.summary ? String(obj.summary).slice(0, 260) : undefined,
            }
          })
          .slice(0, 24)
      : []
    const action_items = Array.isArray(parsed.action_items)
      ? parsed.action_items
          .map((a) => {
            const obj = typeof a === 'string' ? { text: a } : (a as Record<string, unknown>)
            return {
              text: String(obj.text || '').trim().slice(0, 280),
              due_date: obj.due_date ? String(obj.due_date).slice(0, 32) : null,
              priority: obj.priority === 'high' || obj.priority === 'low' ? obj.priority : 'normal',
            }
          })
          .filter((a) => a.text.length > 0)
          .slice(0, 20)
      : []

    return {
      title: String(opts.hintTitle || parsed.title || 'Voice Note').trim().slice(0, 140),
      summary: String(parsed.summary || '').trim() || transcript.slice(0, 240),
      polished_text: String(parsed.polished_text || '').trim() || transcript,
      category,
      tags,
      entities,
      sentiment,
      chapters,
      action_items,
    }
  } catch (err) {
    // eslint-disable-next-line no-console
    console.error('[medha-voice] enrichTranscript fallback:', (err as Error).message)
    return fallbackEnrichment(transcript, opts.hintTitle)
  }
}

export async function computeEmbedding(client: VeniceClient, text: string): Promise<number[] | null> {
  const input = text.trim().slice(0, 8000)
  if (!input) return null
  try {
    const resp = await client.post<{
      data?: Array<{ embedding?: number[] }>
    }>('/v1/embeddings', {
      model: getEmbeddingModel(),
      input,
    })
    const vec = resp?.data?.[0]?.embedding
    return Array.isArray(vec) && vec.length > 0 ? vec : null
  } catch (err) {
    // eslint-disable-next-line no-console
    console.error('[medha-voice] embedding failed:', (err as Error).message)
    return null
  }
}

export function cosineSimilarity(a: number[], b: number[]): number {
  const len = Math.min(a.length, b.length)
  if (len === 0) return 0
  let dot = 0
  let na = 0
  let nb = 0
  for (let i = 0; i < len; i++) {
    dot += a[i] * b[i]
    na += a[i] * a[i]
    nb += b[i] * b[i]
  }
  const denom = Math.sqrt(na) * Math.sqrt(nb)
  return denom > 0 ? dot / denom : 0
}

export async function storeNoteEmbedding(client: VeniceClient, noteId: string, text: string): Promise<void> {
  const vec = await computeEmbedding(client, text)
  if (!vec) return
  try {
    await queryDb(
      `INSERT INTO note_embeddings (note_id, model, embedding, updated_at)
       VALUES ($1, $2, $3::double precision[], now())
       ON CONFLICT (note_id) DO UPDATE SET
         model = EXCLUDED.model,
         embedding = EXCLUDED.embedding,
         updated_at = now()`,
      [noteId, getEmbeddingModel(), vec]
    )
  } catch (err) {
    // eslint-disable-next-line no-console
    console.error('[medha-voice] storeNoteEmbedding failed:', (err as Error).message)
  }
}

export interface ChunkRow {
  id: number
  note_id: string
  seq: number
  storage_key: string
  mime_type: string
  duration_sec: number
  byte_size: number
  transcript_text: string
  status: string
}

export async function transcribeChunkInBackground(
  chunkId: number,
  storageKey: string,
  mimeType: string,
  buffer: Buffer,
  client: VeniceClient,
  cfg: Config
): Promise<string> {
  try {
    await queryDb(`UPDATE audio_chunks SET status = 'transcribing' WHERE id = $1`, [chunkId])
    const text = await transcribeBuffer(client, cfg, buffer, `chunk-${chunkId}.${extFromMime(mimeType)}`, mimeType)
    await queryDb(
      `UPDATE audio_chunks SET transcript_text = $1, status = 'transcribed', error_message = NULL WHERE id = $2`,
      [text, chunkId]
    )
    return text
  } catch (err) {
    const msg = (err as Error).message
    await queryDb(
      `UPDATE audio_chunks SET status = 'error', error_message = $1 WHERE id = $2`,
      [msg.slice(0, 500), chunkId]
    ).catch(() => {})
    // eslint-disable-next-line no-console
    console.error(`[medha-voice] chunk ${chunkId} (${storageKey}) STT failed:`, msg)
    return ''
  }
}

export async function finalizeRecording(
  noteId: string,
  client: VeniceClient,
  cfg: Config,
  opts: { durationSec?: number; title?: string; wantTts?: boolean } = {}
): Promise<{ note: Record<string, unknown>; actionItems: unknown[]; agentReply?: string; ttsAudioBase64?: string }> {
  await queryDb(`UPDATE voice_notes SET status = 'processing', updated_at = now() WHERE id = $1`, [noteId])

  const noteRes = await queryDb<Record<string, unknown>>('SELECT * FROM voice_notes WHERE id = $1 LIMIT 1', [noteId])
  const existingNote = noteRes.rows[0]
  if (!existingNote) throw new Error('Recording not found')

  const chunksRes = await queryDb<ChunkRow>(
    `SELECT * FROM audio_chunks WHERE note_id = $1 ORDER BY seq ASC`,
    [noteId]
  )
  const chunks = chunksRes.rows

  // Ensure every chunk has been transcribed and pull buffers for stitching.
  const chunkBuffers: Buffer[] = []
  const transcriptParts: string[] = []
  let cumulativeSec = 0

  for (const chunk of chunks) {
    const buf = await getAudioBuffer(chunk.storage_key)
    if (buf) chunkBuffers.push(buf)

    let segText = (chunk.transcript_text || '').trim()
    if (chunk.status !== 'transcribed' && buf) {
      segText = await transcribeChunkInBackground(chunk.id, chunk.storage_key, chunk.mime_type, buf, client, cfg)
    }
    if (segText) {
      transcriptParts.push(chunks.length > 1 ? `[${formatMmSs(cumulativeSec)}] ${segText}` : segText)
    }
    cumulativeSec += Number(chunk.duration_sec || 60)
  }

  // Stitch sequential WAV chunks into one playable full file, or preserve single audio object.
  let audioKey = existingNote.audio_key as string | null
  let audioMime = (existingNote.audio_mime as string | null) || 'audio/wav'
  let audioBytes = Number(existingNote.audio_bytes || 0)
  let durationSec = Number(opts.durationSec || existingNote.duration_sec || cumulativeSec || 0)

  if (chunkBuffers.length > 0) {
    if (chunkBuffers.every((b) => isWavBuffer(b))) {
      try {
        const stitched = stitchWavBuffers(chunkBuffers)
        audioKey = `recordings/${noteId}/full.wav`
        audioMime = 'audio/wav'
        audioBytes = stitched.buffer.length
        durationSec = Math.round(stitched.durationSec) || durationSec
        await putAudio(audioKey, stitched.buffer, audioMime)
      } catch (err) {
        // eslint-disable-next-line no-console
        console.error('[medha-voice] WAV stitch failed, falling back to first chunk:', (err as Error).message)
        audioKey = chunks[0].storage_key
        audioMime = chunks[0].mime_type
        audioBytes = chunkBuffers[0].length
      }
    } else if (chunks.length >= 1) {
      audioKey = chunks[0].storage_key
      audioMime = chunks[0].mime_type
      audioBytes = Number(chunks[0].byte_size || chunkBuffers[0].length)
    }
  }

  const rawTranscript = transcriptParts.join('\n\n').trim() || String(existingNote.raw_transcript || '')

  const bmRes = await queryDb<{ offset_sec: number; label: string }>(
    `SELECT offset_sec, label FROM note_bookmarks WHERE note_id = $1 ORDER BY offset_sec ASC`,
    [noteId]
  )

  const enrichment = await enrichTranscript(client, cfg, {
    transcript: rawTranscript,
    durationSec,
    bookmarks: bmRes.rows,
    hintTitle: opts.title,
    mode: String(existingNote.mode || 'note'),
  })

  // Replace extracted action items for idempotency if re-finalized.
  const insertedItems: unknown[] = []
  if (enrichment.action_items.length > 0) {
    for (const item of enrichment.action_items) {
      const r = await queryDb(
        `INSERT INTO action_items (note_id, text, due_date, priority)
         VALUES ($1, $2, $3, $4) RETURNING *`,
        [noteId, item.text, item.due_date || null, item.priority || 'normal']
      )
      if (r.rows[0]) insertedItems.push(r.rows[0])
    }
  }

  // Optional Hermes agent turn if recorded in `agent` mode
  let agentReply: string | undefined
  let ttsAudioBase64: string | undefined
  if (existingNote.mode === 'agent' && rawTranscript) {
    try {
      const { runHermesTurn } = await import('../agent/harness.js')
      const turn = await runHermesTurn(client, cfg, {
        message: rawTranscript,
        source: String(existingNote.source || 'wearos'),
        mirrorTelegram: true,
        wantTts: opts.wantTts,
      })
      agentReply = turn.reply
      ttsAudioBase64 = turn.ttsAudioBase64
    } catch (err) {
      // eslint-disable-next-line no-console
      console.error('[medha-voice] agent turn failed:', (err as Error).message)
    }
  }

  const updated = await queryDb<Record<string, unknown>>(
    `UPDATE voice_notes SET
       title = $2,
       status = 'ready',
       duration_sec = $3,
       audio_key = $4,
       audio_mime = $5,
       audio_bytes = $6,
       raw_transcript = $7,
       polished_text = $8,
       summary = $9,
       category = $10,
       tags = $11::text[],
       entities = $12::text[],
       sentiment = $13,
       chapters_json = $14::jsonb,
       agent_reply = $15,
       updated_at = now()
     WHERE id = $1
     RETURNING *`,
    [
      noteId,
      enrichment.title,
      Math.max(0, Math.round(durationSec)),
      audioKey,
      audioMime,
      audioBytes,
      rawTranscript,
      enrichment.polished_text,
      enrichment.summary,
      enrichment.category,
      enrichment.tags,
      enrichment.entities,
      enrichment.sentiment,
      JSON.stringify(enrichment.chapters),
      agentReply ?? null,
    ]
  )

  const finalNote = updated.rows[0]

  // Fire embedding & Telegram notification cleanly
  if (rawTranscript || enrichment.summary) {
    await storeNoteEmbedding(
      client,
      noteId,
      `${enrichment.title}\n${enrichment.summary}\n${enrichment.polished_text}\n${enrichment.tags.join(' ')}`
    )
  }

  try {
    const { notifyRecordingReady } = await import('../telegram/bot.js')
    const notified = await notifyRecordingReady(finalNote, insertedItems as Array<{ text: string }>)
    if (notified) {
      await queryDb('UPDATE voice_notes SET telegram_notified = TRUE WHERE id = $1', [noteId])
      finalNote.telegram_notified = true
    }
  } catch (err) {
    // eslint-disable-next-line no-console
    console.error('[medha-voice] Telegram notify failed:', (err as Error).message)
  }

  return { note: finalNote, actionItems: insertedItems, agentReply, ttsAudioBase64 }
}
