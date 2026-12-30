/**
 * Pure Node.js PCM WAV parser and zero-dependency stitcher.
 * Concatenates sequential 16kHz 16-bit mono PCM WAV chunks from Wear OS / Android
 * (up to 60 chunks / 1 hour) into a single valid RIFF/WAVE file without ffmpeg.
 */

export interface WavInfo {
  audioFormat: number
  numChannels: number
  sampleRate: number
  bitsPerSample: number
  byteRate: number
  blockAlign: number
  dataOffset: number
  dataSize: number
  durationSec: number
}

export function isWavBuffer(buf: Buffer): boolean {
  return (
    buf.length >= 44 &&
    buf.subarray(0, 4).toString('ascii') === 'RIFF' &&
    buf.subarray(8, 12).toString('ascii') === 'WAVE'
  )
}

export function parseWavInfo(buf: Buffer): WavInfo | null {
  if (!isWavBuffer(buf)) return null

  let offset = 12
  let audioFormat = 0
  let numChannels = 0
  let sampleRate = 0
  let byteRate = 0
  let blockAlign = 0
  let bitsPerSample = 0
  let dataOffset = -1
  let dataSize = 0

  while (offset + 8 <= buf.length) {
    const chunkId = buf.subarray(offset, offset + 4).toString('ascii')
    const chunkSize = buf.readUInt32LE(offset + 4)
    const bodyStart = offset + 8
    if (chunkId === 'fmt ' && chunkSize >= 16 && bodyStart + 16 <= buf.length) {
      audioFormat = buf.readUInt16LE(bodyStart)
      numChannels = buf.readUInt16LE(bodyStart + 2)
      sampleRate = buf.readUInt32LE(bodyStart + 4)
      byteRate = buf.readUInt32LE(bodyStart + 8)
      blockAlign = buf.readUInt16LE(bodyStart + 12)
      bitsPerSample = buf.readUInt16LE(bodyStart + 14)
    } else if (chunkId === 'data') {
      dataOffset = bodyStart
      dataSize = Math.min(chunkSize, Math.max(0, buf.length - bodyStart))
      break
    }
    // Chunks are word-aligned (even byte boundary)
    offset = bodyStart + chunkSize + (chunkSize % 2)
  }

  if (!sampleRate || !numChannels || !bitsPerSample || dataOffset < 0) return null
  const effByteRate = byteRate || (sampleRate * numChannels * bitsPerSample) / 8
  const durationSec = effByteRate > 0 ? dataSize / effByteRate : 0

  return {
    audioFormat,
    numChannels,
    sampleRate,
    bitsPerSample,
    byteRate: effByteRate,
    blockAlign: blockAlign || (numChannels * bitsPerSample) / 8,
    dataOffset,
    dataSize,
    durationSec,
  }
}

export function createWavHeader(
  pcmDataLength: number,
  opts: { sampleRate?: number; numChannels?: number; bitsPerSample?: number } = {}
): Buffer {
  const sampleRate = opts.sampleRate ?? 16_000
  const numChannels = opts.numChannels ?? 1
  const bitsPerSample = opts.bitsPerSample ?? 16
  const blockAlign = (numChannels * bitsPerSample) / 8
  const byteRate = sampleRate * blockAlign

  const header = Buffer.alloc(44)
  header.write('RIFF', 0, 'ascii')
  header.writeUInt32LE(36 + pcmDataLength, 4)
  header.write('WAVE', 8, 'ascii')
  header.write('fmt ', 12, 'ascii')
  header.writeUInt32LE(16, 16) // PCM fmt chunk size
  header.writeUInt16LE(1, 20) // PCM format
  header.writeUInt16LE(numChannels, 22)
  header.writeUInt32LE(sampleRate, 24)
  header.writeUInt32LE(byteRate, 28)
  header.writeUInt16LE(blockAlign, 32)
  header.writeUInt16LE(bitsPerSample, 34)
  header.write('data', 36, 'ascii')
  header.writeUInt32LE(pcmDataLength, 40)
  return header
}

export interface StitchResult {
  buffer: Buffer
  durationSec: number
  sampleRate: number
  numChannels: number
  bitsPerSample: number
}

/**
 * Stitch sequential PCM WAV buffers sharing the same format into one valid RIFF/WAVE buffer.
 * Throws if buffers are empty or not compatible PCM WAV files.
 */
export function stitchWavBuffers(buffers: Buffer[]): StitchResult {
  if (buffers.length === 0) {
    throw new Error('No WAV buffers supplied for stitching')
  }
  const first = parseWavInfo(buffers[0])
  if (!first || first.audioFormat !== 1) {
    throw new Error('First chunk is not a valid PCM WAV buffer')
  }

  const pcmSlices: Buffer[] = []
  let totalData = 0
  for (let i = 0; i < buffers.length; i++) {
    const info = parseWavInfo(buffers[i])
    if (!info || info.audioFormat !== 1) {
      throw new Error(`Chunk ${i} is not a valid PCM WAV buffer`)
    }
    if (
      info.sampleRate !== first.sampleRate ||
      info.numChannels !== first.numChannels ||
      info.bitsPerSample !== first.bitsPerSample
    ) {
      throw new Error(
        `Chunk ${i} format mismatch (${info.sampleRate}Hz/${info.numChannels}ch/${info.bitsPerSample}bit vs ${first.sampleRate}Hz/${first.numChannels}ch/${first.bitsPerSample}bit)`
      )
    }
    const slice = buffers[i].subarray(info.dataOffset, info.dataOffset + info.dataSize)
    pcmSlices.push(slice)
    totalData += slice.length
  }

  const header = createWavHeader(totalData, {
    sampleRate: first.sampleRate,
    numChannels: first.numChannels,
    bitsPerSample: first.bitsPerSample,
  })
  const merged = Buffer.concat([header, ...pcmSlices], 44 + totalData)
  const durationSec = first.byteRate > 0 ? totalData / first.byteRate : 0

  return {
    buffer: merged,
    durationSec: Math.round(durationSec * 100) / 100,
    sampleRate: first.sampleRate,
    numChannels: first.numChannels,
    bitsPerSample: first.bitsPerSample,
  }
}
