/**
 * Minimal recursive Zod -> OpenAI JSON Schema converter so all 31 existing
 * Venice MCP tools can be invoked natively by the Hermes Agent tool-calling loop.
 */
import type { z } from 'zod'

interface ZodDefLike {
  typeName?: string
  description?: string
  innerType?: { _def: ZodDefLike }
  schema?: { _def: ZodDefLike }
  type?: { _def: ZodDefLike }
  shape?: () => Record<string, { _def: ZodDefLike; description?: string }>
  values?: string[]
  value?: unknown
  options?: Array<{ _def: ZodDefLike }>
  checks?: Array<{ kind: string; value?: unknown }>
  defaultValue?: () => unknown
}

export function zodToJsonSchema(schema: { _def?: ZodDefLike; description?: string }): Record<string, unknown> {
  const def = schema?._def
  if (!def) return { type: 'object' }
  const typeName = def.typeName
  const desc = def.description || schema.description

  const withDesc = (obj: Record<string, unknown>): Record<string, unknown> => {
    if (desc && !obj.description) return { ...obj, description: desc }
    return obj
  }

  switch (typeName) {
    case 'ZodOptional':
    case 'ZodNullable':
    case 'ZodDefault':
    case 'ZodCatch':
      return withDesc(zodToJsonSchema(def.innerType as unknown as { _def: ZodDefLike }))
    case 'ZodEffects':
      return withDesc(zodToJsonSchema(def.schema as unknown as { _def: ZodDefLike }))
    case 'ZodString':
      return withDesc({ type: 'string' })
    case 'ZodNumber': {
      const isInt = def.checks?.some((c) => c.kind === 'int')
      return withDesc({ type: isInt ? 'integer' : 'number' })
    }
    case 'ZodBoolean':
      return withDesc({ type: 'boolean' })
    case 'ZodEnum':
      return withDesc({ type: 'string', enum: def.values ?? [] })
    case 'ZodLiteral':
      return withDesc({ type: typeof def.value === 'number' ? 'number' : typeof def.value === 'boolean' ? 'boolean' : 'string', enum: [def.value] })
    case 'ZodArray':
      return withDesc({
        type: 'array',
        items: zodToJsonSchema(def.type as unknown as { _def: ZodDefLike }),
      })
    case 'ZodObject': {
      const shape = typeof def.shape === 'function' ? def.shape() : {}
      const properties: Record<string, unknown> = {}
      const required: string[] = []
      for (const [k, v] of Object.entries(shape)) {
        properties[k] = zodToJsonSchema(v)
        const vt = v?._def?.typeName
        if (vt !== 'ZodOptional' && vt !== 'ZodDefault') required.push(k)
      }
      return withDesc({
        type: 'object',
        properties,
        ...(required.length ? { required } : {}),
      })
    }
    case 'ZodUnion':
    case 'ZodDiscriminatedUnion': {
      const opts = (def.options ?? []).map((o) => zodToJsonSchema(o))
      return withDesc({ anyOf: opts.length ? opts : [{ type: 'string' }] })
    }
    case 'ZodRecord':
      return withDesc({ type: 'object', additionalProperties: true })
    case 'ZodAny':
    case 'ZodUnknown':
    default:
      return withDesc({ type: 'string' })
  }
}

export function zodShapeToJsonSchema(shape: z.ZodRawShape): Record<string, unknown> {
  const properties: Record<string, unknown> = {}
  const required: string[] = []
  for (const [key, field] of Object.entries(shape)) {
    const f = field as unknown as { _def?: ZodDefLike; description?: string }
    properties[key] = zodToJsonSchema(f)
    const t = f?._def?.typeName
    if (t !== 'ZodOptional' && t !== 'ZodDefault') required.push(key)
  }
  return {
    type: 'object',
    properties,
    ...(required.length ? { required } : {}),
  }
}
