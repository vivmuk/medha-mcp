/**
 * Telegram webhook & status/setup routes.
 * Strictly locked to TELEGRAM_ALLOWED_CHAT_ID (while capturing lastSeenChatId
 * for owner setup in the web UI when unconfigured).
 */
import express, { Router } from 'express'
import { randomUUID, timingSafeEqual } from 'node:crypto'
import type { VeniceClient } from '../venice-client.js'
import type { Config } from '../config.js'
import { queryDb } from '../db.js'
import { requireAppAuth } from '../auth.js'
import { putAudio } from '../storage.js'
import { finalizeRecording, transcribeBuffer } from '../voice/pipeline.js'
import { runHermesTurn } from '../agent/harness.js'
import { listSkills } from '../agent/skills.js'
import {
  downloadTelegramFile,
  getAllowedChatId,
  getLastSeenChatId,
  getTelegramBotInfo,
  isTelegramConfigured,
  recordSeenChatId,
  registerTelegramWebhook,
  sendTelegramAudio,
  sendTelegramMessage,
  sendTelegramPhoto,
} from './bot.js'

let activeTelegramThreadId: string | null = null
let activeTelegramModel: string | null = null

interface TelegramMessage {
  message_id?: number
  chat?: { id?: number | string }
  text?: string
  caption?: string
  voice?: { file_id: string; duration?: number; mime_type?: string }
  audio?: { file_id: string; duration?: number; mime_type?: string; file_name?: string }
}

function checkWebhookSecret(headerVal: string | undefined): boolean {
  const expected = process.env.TELEGRAM_WEBHOOK_SECRET?.trim()
  if (!expected) return true
  if (!headerVal) return false
  const a = Buffer.from(headerVal)
  const b = Buffer.from(expected)
  return a.length === b.length && timingSafeEqual(a, b)
}

export function buildTelegramRouter(client: VeniceClient, cfg: Config): Router {
  const r = express.Router()
  r.use(express.json({ limit: '2mb' }))

  r.get('/status', requireAppAuth, async (_req, res) => {
    const bot = await getTelegramBotInfo()
    res.json({
      configured: isTelegramConfigured(),
      allowedChatIdSet: Boolean(getAllowedChatId()),
      allowedChatId: getAllowedChatId(),
      lastSeenChatId: getLastSeenChatId(),
      webhookSecretSet: Boolean(process.env.TELEGRAM_WEBHOOK_SECRET?.trim()),
      bot,
      webhookUrl: `${(process.env.APP_PUBLIC_URL || 'https://medha.up.railway.app').replace(/\/+$/, '')}/api/telegram/webhook`,
    })
  })

  r.post('/setup-webhook', requireAppAuth, async (req, res) => {
    if (!isTelegramConfigured()) {
      res.status(400).json({ error: 'Set TELEGRAM_BOT_TOKEN in Railway env vars first.' })
      return
    }
    const base = (process.env.APP_PUBLIC_URL || `${req.protocol}://${req.header('host')}`).replace(/\/+$/, '')
    const url = `${base}/api/telegram/webhook`
    try {
      const result = await registerTelegramWebhook(url)
      res.json({ webhookUrl: url, result })
    } catch (err) {
      res.status(500).json({ error: (err as Error).message })
    }
  })

  r.post('/webhook', async (req, res) => {
    if (!checkWebhookSecret(req.header('x-telegram-bot-api-secret-token'))) {
      res.status(401).json({ error: 'invalid webhook secret' })
      return
    }

    // Ack Telegram immediately so retries don't pile up during Whisper/LLM calls
    res.json({ ok: true })

    const update = (req.body || {}) as { message?: TelegramMessage }
    const msg = update.message
    if (!msg?.chat?.id) return

    const chatId = String(msg.chat.id)
    recordSeenChatId(chatId)
    const allowed = getAllowedChatId()
    if (!allowed) {
      await sendTelegramMessage(
        `Medhā bot connected! Set TELEGRAM_ALLOWED_CHAT_ID=${chatId} in Railway to lock this bot to you.`,
        { chatId }
      )
      return
    }
    if (chatId !== allowed) {
      // Silently ignore unauthorized senders
      return
    }

    // Run handler asynchronously after 200 OK
    void handleTelegramMessage(msg, chatId, client, cfg).catch(async (err) => {
      // eslint-disable-next-line no-console
      console.error('[medha-telegram] handler error:', err)
      await sendTelegramMessage(`⚠️ Error: ${(err as Error).message.slice(0, 400)}`, { chatId })
    })
  })

  return r
}

async function handleTelegramMessage(
  msg: TelegramMessage,
  chatId: string,
  client: VeniceClient,
  cfg: Config
): Promise<void> {
  const voiceFile = msg.voice || msg.audio
  if (voiceFile) {
    const { buffer, filePath } = await downloadTelegramFile(voiceFile.file_id)
    const mime = voiceFile.mime_type || (filePath.endsWith('.oga') || filePath.endsWith('.ogg') ? 'audio/ogg' : 'audio/mpeg')
    const ext = filePath.split('.').pop() || 'ogg'
    const transcript = await transcribeBuffer(client, cfg, buffer, `tg-voice.${ext}`, mime)
    if (!transcript) {
      await sendTelegramMessage('Could not transcribe that voice message.', { chatId })
      return
    }

    const lower = transcript.toLowerCase().trim()
    const isAgentCmd = /^(hey\s+hermes|hermes|hey\s+medha|medha|agent)[,:\s]/i.test(lower) || (msg.caption || '').startsWith('/ask')
    if (isAgentCmd) {
      const cleaned = transcript.replace(/^(hey\s+hermes|hermes|hey\s+medha|medha|agent)[,:\s]*/i, '').trim() || transcript
      const turn = await runHermesTurn(client, cfg, {
        threadId: activeTelegramThreadId ?? undefined,
        message: cleaned,
        model: activeTelegramModel ?? undefined,
        source: 'telegram',
        telegramMsgId: msg.message_id,
        mirrorTelegram: false,
      })
      activeTelegramThreadId = turn.threadId
      await sendTelegramMessage(`🎙 "${cleaned}"\n\n${turn.reply}`, { chatId })
      for (const m of turn.media) {
        if (m.type === 'image' && m.data) await sendTelegramPhoto(m.data, m.mimeType || 'image/png', undefined, chatId)
        if (m.type === 'audio' && m.data) await sendTelegramAudio(m.data, m.mimeType || 'audio/mpeg', undefined, chatId)
      }
      return
    }

    // Otherwise save as a categorized Voice Note in Medhā Timeline
    const noteId = randomUUID()
    const storageKey = `recordings/${noteId}/chunk_0000.${ext}`
    await putAudio(storageKey, buffer, mime)
    await queryDb(
      `INSERT INTO voice_notes (id, title, status, source, mode, duration_sec, audio_key, audio_mime, audio_bytes)
       VALUES ($1, 'Telegram Voice Note', 'processing', 'telegram', 'note', $2, $3, $4, $5)`,
      [noteId, Number(voiceFile.duration || 0), storageKey, mime, buffer.length]
    )
    await queryDb(
      `INSERT INTO audio_chunks (note_id, seq, storage_key, mime_type, duration_sec, byte_size, transcript_text, status)
       VALUES ($1, 0, $2, $3, $4, $5, $6, 'transcribed')`,
      [noteId, storageKey, mime, Number(voiceFile.duration || 0), buffer.length, transcript]
    )
    await finalizeRecording(noteId, client, cfg, { durationSec: Number(voiceFile.duration || 0) })
    return
  }

  const text = (msg.text || '').trim()
  if (!text) return

  if (text.startsWith('/start') || text.startsWith('/help')) {
    await sendTelegramMessage(
      [
        'Medhā Hermes is live.',
        '',
        '• Send any text → chat with Hermes (all 31 Venice tools + voice memory)',
        '• Send a voice memo → saved & summarized into your Timeline',
        '• Start a voice memo with "Hey Hermes..." → run it as an Agent command',
        '',
        'Commands:',
        '/digest — last 24h voice summary',
        '/tasks — open action items',
        '/done <id> — complete an action item',
        '/search <query> — search voice notes',
        '/notes — latest 5 notes',
        '/skills — list Hermes skills',
        '/model <id> — switch Venice chat model',
        '/new — start fresh conversation thread',
      ].join('\n'),
      { chatId }
    )
    return
  }

  if (text === '/new') {
    activeTelegramThreadId = null
    await sendTelegramMessage('Started a fresh Hermes conversation thread.', { chatId })
    return
  }

  if (text.startsWith('/model ')) {
    activeTelegramModel = text.slice(7).trim()
    await sendTelegramMessage(`Switched Telegram Hermes model to: ${activeTelegramModel}`, { chatId })
    return
  }

  if (text === '/skills') {
    const skills = await listSkills()
    await sendTelegramMessage(
      'Hermes Skills:\n' + skills.map((s) => `${s.enabled ? '✅' : '⚪'} ${s.slug} — ${s.description}`).join('\n'),
      { chatId }
    )
    return
  }

  if (text === '/notes') {
    const r = await queryDb<{ id: string; title: string; category: string; summary: string }>(
      'SELECT id, title, category, summary FROM voice_notes ORDER BY created_at DESC LIMIT 5'
    )
    if (r.rowCount === 0) {
      await sendTelegramMessage('No notes saved yet.', { chatId })
      return
    }
    await sendTelegramMessage(
      r.rows.map((n) => `• ${n.title} [${n.category}]\n  ${(n.summary || '').slice(0, 140)}`).join('\n\n'),
      { chatId }
    )
    return
  }

  if (text === '/tasks') {
    const r = await queryDb<{ id: number; text: string; due_date: string | null }>(
      'SELECT id, text, due_date FROM action_items WHERE completed = FALSE ORDER BY created_at DESC LIMIT 20'
    )
    if (r.rowCount === 0) {
      await sendTelegramMessage('All caught up — no open action items!', { chatId })
      return
    }
    await sendTelegramMessage(
      'Open action items:\n' + r.rows.map((t) => `#${t.id} · ${t.text}${t.due_date ? ` (due ${t.due_date})` : ''}`).join('\n'),
      { chatId }
    )
    return
  }

  if (text.startsWith('/done ')) {
    const id = Number(text.slice(6).trim())
    const r = await queryDb('UPDATE action_items SET completed = TRUE, completed_at = now() WHERE id = $1 RETURNING text', [id])
    await sendTelegramMessage(r.rowCount ? `✅ Done: ${r.rows[0].text}` : `Task #${id} not found.`, { chatId })
    return
  }

  if (text.startsWith('/search ')) {
    const q = text.slice(8).trim()
    const r = await queryDb<{ title: string; category: string; summary: string }>(
      `SELECT title, category, summary FROM voice_notes
       WHERE title ILIKE $1 OR summary ILIKE $1 OR polished_text ILIKE $1
       ORDER BY created_at DESC LIMIT 6`,
      [`%${q}%`]
    )
    await sendTelegramMessage(
      r.rowCount
        ? r.rows.map((n) => `• ${n.title} [${n.category}]\n  ${(n.summary || '').slice(0, 140)}`).join('\n\n')
        : `No notes matched "${q}".`,
      { chatId }
    )
    return
  }

  if (text === '/digest') {
    const turn = await runHermesTurn(client, cfg, {
      threadId: activeTelegramThreadId ?? undefined,
      message: 'Give me my crisp daily voice digest for the last 24 hours.',
      skillSlug: 'daily-digest',
      model: activeTelegramModel ?? undefined,
      source: 'telegram',
      telegramMsgId: msg.message_id,
      mirrorTelegram: false,
    })
    activeTelegramThreadId = turn.threadId
    await sendTelegramMessage(turn.reply, { chatId })
    return
  }

  // Default: talk to Hermes Agent
  const promptText = text.startsWith('/ask ') ? text.slice(5).trim() : text
  const turn = await runHermesTurn(client, cfg, {
    threadId: activeTelegramThreadId ?? undefined,
    message: promptText,
    model: activeTelegramModel ?? undefined,
    source: 'telegram',
    telegramMsgId: msg.message_id,
    mirrorTelegram: false,
  })
  activeTelegramThreadId = turn.threadId
  await sendTelegramMessage(turn.reply, { chatId })
  for (const m of turn.media) {
    if (m.type === 'image' && m.data) await sendTelegramPhoto(m.data, m.mimeType || 'image/png', undefined, chatId)
    if (m.type === 'audio' && m.data) await sendTelegramAudio(m.data, m.mimeType || 'audio/mpeg', undefined, chatId)
  }
}
