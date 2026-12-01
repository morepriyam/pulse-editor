package com.margelo.nitro.pulseeditor.voiceover

/**
 * The header of a Core Audio Format (CAF) file holding linear PCM: what iOS writes for a
 * voiceover take (measured: 48 kHz mono Float32, little-endian, chunks desc, chan, free, data;
 * samples from byte 4096). Plain Kotlin, so it runs in the JVM tests; the Media3 side is
 * [com.margelo.nitro.pulseeditor.media.CafExtractor].
 *
 * Layout (Apple's CAF spec, all big-endian): "caff", version 1, flags; then chunks of a 4-byte
 * type and a signed 64-bit size. `desc` comes first; `data` starts with a 4-byte edit count and
 * may have size -1 (runs to the end of the file). Only linear PCM is read: compressed CAF (AAC,
 * with a `pakt` table) is refused.
 */
class CafHeader(
  val sampleRate: Double,
  val channels: Int,
  val bitsPerChannel: Int,
  val isFloat: Boolean,
  val littleEndian: Boolean,
  /** The first byte of the first sample (after the data chunk's edit count). */
  val dataOffset: Long,
  /** Sample bytes, or -1 when the data chunk runs to the end of the file. */
  val dataBytes: Long,
) {
  val bytesPerFrame: Int get() = channels * bitsPerChannel / 8

  /** Whole frames in the file (`fileLength` is used when the data chunk runs to the end; -1 if unknown). */
  fun frames(fileLength: Long): Long = when {
    dataBytes >= 0 -> dataBytes / bytesPerFrame
    fileLength >= 0 -> maxOf(0L, fileLength - dataOffset) / bytesPerFrame
    else -> -1L
  }

  /**
   * `frames` whole frames from `input` (at `offset`) → interleaved 16-bit little-endian PCM in
   * `output`. Float is scaled by 32768 and clipped (as Apple's converter does); wider integers
   * keep their top 16 bits.
   */
  fun toPcm16(input: ByteArray, offset: Int, frames: Int, output: ByteArray) {
    val samples = frames * channels
    val width = bitsPerChannel / 8
    for (i in 0 until samples) {
      val at = offset + i * width
      val value: Int = if (isFloat) {
        val x = if (width == 4) java.lang.Float.intBitsToFloat(word(input, at, 4).toInt()).toDouble()
        else java.lang.Double.longBitsToDouble(word(input, at, 8))
        when {
          x.isNaN() -> 0
          else -> Math.round(x * 32768.0).coerceIn(-32768L, 32767L).toInt()
        }
      } else {
        // Sign-extend the sample, then keep its top 16 bits.
        val raw = word(input, at, width)
        val shift = 64 - bitsPerChannel
        val signed = (raw shl shift) shr shift
        (signed shr (bitsPerChannel - 16)).toInt()
      }
      output[i * 2] = value.toByte()
      output[i * 2 + 1] = (value shr 8).toByte()
    }
  }

  /** `width` bytes at `at` as an unsigned integer, in the file's byte order. */
  private fun word(b: ByteArray, at: Int, width: Int): Long {
    var v = 0L
    for (k in 0 until width) {
      val byte = b[at + if (littleEndian) width - 1 - k else k].toLong() and 0xFF
      v = (v shl 8) or byte
    }
    return v
  }

  /** What the header parser reads from: the file from its first byte, in order. */
  interface Source {
    /** Exactly `count` bytes, or an [IllegalArgumentException] at the end of the file. */
    fun read(count: Int): ByteArray

    fun skip(count: Long)
  }

  companion object {
    private const val FLAG_IS_FLOAT = 1L
    private const val FLAG_IS_LITTLE_ENDIAN = 2L

    /** Whether these first bytes (at least 8) start a CAF file. */
    fun isCaf(head: ByteArray): Boolean =
      head.size >= 8 && head[0] == 'c'.code.toByte() && head[1] == 'a'.code.toByte() && head[2] == 'f'.code.toByte() &&
        head[3] == 'f'.code.toByte() && head[4] == 0.toByte() && head[5] == 1.toByte()

    /** Reads the file header and every chunk up to the samples; the source is left at the first sample. */
    fun parse(source: Source): CafHeader {
      val head = source.read(8)
      require(isCaf(head)) { "Not a CAF file." }
      var position = 8L
      var desc: ByteArray? = null
      while (true) {
        val chunk = source.read(12)
        position += 12
        val type = String(chunk, 0, 4, Charsets.US_ASCII)
        val size = be(chunk, 4, 8)
        when (type) {
          "desc" -> {
            require(size >= 32) { "The CAF audio description is too short." }
            desc = source.read(32)
            source.skip(size - 32)
            position += size
          }
          "data" -> {
            val description = requireNotNull(desc) { "The CAF file has no audio description before its samples." }
            source.read(4) // Edit count.
            position += 4
            require(size == -1L || size >= 4) { "The CAF data chunk is too short." }
            return fromDescription(description, position, if (size == -1L) -1L else size - 4)
          }
          else -> {
            require(size >= 0) { "The CAF chunk $type has no size." }
            source.skip(size)
            position += size
          }
        }
      }
    }

    private fun fromDescription(d: ByteArray, dataOffset: Long, dataBytes: Long): CafHeader {
      val sampleRate = java.lang.Double.longBitsToDouble(be(d, 0, 8))
      val format = String(d, 8, 4, Charsets.US_ASCII)
      val flags = be(d, 12, 4)
      val bytesPerPacket = be(d, 16, 4)
      val framesPerPacket = be(d, 20, 4)
      val channels = be(d, 24, 4)
      val bits = be(d, 28, 4)
      require(format == "lpcm") { "CAF audio in '$format' isn't supported (only linear PCM)." }
      require(sampleRate.isFinite() && sampleRate in 1000.0..768_000.0) { "The CAF sample rate $sampleRate is out of range." }
      require(channels in 1..8) { "The CAF file has $channels channels." }
      val isFloat = flags and FLAG_IS_FLOAT != 0L
      require(if (isFloat) bits == 32L || bits == 64L else bits == 16L || bits == 24L || bits == 32L) {
        "${bits}-bit ${if (isFloat) "float" else "integer"} CAF audio isn't supported."
      }
      require(framesPerPacket == 1L && bytesPerPacket == channels * bits / 8) { "Non-interleaved or packed CAF audio isn't supported." }
      return CafHeader(sampleRate, channels.toInt(), bits.toInt(), isFloat, flags and FLAG_IS_LITTLE_ENDIAN != 0L, dataOffset, dataBytes)
    }

    /** `width` big-endian bytes at `at` (8 bytes come back as a signed Long). */
    private fun be(b: ByteArray, at: Int, width: Int): Long {
      var v = 0L
      for (k in 0 until width) v = (v shl 8) or (b[at + k].toLong() and 0xFF)
      return v
    }
  }
}
