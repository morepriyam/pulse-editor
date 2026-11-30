package com.margelo.nitro.pulseeditor.media

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import com.margelo.nitro.pulseeditor.voiceover.CafHeader
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/**
 * Reads a linear PCM CAF file (an iOS voiceover take, from a .pulse transfer) for Media3: the
 * player, Transformer and [com.margelo.nitro.pulseeditor.ExtractAudio] all see 16-bit PCM
 * (`audio/raw`), whatever the file holds (iOS writes Float32), so every path is Media3's most
 * common one. Seeks are frame-exact: every frame is a sync sample. Header parsing is
 * [CafHeader] (plain Kotlin, tested on the JVM).
 */
@OptIn(UnstableApi::class)
internal class CafExtractor : Extractor {
  private lateinit var output: ExtractorOutput
  private var track: TrackOutput? = null
  private var header: CafHeader? = null
  private var totalFrames = 0L
  /** The next frame to read, and bytes to skip before it (after a seek back to the header). */
  private var frame = 0L
  private var skipBytes = 0L
  private var input = ByteArray(0)
  private var pcm = ByteArray(0)

  override fun sniff(input: ExtractorInput): Boolean {
    val head = ByteArray(8)
    if (!input.peekFully(head, 0, 8, /* allowEndOfInput= */ true)) return false
    return CafHeader.isCaf(head)
  }

  override fun init(output: ExtractorOutput) {
    this.output = output
  }

  override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
    val h = header ?: readHeader(input).also { header = it }
    if (skipBytes > 0) {
      // Back at the top after the header was read (a seek to 0): skip to the samples.
      skip(input, skipBytes)
      skipBytes = 0
    }
    val remaining = totalFrames - frame
    if (remaining <= 0) return Extractor.RESULT_END_OF_INPUT
    val frames = min(remaining, CHUNK_FRAMES.toLong()).toInt()
    val bytes = frames * h.bytesPerFrame
    if (this.input.size < bytes) this.input = ByteArray(bytes)
    if (!input.readFully(this.input, 0, bytes, /* allowEndOfInput= */ true)) return Extractor.RESULT_END_OF_INPUT
    val outBytes = frames * h.channels * 2
    if (pcm.size < outBytes) pcm = ByteArray(outBytes)
    h.toPcm16(this.input, 0, frames, pcm)
    val t = track!!
    t.sampleData(ParsableByteArray(pcm, outBytes), outBytes)
    t.sampleMetadata(timeUs(frame, h), C.BUFFER_FLAG_KEY_FRAME, outBytes, 0, null)
    frame += frames
    return Extractor.RESULT_CONTINUE
  }

  private fun readHeader(input: ExtractorInput): CafHeader {
    val h = try {
      CafHeader.parse(object : CafHeader.Source {
        override fun read(count: Int): ByteArray = ByteArray(count).also { input.readFully(it, 0, count) }

        override fun skip(count: Long) = skip(input, count)
      })
    } catch (e: IllegalArgumentException) {
      throw ParserException.createForMalformedContainer(e.message, e)
    }
    totalFrames = h.frames(input.length)
    if (totalFrames < 0) throw ParserException.createForMalformedContainer("The CAF file's length is unknown.", null)
    val t = output.track(0, C.TRACK_TYPE_AUDIO)
    t.format(
      Format.Builder()
        .setContainerMimeType(MimeTypes.AUDIO_RAW)
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setSampleRate(h.sampleRate.toInt())
        .setChannelCount(h.channels)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .setAverageBitrate((h.sampleRate * h.channels * 16).toInt())
        .setPeakBitrate((h.sampleRate * h.channels * 16).toInt())
        .setMaxInputSize(CHUNK_FRAMES * h.channels * 2)
        .build(),
    )
    t.durationUs(timeUs(totalFrames, h))
    track = t
    output.endTracks()
    output.seekMap(Seeks(h, totalFrames))
    frame = 0
    return h
  }

  override fun seek(position: Long, timeUs: Long) {
    val h = header ?: return
    if (position < h.dataOffset) {
      skipBytes = h.dataOffset - position
      frame = 0
    } else {
      skipBytes = 0
      frame = ((position - h.dataOffset) / h.bytesPerFrame).coerceIn(0, totalFrames)
    }
  }

  private fun skip(input: ExtractorInput, count: Long) {
    var left = count
    while (left > 0) {
      val n = min(left, Int.MAX_VALUE.toLong()).toInt()
      input.skipFully(n)
      left -= n
    }
  }

  override fun release() {}

  /** Frame-exact seeks: a target time goes to the first frame at or after it, so no sample before it plays. */
  private class Seeks(private val h: CafHeader, private val frames: Long) : SeekMap {
    override fun isSeekable() = true

    override fun getDurationUs() = timeUs(frames, h)

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
      val f = ceil(timeUs * h.sampleRate / 1_000_000.0 - 1e-6).toLong().coerceIn(0, maxOf(0, frames - 1))
      return SeekMap.SeekPoints(SeekPoint(timeUs(f, h), h.dataOffset + f * h.bytesPerFrame))
    }
  }

  private companion object {
    /** Frames per sample handed to Media3 (~21 ms at 48 kHz): the most a clipped end runs over. */
    const val CHUNK_FRAMES = 1024

    fun timeUs(frame: Long, h: CafHeader): Long = floor(frame * 1_000_000.0 / h.sampleRate).toLong()
  }
}
