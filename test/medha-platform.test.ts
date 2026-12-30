import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { z } from 'zod'
import { createWavHeader, isWavBuffer, parseWavInfo, stitchWavBuffers } from '../src/voice/wav.js'
import { extractJsonObject, formatMmSs, cosineSimilarity } from '../src/voice/pipeline.js'
import { zodShapeToJsonSchema } from '../src/agent/schema.js'
import { generatePairingCode, hashDeviceToken, signSessionToken, verifySessionToken } from '../src/auth.js'

function makeTestWav(pcmSamples: number[], sampleRate = 16_000): Buffer {
  const pcm = Buffer.alloc(pcmSamples.length * 2)
  pcmSamples.forEach((v, i) => pcm.writeInt16LE(v, i * 2))
  return Buffer.concat([createWavHeader(pcm.length, { sampleRate, numChannels: 1, bitsPerSample: 16 }), pcm])
}

describe('WAV chunk stitcher', () => {
  it('parses and stitches sequential 16kHz mono PCM WAV chunks seamlessly', () => {
    const chunkA = makeTestWav(new Array(16_000).fill(100)) // 1.0s
    const chunkB = makeTestWav(new Array(8_000).fill(-200)) // 0.5s
    assert.equal(isWavBuffer(chunkA), true)
    const infoA = parseWavInfo(chunkA)
    assert.ok(infoA)
    assert.equal(infoA.sampleRate, 16_000)
    assert.equal(Math.round(infoA.durationSec * 10), 10)

    const merged = stitchWavBuffers([chunkA, chunkB])
    assert.equal(isWavBuffer(merged.buffer), true)
    assert.equal(merged.durationSec, 1.5)
    assert.equal(merged.buffer.length, 44 + (16_000 + 8_000) * 2)
    assert.equal(merged.buffer.readInt16LE(44), 100)
    assert.equal(merged.buffer.readInt16LE(44 + 16_000 * 2), -200)
  })

  it('rejects non-WAV or mismatched sample rate chunks', () => {
    assert.throws(() => stitchWavBuffers([]), /No WAV/)
    assert.throws(() => stitchWavBuffers([Buffer.from('not a wav')]), /not a valid PCM WAV/)
    const c1 = makeTestWav([1, 2], 16_000)
    const c2 = makeTestWav([3, 4], 44_100)
    assert.throws(() => stitchWavBuffers([c1, c2]), /format mismatch/)
  })
})

describe('Voice pipeline helpers', () => {
  it('extracts JSON objects with or without markdown fences', () => {
    const fenced = '```json\n{"title":"Morning Walk","category":"Journal"}\n```'
    assert.deepEqual(extractJsonObject(fenced), { title: 'Morning Walk', category: 'Journal' })
    const noisy = 'Sure! Here is the result: {"title":"Sync","tags":["a"]} hope that helps.'
    assert.deepEqual(extractJsonObject(noisy), { title: 'Sync', tags: ['a'] })
    assert.equal(extractJsonObject('no json here'), null)
  })

  it('formats mm:ss timestamps and computes cosine similarity', () => {
    assert.equal(formatMmSs(0), '00:00')
    assert.equal(formatMmSs(125), '02:05')
    assert.ok(Math.abs(cosineSimilarity([1, 0, 0], [1, 0, 0]) - 1) < 1e-6)
    assert.equal(cosineSimilarity([1, 0], [0, 1]), 0)
  })
})

describe('Zod to OpenAI JSON Schema converter', () => {
  it('converts complex tool shapes accurately', () => {
    const schema = zodShapeToJsonSchema({
      prompt: z.string().min(1).describe('The prompt'),
      count: z.number().int().optional(),
      mode: z.enum(['fast', 'quality']),
      tags: z.array(z.string()).optional(),
    })
    assert.equal(schema.type, 'object')
    assert.deepEqual(schema.required, ['prompt', 'mode'])
    const props = schema.properties as Record<string, Record<string, unknown>>
    assert.equal(props.prompt.type, 'string')
    assert.equal(props.prompt.description, 'The prompt')
    assert.equal(props.count.type, 'integer')
    assert.deepEqual(props.mode.enum, ['fast', 'quality'])
    assert.equal(props.tags.type, 'array')
  })
})

describe('Auth & pairing helpers', () => {
  it('signs and verifies session tokens and rejects tampering', () => {
    process.env.SESSION_SECRET = '0123456789abcdef0123456789abcdef'
    const token = signSessionToken({
      uid: 'u1',
      email: 'vivmuk@gmail.com',
      name: 'Vivek',
      method: 'google',
      exp: Math.floor(Date.now() / 1000) + 300,
    })
    const verified = verifySessionToken(token)
    assert.equal(verified?.email, 'vivmuk@gmail.com')
    assert.equal(verifySessionToken(token + 'x'), null)
  })

  it('generates 6-digit pairing codes and stable token hashes', () => {
    for (let i = 0; i < 10; i++) {
      assert.match(generatePairingCode(), /^\d{6}$/)
    }
    assert.equal(hashDeviceToken('mdh_abc'), hashDeviceToken('mdh_abc'))
    assert.notEqual(hashDeviceToken('mdh_abc'), hashDeviceToken('mdh_xyz'))
  })
})
