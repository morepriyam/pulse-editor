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
 *
 * [confirm] spans half a second of the Pixel 6a's points. With five (100 ms), a short run of points
 * off the line stepped it there and back, and the 1 ms check failed a take whose samples were all
 * there ("The microphone input was interrupted"). A run shorter than [confirm] now only slews the
 * line (0.2 ms a point at most, so reads stay continuous); an offset that stays (input the app
 * never read) still steps once [confirm] points agree. Slewing absorbs an offset below about
 * [gapNs] + ([confirm] - 1) x [maxSlewNs] (6.8 ms).
 */
class VoiceoverInputClock(
  val sampleRate: Double,
  private val gain: Double = 1.0 / 16,
  private val maxSlewNs: Long = 200_000,
  private val gapNs: Long = 2_000_000,
  private val confirm: Int = 25,
) {
  private var baseFrame = 0L
  private var baseNs = 0L
  private var lastPosition = Long.MIN_VALUE
  private var lastNanoTime = Long.MIN_VALUE
  private val offLine = LongArray(confirm)
  private var offLineCount = 0
  var valid = false
    private set

  /** Adds a point; returns the step (ns) when the line moved at once, else 0. */
  fun update(framePosition: Long, nanoTime: Long): Long {
    // Polled once per read but published less often: the same point counts once.
    if (framePosition == lastPosition && nanoTime == lastNanoTime) return 0
    lastPosition = framePosition
    lastNanoTime = nanoTime
    if (!valid) {
      baseFrame = framePosition
      baseNs = nanoTime
      valid = true
      return 0
    }
    val predicted = nsAt(framePosition)
    val error = nanoTime - predicted
    val far = error > gapNs || error < -gapNs
    val sameSide = offLineCount == 0 || (error > 0) == (offLine[offLineCount - 1] > 0)
    offLineCount = if (!far) 0 else if (sameSide) offLineCount + 1 else 1
    if (far) offLine[offLineCount - 1] = error
    val stepped = offLineCount == confirm
    val correction = if (stepped) {
      offLineCount = 0
      offLine.sorted()[confirm / 2]
    } else {
      (error * gain).roundToLong().coerceIn(-maxSlewNs, maxSlewNs)
    }
    baseFrame = framePosition
    baseNs = predicted + correction
    return if (stepped) correction else 0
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
