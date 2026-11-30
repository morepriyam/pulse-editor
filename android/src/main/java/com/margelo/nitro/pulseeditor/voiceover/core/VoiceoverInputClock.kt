package com.margelo.nitro.pulseeditor.voiceover.core

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Maps the microphone's frame counter (frames read since startRecording) to the monotonic clock
 * (System.nanoTime, AudioTimestamp.TIMEBASE_MONOTONIC, Media3's releaseTimeNs) from
 * AudioRecord.getTimestamp, polled once per read.
 *
 * Each timestamp is a point on the input's sample line. The line is kept while new points fall
 * within [jitterNs] of it, so timestamp jitter never reaches the samples' continuity check
 * (VoiceoverSamples, 1 ms); a point further off moves the line there. A slow sample-clock drift
 * then shows as steps of at most [jitterNs], inside that check; a real gap (lost input) shows as
 * a step past it and fails the take.
 */
class VoiceoverInputClock(val sampleRate: Double, private val jitterNs: Long = 500_000) {
  private var baseFrame = 0L
  private var baseNs = 0L
  var valid = false
    private set

  fun update(framePosition: Long, nanoTime: Long) {
    if (valid && abs(nsAt(framePosition) - nanoTime) <= jitterNs) return
    baseFrame = framePosition
    baseNs = nanoTime
    valid = true
  }

  /** The monotonic time, in ns, at which [frame] was captured. */
  fun nsAt(frame: Long): Long = baseNs + ((frame - baseFrame) * 1e9 / sampleRate).roundToLong()

  fun reset() {
    valid = false
  }
}
