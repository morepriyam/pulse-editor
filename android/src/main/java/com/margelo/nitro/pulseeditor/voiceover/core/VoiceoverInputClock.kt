package com.margelo.nitro.pulseeditor.voiceover.core

import kotlin.math.roundToLong

/**
 * Maps the microphone's frame counter (frames read since startRecording) to the monotonic clock
 * (System.nanoTime, AudioTimestamp.TIMEBASE_MONOTONIC, Media3's releaseTimeNs) from
 * AudioRecord.getTimestamp, polled once per read.
 *
 * Each new timestamp is a point near the input's sample line. On a Pixel 6a a point arrives every
 * 20 ms, mostly within 0.5 ms of the line, but single points come up to 4 ms late and the next
 * one is back on the line (android/jvm-tests/src/main/resources/pixel6a-audiorecord-timestamps.txt).
 * So the line never jumps to a point: it moves toward each one by [gain] of its error, at most
 * [maxSlewNs], which follows clock drift (microseconds a second) while keeping consecutive reads
 * continuous well inside the samples' 1 ms check (VoiceoverSamples). Only [confirm] points in a
 * row more than [gapNs] off on the same side move the line at once, by their median: lost input
 * (frames the app never read) then shows as a step and fails the take, as on iOS.
 */
class VoiceoverInputClock(
  val sampleRate: Double,
  private val gain: Double = 1.0 / 16,
  private val maxSlewNs: Long = 200_000,
  private val gapNs: Long = 2_000_000,
  private val confirm: Int = 5,
) {
  private var baseFrame = 0L
  private var baseNs = 0L
  private var lastPosition = Long.MIN_VALUE
  private var lastNanoTime = Long.MIN_VALUE
  private val offLine = LongArray(confirm)
  private var offLineCount = 0
  var valid = false
    private set

  fun update(framePosition: Long, nanoTime: Long) {
    // Polled once per read but published less often: the same point counts once.
    if (framePosition == lastPosition && nanoTime == lastNanoTime) return
    lastPosition = framePosition
    lastNanoTime = nanoTime
    if (!valid) {
      baseFrame = framePosition
      baseNs = nanoTime
      valid = true
      return
    }
    val predicted = nsAt(framePosition)
    val error = nanoTime - predicted
    val far = error > gapNs || error < -gapNs
    val sameSide = offLineCount == 0 || (error > 0) == (offLine[offLineCount - 1] > 0)
    offLineCount = if (!far) 0 else if (sameSide) offLineCount + 1 else 1
    if (far) offLine[offLineCount - 1] = error
    val correction = if (offLineCount == confirm) {
      offLineCount = 0
      offLine.sorted()[confirm / 2]
    } else {
      (error * gain).roundToLong().coerceIn(-maxSlewNs, maxSlewNs)
    }
    baseFrame = framePosition
    baseNs = predicted + correction
  }

  /** The monotonic time, in ns, at which [frame] was captured. */
  fun nsAt(frame: Long): Long = baseNs + ((frame - baseFrame) * 1e9 / sampleRate).roundToLong()

  fun reset() {
    valid = false
    lastPosition = Long.MIN_VALUE
    lastNanoTime = Long.MIN_VALUE
    offLineCount = 0
  }
}
