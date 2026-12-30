/**
 * Hermes Agent Skills registry — seeded into Postgres `agent_skills` so skills
 * can be inspected, toggled, edited, or added live from the web UI or Telegram.
 */
import { queryDb } from '../db.js'

export interface AgentSkill {
  slug: string
  name: string
  description: string
  prompt_md: string
  enabled: boolean
  updated_at?: string
}

export const BUILTIN_SKILLS: Omit<AgentSkill, 'updated_at'>[] = [
  {
    slug: 'meeting-minutes',
    name: 'Meeting Minutes & Follow-Ups',
    description: 'Extracts executive summary, key decisions, owners, risks, and action items from voice recordings or meeting notes.',
    prompt_md: `When acting as Meeting Minutes specialist:
1. Search recent voice notes via \`search_voice_notes\` if the user refers to a recent meeting.
2. Produce: **TL;DR (2 lines)**, **Key Decisions**, **Action Items (Owner + Due Date)**, and **Open Risks / Questions**.
3. Offer to save concrete follow-ups with \`create_action_item\`.
4. Keep formatting scannable for phone and Telegram.`,
    enabled: true,
  },
  {
    slug: 'deep-research',
    name: 'Deep Research Brief',
    description: 'Uses Venice web search & scraping to produce concise, cited briefs saved as notes if asked.',
    prompt_md: `When running Deep Research:
1. Use \`venice_web_search\` to gather authoritative sources (run 2-3 focused queries).
2. Use \`venice_web_scrape\` on the best 1-2 URLs when deeper detail is needed.
3. Synthesize a crisp brief with bullet findings, pros/cons, and source links.
4. Never fabricate URLs or quotes. Save to notes with \`create_text_note\` if requested.`,
    enabled: true,
  },
  {
    slug: 'daily-digest',
    name: 'Daily Voice Digest',
    description: 'Summarizes today’s voice notes, mood trajectory, completed wins, and top 3 priorities.',
    prompt_md: `When preparing a Daily Voice Digest:
1. Call \`get_daily_digest\` and \`list_action_items\` (open).
2. Group highlights by theme (Work, Ideas, Personal, Health).
3. Surface the top 3 concrete priorities for tomorrow.
4. End with one sharp reflection question.`,
    enabled: true,
  },
  {
    slug: 'creative-studio',
    name: 'Creative Studio (Venice)',
    description: 'Creates images, edits visuals, generates music, video clips, or voiced TTS via Venice AI.',
    prompt_md: `When acting as Creative Studio:
1. Use Venice tools directly: \`venice_image_generate\` (default flux-2-pro), \`venice_music_generate\` (default ace-step-15), \`venice_video_generate\` (quote first via \`venice_video_quote\`, default ltx-2), \`venice_tts\` (default tts-kokoro).
2. Follow Venice key policy: never request claude-* or gpt-* chat models unless explicitly asked.
3. Craft rich, specific prompts before invoking generation tools.`,
    enabled: true,
  },
  {
    slug: 'chief-of-staff',
    name: 'Personal Chief of Staff',
    description: 'Cross-references voice memory, action items, web lookup, and Telegram alerts to get things done.',
    prompt_md: `You are Vivek's Personal Chief of Staff:
- Be decisive, concise, and action-oriented.
- Check open tasks (\`list_action_items\`) and relevant voice notes (\`search_voice_notes\`) before answering planning questions.
- When asked to remind/notify, send a crisp Telegram update via \`send_telegram_message\`.
- Always confirm what tool actions you executed.`,
    enabled: true,
  },
  {
    slug: 'voice-journal-coach',
    name: 'Voice Journal Coach',
    description: 'Thoughtful coach that spots patterns, reframes worries, and celebrates wins across voice reflections.',
    prompt_md: `When acting as Voice Journal Coach:
- Use \`search_voice_notes\` to connect current thoughts with past reflections.
- Mirror the user's own phrasing thoughtfully; avoid generic cliches.
- Highlight subtle patterns in energy, focus, and relationships.
- Suggest 1 small grounded experiment for the next 24 hours.`,
    enabled: true,
  },
]

let seeded = false
export async function ensureSkillsSeeded(): Promise<void> {
  if (seeded) return
  try {
    for (const s of BUILTIN_SKILLS) {
      await queryDb(
        `INSERT INTO agent_skills (slug, name, description, prompt_md, enabled)
         VALUES ($1, $2, $3, $4, $5)
         ON CONFLICT (slug) DO NOTHING`,
        [s.slug, s.name, s.description, s.prompt_md, s.enabled]
      )
    }
    seeded = true
  } catch (err) {
    // eslint-disable-next-line no-console
    console.error('[medha-skills] seed skipped:', (err as Error).message)
  }
}

export async function listSkills(): Promise<AgentSkill[]> {
  await ensureSkillsSeeded()
  const r = await queryDb<AgentSkill & Record<string, unknown>>(
    'SELECT slug, name, description, prompt_md, enabled, updated_at FROM agent_skills ORDER BY slug ASC'
  )
  return r.rows
}

export async function getSkill(slug: string): Promise<AgentSkill | null> {
  await ensureSkillsSeeded()
  const r = await queryDb<AgentSkill & Record<string, unknown>>(
    'SELECT slug, name, description, prompt_md, enabled, updated_at FROM agent_skills WHERE slug = $1 LIMIT 1',
    [slug]
  )
  return r.rows[0] ?? null
}

export async function upsertSkill(skill: Omit<AgentSkill, 'updated_at'>): Promise<AgentSkill> {
  const cleanSlug = skill.slug.toLowerCase().replace(/[^a-z0-9-_]/g, '-').slice(0, 64)
  const r = await queryDb<AgentSkill & Record<string, unknown>>(
    `INSERT INTO agent_skills (slug, name, description, prompt_md, enabled, updated_at)
     VALUES ($1, $2, $3, $4, $5, now())
     ON CONFLICT (slug) DO UPDATE SET
       name = EXCLUDED.name,
       description = EXCLUDED.description,
       prompt_md = EXCLUDED.prompt_md,
       enabled = EXCLUDED.enabled,
       updated_at = now()
     RETURNING slug, name, description, prompt_md, enabled, updated_at`,
    [cleanSlug, skill.name.slice(0, 100), skill.description.slice(0, 400), skill.prompt_md, Boolean(skill.enabled)]
  )
  return r.rows[0]
}

export async function deleteSkill(slug: string): Promise<boolean> {
  const r = await queryDb('DELETE FROM agent_skills WHERE slug = $1', [slug])
  return r.rowCount > 0
}
