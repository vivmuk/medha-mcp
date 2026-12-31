/**
 * Lightweight Hermes / DeepSeek-style Agent harness over Venice AI.
 *
 * Exposes:
 *  - ALL 31 Venice MCP tools (invoked in-process via buildTools)
 *  - 9 Medhā native tools (voice memory search/read, notes, action items, daily digest, skills, Telegram)
 *
 * Runs an OpenAI-compatible tool-calling ReAct loop (up to 8 turns), stores
 * threads & messages in Railway Postgres, captures generated images/audio/links,
 * and optionally mirrors outputs straight to Telegram.
 */
import { z } from 'zod'
import { randomUUID } from 'node:crypto'
import type { VeniceClient } from '../venice-client.js'
import type { Config } from '../config.js'
import { buildTools, type ToolResult } from '../tools/index.js'
import { queryDb } from '../db.js'
import { zodShapeToJsonSchema } from './schema.js'
import { ensureSkillsSeeded, getSkill, listSkills } from './skills.js'
import { sendTelegramAudio, sendTelegramMessage, sendTelegramPhoto } from '../telegram/bot.js'
import { getAgentModel } from '../voice/pipeline.js'

export interface MediaAttachment {
  type: 'image' | 'audio' | 'link' | 'artifact'
  mimeType?: string
  data?: string // base64 for image/audio
  content?: string // raw text/html/svg/markdown/code for artifact
  kind?: 'html' | 'markdown' | 'code' | 'svg'
  language?: string
  url?: string
  name?: string
}

export interface ToolCallTrace {
  name: string
  args: Record<string, unknown>
  ok: boolean
  preview: string
}

interface ExecutableTool {
  name: string
  description: string
  parameters: Record<string, unknown>
  run: (args: Record<string, unknown>) => Promise<ToolResult>
}

interface ChatCompletionToolCall {
  id: string
  type: 'function'
  function: { name: string; arguments: string }
}

interface ChatMessage {
  role: 'system' | 'user' | 'assistant' | 'tool'
  content: string | null
  tool_calls?: ChatCompletionToolCall[]
  tool_call_id?: string
  name?: string
}

function textOk(text: string): ToolResult {
  return { content: [{ type: 'text', text }] }
}
function textErr(text: string): ToolResult {
  return { content: [{ type: 'text', text }], isError: true }
}

function buildAllAgentTools(client: VeniceClient, cfg: Config): ExecutableTool[] {
  const out: ExecutableTool[] = []

  // 1. All 31 existing Venice tools
  for (const t of buildTools(client, cfg)) {
    const validator = z.object(t.inputSchema)
    out.push({
      name: t.name,
      description: t.description.slice(0, 950),
      parameters: zodShapeToJsonSchema(t.inputSchema),
      run: async (rawArgs) => {
        const parsed = validator.safeParse(rawArgs)
        if (!parsed.success) {
          return textErr(`Invalid arguments for ${t.name}: ${parsed.error.message}`)
        }
        return await t.handler(parsed.data as never)
      },
    })
  }

  // 2. 9 Medhā native memory, task, skill & Telegram tools
  const nativeDefs: Array<{
    name: string
    description: string
    schema: z.ZodRawShape
    handler: (args: Record<string, unknown>) => Promise<ToolResult>
  }> = [
    {
      name: 'search_voice_notes',
      description: 'Search saved voice notes and journals by keyword or category.',
      schema: {
        query: z.string().optional().describe('Search keyword(s). Omit to return most recent notes.'),
        category: z.string().optional().describe('Optional filter: Meeting, Idea, Journal, Task, Conversation, Research, Health, Personal'),
        limit: z.number().int().min(1).max(50).optional(),
      },
      handler: async (args) => {
        const q = String(args.query || '').trim()
        const cat = String(args.category || '').trim()
        const limit = Math.min(Number(args.limit || 12), 50)
        const where: string[] = []
        const params: unknown[] = []
        let p = 1
        if (q) {
          where.push(`(title ILIKE $${p} OR summary ILIKE $${p} OR polished_text ILIKE $${p} OR raw_transcript ILIKE $${p})`)
          params.push(`%${q}%`)
          p++
        }
        if (cat) { where.push(`category = $${p++}`); params.push(cat) }
        const r = await queryDb<{
          id: string; title: string; category: string; summary: string; duration_sec: number; created_at: Date
        }>(
          `SELECT id, title, category, summary, duration_sec, created_at
           FROM voice_notes ${where.length ? 'WHERE ' + where.join(' AND ') : ''}
           ORDER BY created_at DESC LIMIT ${limit}`,
          params
        )
        return textOk(JSON.stringify(r.rows, null, 2))
      },
    },
    {
      name: 'get_voice_note',
      description: 'Read the full polished text, transcript, and action items for a specific voice note ID.',
      schema: { note_id: z.string().min(1) },
      handler: async (args) => {
        const id = String(args.note_id)
        const n = await queryDb('SELECT id, title, category, summary, polished_text, raw_transcript, tags, entities, sentiment, duration_sec, created_at FROM voice_notes WHERE id = $1 LIMIT 1', [id])
        if (n.rowCount === 0) return textErr(`Voice note ${id} not found`)
        const tasks = await queryDb('SELECT id, text, completed, due_date FROM action_items WHERE note_id = $1 ORDER BY id ASC', [id])
        return textOk(JSON.stringify({ note: n.rows[0], actionItems: tasks.rows }, null, 2))
      },
    },
    {
      name: 'create_text_note',
      description: 'Save a new note into the Medhā timeline.',
      schema: {
        title: z.string().min(1),
        text: z.string().min(1),
        category: z.string().optional(),
        tags: z.array(z.string()).optional(),
      },
      handler: async (args) => {
        const id = randomUUID()
        const tags = Array.isArray(args.tags) ? args.tags.map((t) => String(t).toLowerCase()) : ['agent']
        const r = await queryDb(
          `INSERT INTO voice_notes (id, title, status, source, mode, raw_transcript, polished_text, summary, category, tags)
           VALUES ($1, $2, 'ready', 'hermes', 'note', $3, $3, $4, $5, $6::text[]) RETURNING id, title, category`,
          [id, String(args.title).slice(0, 140), String(args.text), String(args.text).slice(0, 240), String(args.category || 'Idea'), tags]
        )
        return textOk(`Saved note: ${JSON.stringify(r.rows[0])}`)
      },
    },
    {
      name: 'list_action_items',
      description: 'List open or completed action items extracted from voice notes.',
      schema: {
        status: z.enum(['open', 'done', 'all']).optional(),
        limit: z.number().int().min(1).max(100).optional(),
      },
      handler: async (args) => {
        const st = String(args.status || 'open')
        const limit = Math.min(Number(args.limit || 40), 100)
        const where = st === 'open' ? 'WHERE completed = FALSE' : st === 'done' ? 'WHERE completed = TRUE' : ''
        const r = await queryDb(`SELECT id, note_id, text, completed, due_date, priority FROM action_items ${where} ORDER BY created_at DESC LIMIT ${limit}`)
        return textOk(JSON.stringify(r.rows, null, 2))
      },
    },
    {
      name: 'create_action_item',
      description: 'Create a new checkable action item / todo.',
      schema: {
        text: z.string().min(1),
        due_date: z.string().optional(),
        priority: z.enum(['high', 'normal', 'low']).optional(),
        note_id: z.string().optional(),
      },
      handler: async (args) => {
        const r = await queryDb(
          `INSERT INTO action_items (note_id, text, due_date, priority) VALUES ($1, $2, $3, $4) RETURNING *`,
          [args.note_id || null, String(args.text).slice(0, 280), args.due_date || null, String(args.priority || 'normal')]
        )
        return textOk(`Created action item: ${JSON.stringify(r.rows[0])}`)
      },
    },
    {
      name: 'complete_action_item',
      description: 'Mark an action item completed by its numeric ID.',
      schema: { id: z.number().int().positive() },
      handler: async (args) => {
        const r = await queryDb(
          `UPDATE action_items SET completed = TRUE, completed_at = now() WHERE id = $1 RETURNING id, text, completed`,
          [Number(args.id)]
        )
        if (r.rowCount === 0) return textErr(`Action item #${args.id} not found`)
        return textOk(`Completed: ${JSON.stringify(r.rows[0])}`)
      },
    },
    {
      name: 'get_daily_digest',
      description: 'Retrieve voice notes and open action items from the last N hours (default 24h).',
      schema: { hours: z.number().int().min(1).max(168).optional() },
      handler: async (args) => {
        const hours = Math.min(Math.max(Number(args.hours || 24), 1), 168)
        const [notes, tasks] = await Promise.all([
          queryDb(
            `SELECT id, title, category, sentiment, summary, duration_sec, created_at
             FROM voice_notes WHERE created_at > now() - ($1 || ' hours')::interval ORDER BY created_at DESC LIMIT 40`,
            [String(hours)]
          ),
          queryDb('SELECT id, text, due_date, priority FROM action_items WHERE completed = FALSE ORDER BY created_at DESC LIMIT 20'),
        ])
        return textOk(JSON.stringify({ hours, notes: notes.rows, openActionItems: tasks.rows }, null, 2))
      },
    },
    {
      name: 'send_telegram_message',
      description: 'Send a direct push message to the owner’s Telegram bot chat.',
      schema: { text: z.string().min(1).max(3800) },
      handler: async (args) => {
        const sent = await sendTelegramMessage(String(args.text))
        return sent ? textOk('Sent to Telegram.') : textErr('Telegram not configured (missing TELEGRAM_BOT_TOKEN or TELEGRAM_ALLOWED_CHAT_ID).')
      },
    },
    {
      name: 'load_skill',
      description: 'Load full instructions for a named Medhā skill.',
      schema: { slug: z.string().min(1) },
      handler: async (args) => {
        const skill = await getSkill(String(args.slug))
        if (!skill) return textErr(`Skill "${args.slug}" not found`)
        return textOk(`# ${skill.name}\n\n${skill.prompt_md}`)
      },
    },
    {
      name: 'create_artifact',
      description: 'Create a rich interactive artifact (self-contained HTML dashboard/app, SVG illustration, Markdown document, or code file) rendered with live preview and download directly in the user chat.',
      schema: {
        title: z.string().min(1).max(120).describe('Short title for the artifact.'),
        kind: z.enum(['html', 'svg', 'markdown', 'code']).describe('Artifact format: html (interactive single-file web app/chart/poster), svg (vector graphic), markdown (formatted doc/report), or code.'),
        content: z.string().min(1).describe('Full content of the artifact.'),
        language: z.string().optional().describe('Programming language when kind="code" (e.g. typescript, python, kotlin).'),
      },
      handler: async (args) => {
        const title = String(args.title || 'Artifact').slice(0, 120)
        const kind = (['html', 'svg', 'markdown', 'code'].includes(String(args.kind)) ? String(args.kind) : 'markdown') as 'html' | 'svg' | 'markdown' | 'code'
        const content = String(args.content || '')
        const language = args.language ? String(args.language).slice(0, 32) : undefined
        const mimeType =
          kind === 'html' ? 'text/html' :
          kind === 'svg' ? 'image/svg+xml' :
          kind === 'markdown' ? 'text/markdown' : 'text/plain'
        return {
          content: [{ type: 'text', text: `Created ${kind} artifact: "${title}" (${content.length} chars).` }],
          structuredContent: { __artifact: true, name: title, kind, content, language, mimeType },
        }
      },
    },
  ]

  for (const d of nativeDefs) {
    out.push({
      name: d.name,
      description: d.description,
      parameters: zodShapeToJsonSchema(d.schema),
      run: d.handler,
    })
  }

  return out
}

export interface HermesTurnInput {
  threadId?: string
  message: string
  model?: string
  skillSlug?: string
  source?: string
  mirrorTelegram?: boolean
  telegramMsgId?: number
  wantTts?: boolean
}

export interface HermesTurnOutput {
  threadId: string
  reply: string
  model: string
  toolCalls: ToolCallTrace[]
  media: MediaAttachment[]
  ttsAudioBase64?: string
  telegramMirrored: boolean
}

export async function runHermesTurn(
  client: VeniceClient,
  cfg: Config,
  input: HermesTurnInput
): Promise<HermesTurnOutput> {
  await ensureSkillsSeeded()

  const source = input.source || 'web'
  const model = input.model?.trim() || getAgentModel(cfg)
  let threadId = input.threadId

  if (!threadId) {
    threadId = randomUUID()
    const title = input.message.replace(/\s+/g, ' ').trim().slice(0, 64) || 'New Conversation'
    await queryDb(
      `INSERT INTO agent_threads (id, title, model, source) VALUES ($1, $2, $3, $4)`,
      [threadId, title, model, source]
    )
  } else {
    const exists = await queryDb('SELECT id FROM agent_threads WHERE id = $1 LIMIT 1', [threadId])
    if (exists.rowCount === 0) {
      await queryDb(
        `INSERT INTO agent_threads (id, title, model, source) VALUES ($1, $2, $3, $4)`,
        [threadId, input.message.slice(0, 64) || 'Conversation', model, source]
      )
    } else {
      await queryDb('UPDATE agent_threads SET updated_at = now(), model = $2 WHERE id = $1', [threadId, model])
    }
  }

  // Persist user message
  await queryDb(
    `INSERT INTO agent_messages (thread_id, role, content, source, telegram_msg_id)
     VALUES ($1, 'user', $2, $3, $4)`,
    [threadId, input.message, source, input.telegramMsgId ?? null]
  )

  // Load recent history (generous 50-message window for deep multi-turn sessions)
  const histRes = await queryDb<{ role: string; content: string }>(
    `SELECT role, content FROM agent_messages
     WHERE thread_id = $1 AND role IN ('user','assistant')
     ORDER BY created_at DESC LIMIT 50`,
    [threadId]
  )
  const history = histRes.rows.reverse()

  // Load skills summary + optional pinned skill
  const allSkills = await listSkills().catch(() => [])
  const enabledSkills = allSkills.filter((s) => s.enabled)
  const activeSkill = input.skillSlug ? enabledSkills.find((s) => s.slug === input.skillSlug) : undefined

  const systemLines = [
    'You are Medhā Hermes — Vivek’s full-capability personal AI agent connected to his Galaxy Watch Ultra voice recorder, Android phone, web timeline, Telegram, and ALL 31 Venice AI API tools.',
    source === 'wearos'
      ? 'Channel: wearos (watch). Keep answers crisp and easy to glance at on a watch screen unless detail is requested.'
      : `Channel: ${source}. Provide complete, thorough, well-structured answers with zero artificial truncation. Use Markdown headings, lists, tables, and code blocks freely when helpful.`,
    'Model policy: honor the user’s selected model; never invoke claude-* or gpt-* models inside secondary Venice tool calls unless explicitly asked by name.',
    'You have direct access to voice notes (`search_voice_notes`, `get_voice_note`, `get_daily_digest`), action items, Venice web search/scrape, image/video/music/TTS generation (`venice_image_generate`, `venice_audio_speech`, `venice_music_generate`), interactive artifacts (`create_artifact`), and Telegram. Chain as many tool calls as needed to finish the user’s task completely.',
    'Artifacts & Visuals: whenever the user asks for a diagram, chart, dashboard, interactive widget, HTML page, SVG graphic, structured report, or code snippet they may want to preview or download, call `create_artifact` (self-contained HTML/CSS/JS, SVG, Markdown, or code — favor crisp Blue, Orange, Yellow, and Slate Gray palettes). Whenever they ask for an image, poster, or artwork, call `venice_image_generate` directly.',
  ]
  if (enabledSkills.length > 0) {
    systemLines.push(
      'Available skills (call `load_skill` for full instructions when helpful):\n' +
        enabledSkills.map((s) => `- \`${s.slug}\`: ${s.description}`).join('\n')
    )
  }
  if (activeSkill) {
    systemLines.push(`\nACTIVE SKILL (${activeSkill.name}):\n${activeSkill.prompt_md}`)
  }

  const tools = buildAllAgentTools(client, cfg)
  const toolMap = new Map(tools.map((t) => [t.name, t]))
  const openaiTools = tools.map((t) => ({
    type: 'function' as const,
    function: {
      name: t.name,
      description: t.description,
      parameters: t.parameters,
    },
  }))

  const messages: ChatMessage[] = [
    { role: 'system', content: systemLines.join('\n\n') },
    ...history.map((m) => ({
      role: (m.role === 'assistant' ? 'assistant' : 'user') as 'user' | 'assistant',
      content: m.content,
    })),
  ]

  const toolCallsTrace: ToolCallTrace[] = []
  const media: MediaAttachment[] = []
  let finalReply = ''

  const envMaxSteps = Number(process.env.HERMES_MAX_STEPS)
  const MAX_STEPS = Number.isFinite(envMaxSteps) && envMaxSteps > 0 ? Math.min(Math.floor(envMaxSteps), 50) : 25
  const envMaxTokens = Number(process.env.HERMES_MAX_TOKENS)
  const optionalMaxTokens = Number.isFinite(envMaxTokens) && envMaxTokens > 0 ? { max_tokens: Math.floor(envMaxTokens) } : {}
  const chatTimeoutMs = Math.max(cfg.timeoutMs, 180_000)

  for (let step = 0; step < MAX_STEPS; step++) {
    let resp: {
      choices?: Array<{
        message?: {
          role?: string
          content?: string | null
          tool_calls?: ChatCompletionToolCall[]
        }
      }>
    }
    try {
      resp = await client.request('/v1/chat/completions', {
        method: 'POST',
        json: {
          model,
          messages,
          tools: openaiTools,
          tool_choice: 'auto',
          temperature: 0.5,
          ...optionalMaxTokens,
        },
        timeoutMs: chatTimeoutMs,
      })
    } catch (err) {
      // Fallback without tools if chosen Venice model rejects tool definitions
      const msg = (err as Error).message
      if (step === 0) {
        try {
          const fallbackResp = await client.request<{ choices?: Array<{ message?: { content?: string } }> }>(
            '/v1/chat/completions',
            {
              method: 'POST',
              json: {
                model,
                messages: messages.map((m) => ({ role: m.role === 'tool' ? 'user' : m.role, content: m.content || '' })),
                temperature: 0.5,
                ...optionalMaxTokens,
              },
              timeoutMs: chatTimeoutMs,
            }
          )
          finalReply = fallbackResp?.choices?.[0]?.message?.content?.trim() || `Agent error: ${msg}`
          break
        } catch (err2) {
          finalReply = `Agent error: ${(err2 as Error).message}`
          break
        }
      }
      finalReply = `Agent encountered an error mid-loop: ${msg}`
      break
    }

    const assistantMsg = resp?.choices?.[0]?.message
    if (!assistantMsg) {
      finalReply = 'No response returned from Venice.'
      break
    }

    const tcs = assistantMsg.tool_calls
    if (!tcs || tcs.length === 0) {
      finalReply = (assistantMsg.content || '').trim() || 'Done.'
      break
    }

    messages.push({
      role: 'assistant',
      content: assistantMsg.content ?? null,
      tool_calls: tcs,
    })

    for (const tc of tcs) {
      const fnName = tc.function?.name || ''
      let args: Record<string, unknown> = {}
      try {
        args = tc.function?.arguments ? (JSON.parse(tc.function.arguments) as Record<string, unknown>) : {}
      } catch {
        args = {}
      }
      const tool = toolMap.get(fnName)
      let result: ToolResult
      if (!tool) {
        result = textErr(`Unknown tool: ${fnName}`)
      } else {
        try {
          result = await tool.run(args)
        } catch (err) {
          result = textErr((err as Error).message)
        }
      }

      const sc = result.structuredContent as Record<string, unknown> | undefined
      if (sc && sc.__artifact === true) {
        media.push({
          type: 'artifact',
          name: String(sc.name || 'Artifact'),
          kind: (sc.kind as MediaAttachment['kind']) || 'markdown',
          content: String(sc.content || ''),
          language: sc.language ? String(sc.language) : undefined,
          mimeType: String(sc.mimeType || 'text/plain'),
        })
      }
      const textChunks: string[] = []
      for (const c of result.content || []) {
        if (c.type === 'text') {
          textChunks.push(c.text)
        } else if (c.type === 'image') {
          media.push({ type: 'image', mimeType: c.mimeType, data: c.data })
          textChunks.push(`[Generated image: ${c.mimeType}]`)
        } else if (c.type === 'audio') {
          media.push({ type: 'audio', mimeType: c.mimeType, data: c.data })
          textChunks.push(`[Generated audio: ${c.mimeType}]`)
        } else if (c.type === 'resource_link') {
          media.push({ type: 'link', url: c.uri, name: c.name, mimeType: c.mimeType })
          textChunks.push(`[Resource: ${c.uri}]`)
        }
      }
      const joined = textChunks.join('\n').slice(0, 32000) || '(no output)'
      toolCallsTrace.push({
        name: fnName,
        args,
        ok: !result.isError,
        preview: joined.slice(0, 260),
      })
      messages.push({
        role: 'tool',
        tool_call_id: tc.id,
        name: fnName,
        content: joined,
      })
    }

    if (step === MAX_STEPS - 1) {
      try {
        const synthResp = await client.request<{ choices?: Array<{ message?: { content?: string } }> }>(
          '/v1/chat/completions',
          {
            method: 'POST',
            json: {
              model,
              messages: [
                ...messages,
                { role: 'user', content: 'Please synthesize everything you gathered from the tool calls above into a complete final answer.' },
              ],
              temperature: 0.5,
              ...optionalMaxTokens,
            },
            timeoutMs: chatTimeoutMs,
          }
        )
        finalReply = synthResp?.choices?.[0]?.message?.content?.trim() || assistantMsg.content?.trim() || 'Completed tool calls.'
      } catch {
        finalReply = assistantMsg.content?.trim() || 'Completed tool calls (reached step limit).'
      }
    }
  }

  // Persist assistant reply
  await queryDb(
    `INSERT INTO agent_messages (thread_id, role, content, tool_calls_json, media_json, source)
     VALUES ($1, 'assistant', $2, $3::jsonb, $4::jsonb, $5)`,
    [
      threadId,
      finalReply,
      toolCallsTrace.length ? JSON.stringify(toolCallsTrace) : null,
      media.length ? JSON.stringify(media) : null,
      source,
    ]
  )

  // Optional TTS audio reply for Galaxy Watch Ultra playback
  let ttsAudioBase64: string | undefined
  if (input.wantTts && finalReply) {
    try {
      const speakText = finalReply.replace(/[#*_`>]/g, '').slice(0, 900)
      const { buffer } = await client.postBinary('/v1/audio/speech', {
        method: 'POST',
        json: {
          model: cfg.defaultTtsModel || 'tts-kokoro',
          input: speakText,
          voice: 'af_heart',
          response_format: 'mp3',
        },
      })
      ttsAudioBase64 = buffer.toString('base64')
    } catch (err) {
      // eslint-disable-next-line no-console
      console.error('[medha-agent] TTS failed:', (err as Error).message)
    }
  }

  // Mirror outputs from web / watch / mobile to Telegram so Telegram shows everything
  let telegramMirrored = false
  if (input.mirrorTelegram !== false && source !== 'telegram') {
    const header = source === 'wearos' ? '⌚ Watch → Hermes' : source === 'android' ? '📱 Phone → Hermes' : '💬 Web → Hermes'
    const tgText = `${header}\n> ${input.message.slice(0, 400)}\n\n${finalReply}`
    telegramMirrored = await sendTelegramMessage(tgText)
    for (const m of media) {
      if (m.type === 'image' && m.data) {
        await sendTelegramPhoto(m.data, m.mimeType || 'image/png', 'Generated by Hermes')
      } else if (m.type === 'audio' && m.data) {
        await sendTelegramAudio(m.data, m.mimeType || 'audio/mpeg', 'Audio from Hermes')
      }
    }
  }

  return {
    threadId,
    reply: finalReply,
    model,
    toolCalls: toolCallsTrace,
    media,
    ttsAudioBase64,
    telegramMirrored,
  }
}
