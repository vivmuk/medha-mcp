/**
 * Audio object storage backed by Railway Bucket (S3-compatible) with automatic
 * local filesystem fallback when S3 env vars are absent (local dev / tests).
 */
import {
  S3Client,
  PutObjectCommand,
  GetObjectCommand,
  DeleteObjectCommand,
} from '@aws-sdk/client-s3'
import { mkdir, readFile, writeFile, unlink, stat } from 'node:fs/promises'
import { createReadStream, existsSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { Readable } from 'node:stream'

interface S3Config {
  endpoint: string
  bucket: string
  region: string
  accessKeyId: string
  secretAccessKey: string
  forcePathStyle: boolean
}

function getS3Config(): S3Config | null {
  const endpoint = process.env.S3_ENDPOINT || process.env.AWS_ENDPOINT_URL
  const bucket = process.env.S3_BUCKET || process.env.AWS_S3_BUCKET_NAME
  const region = process.env.S3_REGION || process.env.AWS_DEFAULT_REGION || 'auto'
  const accessKeyId = process.env.S3_ACCESS_KEY_ID || process.env.AWS_ACCESS_KEY_ID
  const secretAccessKey = process.env.S3_SECRET_ACCESS_KEY || process.env.AWS_SECRET_ACCESS_KEY
  if (!endpoint || !bucket || !accessKeyId || !secretAccessKey) return null
  return {
    endpoint,
    bucket,
    region,
    accessKeyId,
    secretAccessKey,
    // Railway buckets use virtual-host URL style by default; allow explicit opt-in to path-style.
    forcePathStyle: process.env.S3_FORCE_PATH_STYLE === '1',
  }
}

let cachedClient: S3Client | null = null
let cachedSig = ''

function getClient(): { client: S3Client; bucket: string } | null {
  const cfg = getS3Config()
  if (!cfg) return null
  const sig = `${cfg.endpoint}|${cfg.bucket}|${cfg.region}|${cfg.forcePathStyle}`
  if (!cachedClient || cachedSig !== sig) {
    cachedClient = new S3Client({
      endpoint: cfg.endpoint,
      region: cfg.region,
      forcePathStyle: cfg.forcePathStyle,
      credentials: {
        accessKeyId: cfg.accessKeyId,
        secretAccessKey: cfg.secretAccessKey,
      },
    })
    cachedSig = sig
  }
  return { client: cachedClient, bucket: cfg.bucket }
}

export function isS3Configured(): boolean {
  return getS3Config() != null
}

function localPathFor(key: string): string {
  const base = resolve(process.env.LOCAL_AUDIO_DIR || './data/audio')
  const safeKey = key.replace(/^\/+/, '').replace(/\.\./g, '_')
  return join(base, safeKey)
}

export async function putAudio(key: string, buffer: Buffer, contentType: string): Promise<void> {
  const s3 = getClient()
  if (s3) {
    await s3.client.send(
      new PutObjectCommand({
        Bucket: s3.bucket,
        Key: key,
        Body: buffer,
        ContentType: contentType,
      })
    )
    return
  }
  const dest = localPathFor(key)
  await mkdir(dirname(dest), { recursive: true })
  await writeFile(dest, buffer)
}

async function streamToBuffer(body: unknown): Promise<Buffer> {
  if (!body) return Buffer.alloc(0)
  if (Buffer.isBuffer(body)) return body
  if (body instanceof Uint8Array) return Buffer.from(body)
  if (typeof (body as { transformToByteArray?: () => Promise<Uint8Array> }).transformToByteArray === 'function') {
    const arr = await (body as { transformToByteArray: () => Promise<Uint8Array> }).transformToByteArray()
    return Buffer.from(arr)
  }
  const chunks: Buffer[] = []
  for await (const chunk of body as AsyncIterable<Uint8Array | string>) {
    chunks.push(typeof chunk === 'string' ? Buffer.from(chunk) : Buffer.from(chunk))
  }
  return Buffer.concat(chunks)
}

export async function getAudioBuffer(key: string): Promise<Buffer | null> {
  const s3 = getClient()
  if (s3) {
    try {
      const resp = await s3.client.send(
        new GetObjectCommand({ Bucket: s3.bucket, Key: key })
      )
      return await streamToBuffer(resp.Body)
    } catch {
      return null
    }
  }
  const dest = localPathFor(key)
  if (!existsSync(dest)) return null
  return await readFile(dest)
}

export interface AudioStreamResult {
  stream: Readable
  contentType: string
  contentLength?: number
  contentRange?: string
  statusCode: 200 | 206
}

export async function getAudioStream(key: string, rangeHeader?: string): Promise<AudioStreamResult | null> {
  const s3 = getClient()
  if (s3) {
    try {
      const resp = await s3.client.send(
        new GetObjectCommand({
          Bucket: s3.bucket,
          Key: key,
          ...(rangeHeader ? { Range: rangeHeader } : {}),
        })
      )
      if (!resp.Body) return null
      const readable = resp.Body instanceof Readable ? resp.Body : Readable.from(resp.Body as AsyncIterable<Uint8Array>)
      return {
        stream: readable,
        contentType: resp.ContentType || 'audio/wav',
        contentLength: resp.ContentLength,
        contentRange: resp.ContentRange,
        statusCode: resp.ContentRange ? 206 : 200,
      }
    } catch {
      return null
    }
  }
  const dest = localPathFor(key)
  if (!existsSync(dest)) return null
  const info = await stat(dest)
  const total = info.size
  if (rangeHeader) {
    const m = /^bytes=(\d*)-(\d*)$/.exec(rangeHeader.trim())
    if (m) {
      const start = m[1] ? Number(m[1]) : 0
      const end = m[2] ? Math.min(Number(m[2]), total - 1) : total - 1
      if (Number.isFinite(start) && Number.isFinite(end) && start <= end && start < total) {
        return {
          stream: createReadStream(dest, { start, end }),
          contentType: 'audio/wav',
          contentLength: end - start + 1,
          contentRange: `bytes ${start}-${end}/${total}`,
          statusCode: 206,
        }
      }
    }
  }
  return {
    stream: createReadStream(dest),
    contentType: 'audio/wav',
    contentLength: total,
    statusCode: 200,
  }
}

export async function deleteAudio(key: string): Promise<void> {
  const s3 = getClient()
  if (s3) {
    try {
      await s3.client.send(new DeleteObjectCommand({ Bucket: s3.bucket, Key: key }))
    } catch {
      // ignore missing objects on delete
    }
    return
  }
  const dest = localPathFor(key)
  try {
    await unlink(dest)
  } catch {
    // ignore missing file
  }
}
