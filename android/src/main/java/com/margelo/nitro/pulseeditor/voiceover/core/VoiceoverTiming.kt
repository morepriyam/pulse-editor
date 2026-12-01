package com.margelo.nitro.pulseeditor.voiceover.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * The preview's voiceover arithmetic, from ios/HybridPulsePreview.swift (startVoiceover,
 * finishVoiceover, the periodic stall check), kept pure for JVM tests. Host times are seconds
 * on the monotonic clock. On iOS the press is the anchor (the player starts at that host time);
 * on Android the anchor is derived from the first moving frame (see [anchorNs]).
 */
object VoiceoverTiming {
  /** VoiceoverTake without its uri. */
  data class Take(
    val startMs: Double,
    val endMs: Double,
    val durationMs: Double,
    val sourceStartMs: Double,
    val pressToPlaybackMs: Double,
    val pressToCaptureMs: Double,
    val stopAlignmentMs: Double,
    val audioVideoOffsetMs: Double,
  )

  /**
   * HybridPulsePreview.swift:410-418. [anchorHost] is the host time at which the picture showed
   * [startMs]; [pressHost] the start command (equal to the anchor on iOS).
   */
  fun take(
    startMs: Double, endMs: Double, anchorHost: Double, pressHost: Double,
    firstHostSeconds: Double, capturedDurationMs: Double, pressToPlaybackMs: Double,
  ): Take {
    val offset = max(0.0, (firstHostSeconds - anchorHost) * 1000)
    // The input has a discrete sample grid; never ask storage/preview to trim beyond its last
    // sample when the player's paused time falls a fraction of a sample later.
    val capturedEnd = min(endMs, startMs + offset + capturedDurationMs)
    return Take(
      startMs = startMs + offset, endMs = capturedEnd, durationMs = capturedDurationMs, sourceStartMs = 0.0,
      pressToPlaybackMs = pressToPlaybackMs, pressToCaptureMs = max(0.0, (firstHostSeconds - pressHost) * 1000),
      stopAlignmentMs = capturedDurationMs - max(0.0, endMs - startMs - offset), audioVideoOffsetMs = offset,
    )
  }

  /** The capture cutoff for a release at [hostNow]: never past the picture's end of the take. */
  fun stopHost(hostNow: Double, anchorHost: Double, startMs: Double, endMs: Double): Double =
    min(hostNow, anchorHost + (endMs - startMs) / 1000)

  /** At release: the picture fell behind (or ran ahead of) the capture clock before its end. */
  fun stalledAtStop(endMs: Double, durationMs: Double, startMs: Double, elapsedMs: Double, fps: Double): Boolean =
    endMs < durationMs - 1 && abs(elapsedMs - (endMs - startMs)) > max(20.0, 1000 / max(1.0, fps))

  /** While playing: the picture is too far from where the capture clock says it should be. */
  fun drifted(pictureMs: Double, startMs: Double, elapsedMs: Double, fps: Double): Boolean =
    abs(pictureMs - (startMs + elapsedMs)) > max(50.0, 1500 / max(1.0, fps))

  /** The first frame released after the press that shows the picture moving past [startMs]. */
  fun isMovingFrame(presentationTimeUs: Long, releaseTimeNs: Long, startMs: Double, pressNs: Long): Boolean =
    releaseTimeNs > pressNs && presentationTimeUs > startMs * 1000 + 1000

  /**
   * The monotonic time (ns) at which the picture showed timeline time [startMs]: the frame at
   * [presentationTimeUs] is on screen [displayLatencyNs] after its release time, and the picture
   * moves at the capture clock's rate.
   */
  fun anchorNs(releaseTimeNs: Long, presentationTimeUs: Long, startMs: Double, displayLatencyNs: Long): Long =
    releaseTimeNs + displayLatencyNs - ((presentationTimeUs - startMs * 1000) * 1000).roundToLong()
}
