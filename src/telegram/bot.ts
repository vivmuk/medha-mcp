/**
 * Telegram Bot API helpers for bidirectional Hermes Agent & recording notifications.
 */

let lastSeenChatId: string | null = null

export function recordSeenChatId(chatId: string): void {
  lastSeenChatId = chatId
}

export function getLastSeenChatId(): string | null {
  return lastSeenChatId
}

export function isTelegramConfigured(): boolean {
  return Boolean(process.env.TELEGRAM_BOT_TOKEN?.trim())
}

export function getAllowedChatId(): string | null {
  return process.env.TELEGRAM_ALLOWED_CHAT_ID?.trim() || null
}

function botApiUrl(method: string): string {
  const token = process.env.TELEGRAM_BOT_TOKEN?.trim()
  if (!token) throw new Error('TELEGRAM_BOT_TOKEN not configured')
  return `https://api.telegram.org/bot${token}/${method}`
}

function chunkText(text: string, maxLen = 3800): string[] {
  if (text.length <= maxLen) return [text]
  const out: string[] = []
  let rest = text
  while (rest.length > 0) {
    if (rest.length <= maxLen) {
      out.push(rest)
      break
    }
    let cut = rest.lastIndexOf('\n', maxLen)
    if (cut < maxLen * 0.4) cut = maxLen
    out.push(rest.slice(0, cut))
    rest = rest.slice(cut).trimStart()
  }
  return out
}

export async function sendTelegramMessage(
  text: string,
  opts: { chatId?: string | number; disablePreview?: boolean } = {}
): Promise<boolean> {
  if (!isTelegramConfigured()) return false
  const target = String(opts.chatId ?? getAllowedChatId() ?? '').trim()
  if (!target) return false
  const chunks = chunkText(text || '(empty)')
  let okAll = true
  for (const chunk of chunks) {
    try {
      const resp = await fetch(botApiUrl('sendMessage'), {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          chat_id: target,
          text: chunk,
          disable_web_page_preview: opts.disablePreview ?? true,
        }),
      })
      if (!resp.ok) okAll = false
    } catch {
      okAll = false
    }
  }
  return okAll
}

export async function sendTelegramPhoto(
  base64Data: string,
  mimeType: string,
  caption?: string,
  chatId?: string | number
): Promise<boolean> {
  if (!isTelegramConfigured()) return false
  const target = String(chatId ?? getAllowedChatId() ?? '').trim()
  if (!target) return false
  try {
    const raw = Buffer.from(base64Data, 'base64')
    const ext = mimeType.includes('webp') ? 'webp' : mimeType.includes('jpeg') ? 'jpg' : 'png'
    const form = new FormData()
    form.set('chat_id', target)
    form.set('photo', new Blob([raw], { type: mimeType || 'image/png' }), `medha.${ext}`)
    if (caption) form.set('caption', caption.slice(0, 950))
    const resp = await fetch(botApiUrl('sendPhoto'), { method: 'POST', body: form })
    return resp.ok
  } catch {
    return false
  }
}

export async function sendTelegramAudio(
  base64Data: string,
  mimeType: string,
  caption?: string,
  chatId?: string | number
): Promise<boolean> {
  if (!isTelegramConfigured()) return false
  const target = String(chatId ?? getAllowedChatId() ?? '').trim()
  if (!target) return false
  try {
    const raw = Buffer.from(base64Data, 'base64')
    const ext = mimeType.includes('wav') ? 'wav' : mimeType.includes('ogg') ? 'ogg' : 'mp3'
    const form = new FormData()
    form.set('chat_id', target)
    form.set('audio', new Blob([raw], { type: mimeType || 'audio/mpeg' }), `medha-reply.${ext}`)
    if (caption) form.set('caption', caption.slice(0, 950))
    const resp = await fetch(botApiUrl('sendAudio'), { method: 'POST', body: form })
    return resp.ok
  } catch {
    return false
  }
}

export async function downloadTelegramFile(fileId: string): Promise<{ buffer: Buffer; filePath: string }> {
  const token = process.env.TELEGRAM_BOT_TOKEN?.trim()
  if (!token) throw new Error('TELEGRAM_BOT_TOKEN not configured')
  const metaResp = await fetch(botApiUrl('getFile'), {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ file_id: fileId }),
  })
  const meta = (await metaResp.json()) as { ok?: boolean; result?: { file_path?: string } }
  const filePath = meta?.result?.file_path
  if (!meta?.ok || !filePath) throw new Error('Telegram getFile failed')
  const fileResp = await fetch(`https://api.telegram.org/file/bot${token}/${filePath}`)
  if (!fileResp.ok) throw new Error(`Telegram file download failed: ${fileResp.status}`)
  const arr = await fileResp.arrayBuffer()
  return { buffer: Buffer.from(arr), filePath }
}

export async function notifyRecordingReady(
  note: Record<string, unknown>,
  actionItems: Array<{ text: string }> = []
): Promise<boolean> {
  if (!isTelegramConfigured() || !getAllowedChatId()) return false
  const durSec = Number(note.duration_sec || 0)
  const mm = Math.floor(durSec / 60)
  const ss = String(durSec % 60).padStart(2, '0')
  const baseUrl = (process.env.APP_PUBLIC_URL || 'https://medha.up.railway.app').replace(/\/+$/, '')

  const lines = [
    `🎙 ${note.title || 'Voice Note'}`,
    `Category: ${note.category || 'Personal'} · Source: ${note.source || 'watch'} · ${mm}:${ss}`,
  ]
  if (note.summary) lines.push('', String(note.summary))
  if (actionItems.length > 0) {
    lines.push('', 'Action items:')
    for (const a of actionItems.slice(0, 8)) lines.push(`• ${a.text}`)
  }
  if (note.agent_reply) {
    lines.push('', `Hermes: ${String(note.agent_reply).slice(0, 1000)}`)
  }
  lines.push('', `Open: ${baseUrl}/#note-${note.id}`)
  return await sendTelegramMessage(lines.join('\n'))
}

export async function registerTelegramWebhook(webhookUrl: string): Promise<{ ok: boolean; description?: string }> {
  const secret = process.env.TELEGRAM_WEBHOOK_SECRET?.trim()
  const resp = await fetch(botApiUrl('setWebhook'), {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      url: webhookUrl,
      ...(secret ? { secret_token: secret } : {}),
      allowed_updates: ['message'],
    }),
  })
  return (await resp.json()) as { ok: boolean; description?: string }
}

export async function getTelegramBotInfo(): Promise<{ username?: string; first_name?: string } | null> {
  if (!isTelegramConfigured()) return null
  try {
    const resp = await fetch(botApiUrl('getMe'))
    const data = (await resp.json()) as { ok?: boolean; result?: { username?: string; first_name?: string } }
    return data?.ok ? data.result ?? null : null
  } catch {
    return null
  }
}
