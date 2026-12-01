package com.margelo.nitro.pulseeditor.voiceover.core

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * A take as a 16-bit PCM WAV (no AAC priming to trim later): a 44-byte header whose RIFF and data
 * sizes are written when the take finishes. A killed app leaves a file with zero sizes behind.
 */
class WavWriter(val file: File, val sampleRate: Int = 48_000, val channels: Int = 1) : PcmSink {
  private val out = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
  private var dataBytes = 0L
  private var bytes = ByteArray(0)
  private var closed = false

  init {
    out.write(header(sampleRate, channels, 0))
  }

  override fun write(samples: ShortArray, offset: Int, count: Int) {
    check(!closed) { "The WAV file is closed." }
    val size = count * 2
    if (bytes.size < size) bytes = ByteArray(size)
    for (i in 0 until count) {
      val s = samples[offset + i].toInt()
      bytes[2 * i] = s.toByte()
      bytes[2 * i + 1] = (s shr 8).toByte()
    }
    out.write(bytes, 0, size)
    dataBytes += size
  }

  override fun close() {
    if (closed) return
    closed = true
    out.close()
    check(dataBytes <= 0xFFFF_FFFFL - 36) { "The take is too long for a WAV file." }
    RandomAccessFile(file, "rw").use { raf ->
      raf.seek(4)
      raf.write(le32(36 + dataBytes))
      raf.seek(40)
      raf.write(le32(dataBytes))
    }
  }

  companion object {
    const val HEADER_BYTES = 44

    /** The canonical 44-byte PCM header for [dataBytes] of 16-bit samples. */
    fun header(sampleRate: Int, channels: Int, dataBytes: Long): ByteArray {
      val blockAlign = channels * 2
      return "RIFF".toByteArray(Charsets.US_ASCII) + le32(36 + dataBytes) + "WAVE".toByteArray(Charsets.US_ASCII) +
        "fmt ".toByteArray(Charsets.US_ASCII) + le32(16) + le16(1) + le16(channels) + le32(sampleRate.toLong()) +
        le32(sampleRate.toLong() * blockAlign) + le16(blockAlign) + le16(16) +
        "data".toByteArray(Charsets.US_ASCII) + le32(dataBytes)
    }

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
  }
}
