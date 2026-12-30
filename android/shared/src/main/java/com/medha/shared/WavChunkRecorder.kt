package com.medha.shared

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Continuous zero-gap PCM WAV chunk recorder optimized for Wear OS Galaxy Watch Ultra.
 * Records 16kHz / 16-bit / mono PCM (~1.92 MB/min), rotates every 60 seconds into a valid
 * standalone .wav file, and enforces a 1-hour (3600s) max cap (~115 MB total).
 */
class WavChunkRecorder(
    private val outputDir: File,
    private val onChunkReady: (file: File, seq: Int, durationSec: Int) -> Unit,
    private val onProgress: (elapsedSec: Int, amplitude: Float) -> Unit,
    private val onMaxReached: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private var workerThread: Thread? = null
    @Volatile private var elapsedSeconds: Int = 0

    fun isRecording(): Boolean = running.get()
    fun isPaused(): Boolean = paused.get()
    fun elapsedSec(): Int = elapsedSeconds

    fun togglePause(): Boolean {
        val next = !paused.get()
        paused.set(next)
        return next
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running.getAndSet(true)) return
        paused.set(false)
        elapsedSeconds = 0
        outputDir.mkdirs()

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val bufferSize = maxOf(minBuf * 2, READ_BUFFER_BYTES)

        workerThread = Thread({
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                running.set(false)
                recorder.release()
                throw IllegalStateException("AudioRecord failed to initialize on microphone")
            }

            var seq = 0
            var chunkFile = newChunkFile(seq)
            var raf = openWavFile(chunkFile)
            var chunkDataBytes = 0L
            var totalDataBytes = 0L
            var lastProgressMs = 0L
            val readBuf = ByteArray(READ_BUFFER_BYTES)
            val bytesPerChunk = (CHUNK_DURATION_SEC * BYTE_RATE).toLong()
            val maxTotalBytes = (MAX_DURATION_SEC * BYTE_RATE).toLong()

            try {
                recorder.startRecording()
                while (running.get()) {
                    if (paused.get()) {
                        Thread.sleep(100)
                        continue
                    }
                    val n = recorder.read(readBuf, 0, readBuf.size)
                    if (n <= 0) {
                        Thread.sleep(20)
                        continue
                    }
                    raf.write(readBuf, 0, n)
                    chunkDataBytes += n
                    totalDataBytes += n
                    elapsedSeconds = (totalDataBytes / BYTE_RATE).toInt()

                    val now = System.currentTimeMillis()
                    if (now - lastProgressMs >= 150) {
                        lastProgressMs = now
                        onProgress(elapsedSeconds, computeRms(readBuf, n))
                    }

                    if (chunkDataBytes >= bytesPerChunk) {
                        finalizeWavHeader(raf, chunkDataBytes)
                        raf.close()
                        val finished = chunkFile
                        val finishedSeq = seq
                        val durSec = (chunkDataBytes / BYTE_RATE).toInt().coerceAtLeast(1)
                        onChunkReady(finished, finishedSeq, durSec)
                        seq += 1
                        chunkFile = newChunkFile(seq)
                        raf = openWavFile(chunkFile)
                        chunkDataBytes = 0L
                    }

                    if (totalDataBytes >= maxTotalBytes) {
                        running.set(false)
                        onMaxReached()
                        break
                    }
                }
            } finally {
                try {
                    recorder.stop()
                } catch (_: Exception) {}
                recorder.release()
                try {
                    if (chunkDataBytes > 0L) {
                        finalizeWavHeader(raf, chunkDataBytes)
                        raf.close()
                        val durSec = (chunkDataBytes / BYTE_RATE).toInt().coerceAtLeast(1)
                        onChunkReady(chunkFile, seq, durSec)
                    } else {
                        raf.close()
                        chunkFile.delete()
                    }
                } catch (_: Exception) {}
            }
        }, "medha-wav-recorder").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stopAndJoin(timeoutMs: Long = 4000L) {
        running.set(false)
        paused.set(false)
        try {
            workerThread?.join(timeoutMs)
        } catch (_: InterruptedException) {}
        workerThread = null
    }

    private fun newChunkFile(seq: Int): File =
        File(outputDir, "chunk_%04d.wav".format(seq))

    private fun openWavFile(file: File): RandomAccessFile {
        val raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        raf.write(ByteArray(44)) // Placeholder RIFF header
        return raf
    }

    private fun finalizeWavHeader(raf: RandomAccessFile, dataBytes: Long) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        header.putInt((36L + dataBytes).toInt())
        header.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        header.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        header.putInt(16) // PCM fmt chunk size
        header.putShort(1) // Audio format = PCM
        header.putShort(CHANNELS.toShort())
        header.putInt(SAMPLE_RATE)
        header.putInt(BYTE_RATE)
        header.putShort(BLOCK_ALIGN.toShort())
        header.putShort(BITS_PER_SAMPLE.toShort())
        header.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        header.putInt(dataBytes.toInt())
        raf.seek(0)
        raf.write(header.array())
    }

    private fun computeRms(buf: ByteArray, len: Int): Float {
        if (len < 2) return 0f
        var sum = 0.0
        val samples = len / 2
        var i = 0
        while (i + 1 < len) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sum += norm * norm
            i += 2
        }
        return (sqrt(sum / samples) * 3.5).toFloat().coerceIn(0f, 1f)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val BITS_PER_SAMPLE = 16
        const val BLOCK_ALIGN = (CHANNELS * BITS_PER_SAMPLE) / 8
        const val BYTE_RATE = SAMPLE_RATE * BLOCK_ALIGN // 32,000 bytes/sec (~1.92 MB/min)
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        const val READ_BUFFER_BYTES = 4096
        const val CHUNK_DURATION_SEC = 60
        const val MAX_DURATION_SEC = 3600 // 1 hour max per recording session
    }
}
