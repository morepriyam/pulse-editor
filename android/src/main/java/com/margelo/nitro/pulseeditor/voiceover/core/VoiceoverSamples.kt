package com.margelo.nitro.pulseeditor.voiceover.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** A voiceover failure with the message the person sees (iOS: NSError domain PulseVoiceover). */
class VoiceoverError(val code: Int, message: String) : Exception(message) {
  companion object {
    fun noCapture() = VoiceoverError(3, "No microphone audio was captured.")
    fun inputInterrupted() = VoiceoverError(5, "The microphone input was interrupted. Try recording this take again.")
  }
}

/** Where a take's 16-bit mono samples go (a WAV file on the phone, memory in the JVM tests). */
interface PcmSink {
  fun write(samples: ShortArray, offset: Int, count: Int)
  fun close()
}

/**
 * One take's PCM writer: a port of ios/VoiceoverSamples.swift. Input host timestamps (seconds on
 * the monotonic clock), rather than read arrival times, select samples. Kept free of android.* so
 * the exact capture/trim path runs as a JVM test on synthetic, timestamped chunks.
 */
class VoiceoverSamples(val sampleRate: Double, sink: PcmSink, val start: Double) {
  var stop = Double.POSITIVE_INFINITY
  private var sink: PcmSink? = sink
  private var first = Double.NaN
  private var frames = 0L
  private var failure: Exception? = null
  private var nextInputHost: Double? = null

  class Finished(val firstHostSeconds: Double, val durationMs: Double)

  /** [count] mono samples from [samples], the first of which was captured at [host] seconds. */
  fun append(samples: ShortArray, count: Int, host: Double) {
    if (failure != null) return
    val out = sink ?: return
    val rate = sampleRate
    // Both edges use the same sample grid: a chunk spanning the press keeps its opening, and one
    // arriving after release still contributes samples that preceded the pause.
    val lower = max(0, min(count, ceil((start - host) * rate - 1e-6).toInt()))
    val upper = if (stop.isFinite()) max(0, min(count, ceil((stop - host) * rate - 1e-6).toInt())) else count
    if (upper <= lower) return
    val includedHost = host + lower / rate
    // Read arrival may be delayed, but sample timestamps must stay continuous. A lost or reordered
    // chunk must fail the take instead of pulling later speech ahead of the picture. Allow at most
    // 1 ms (or two sample frames) for host/sample clock edge quantization.
    val tolerance = max(0.001, 2 / rate)
    if (abs(includedHost - (nextInputHost ?: start)) > tolerance) {
      failure = VoiceoverError.inputInterrupted()
      return
    }
    try {
      out.write(samples, lower, upper - lower)
      if (first.isNaN()) first = includedHost
      frames += (upper - lower).toLong()
      nextInputHost = includedHost + (upper - lower) / rate
    } catch (e: Exception) {
      failure = e
    }
  }

  /** Closes the file before it becomes visible to its caller. */
  fun finish(): Finished {
    val out = sink
    sink = null
    try {
      out?.close()
    } catch (e: Exception) {
      if (failure == null) failure = e
    }
    failure?.let { throw it }
    if (frames <= 0 || !first.isFinite() || sampleRate <= 0) throw VoiceoverError.noCapture()
    return Finished(first, frames / sampleRate * 1000)
  }
}
