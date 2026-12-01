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

  /**
   * While playing and at release: the picture is too far from where the capture clock says it
   * should be. iOS checks the release against one frame (20 ms at least) because its player starts
   * at a host time; Android's picture is held to display refreshes and its first half second can
   * run a vsync or two slow (Pixel 6a: the frame-based anchor moved up to 24 ms), so the release
   * uses this tolerance too.
   */
  fun drifted(pictureMs: Double, startMs: Double, elapsedMs: Double, fps: Double): Boolean =
    abs(pictureMs - (startMs + elapsedMs)) > driftToleranceMs(fps)

  /** max(50 ms, 1.5 frames). */
  fun driftToleranceMs(fps: Double): Double = max(50.0, 1500 / max(1.0, fps))

  /**
   * The picture's timeline time (ms) at [nowNs], from the newest frame released to the screen:
   * [ptsUs] shown at [shownNs] (release time + display latency), moving on at the capture clock's
   * rate until its successor is due ([holdMs], a frame), after which it holds: a stall shows as
   * the picture falling behind. A frame not shown yet gives the time before it. Not
   * Player.currentPosition: CompositionPlayer reports the furthest of its sequence players (the
   * narration lanes' among them), which leads or lags the picture by tens of milliseconds as
   * playback starts.
   */
  fun pictureMs(ptsUs: Long, shownNs: Long, nowNs: Long, holdMs: Double): Double =
    ptsUs / 1000.0 + min((nowNs - shownNs) / 1e6, holdMs)

  /** The first frame released after the press that shows the picture moving past [startMs]. */
  fun isMovingFrame(presentationTimeUs: Long, releaseTimeNs: Long, startMs: Double, pressNs: Long): Boolean =
    releaseTimeNs > pressNs && presentationTimeUs > startMs * 1000 + 1000

  /**
   * The take's anchor from the moving frames' own estimates ([anchorNs]), each paired with when
   * its frame is shown: the median of those shown in the second half of [settleNs] after the
   * first ([firstShownNs]), or of all of them for a take released sooner. As playback starts,
   * Media3 can release the first frames a refresh or a frame late and then skip one to catch up
   * (Pixel 6a: estimates 129 ms after the press for 0.2 s, then 96 ms for the rest of the take),
   * so the first frame alone can misplace the take by a frame.
   */
  fun settledAnchorNs(estimates: List<Pair<Long, Long>>, firstShownNs: Long, settleNs: Long): Long {
    val settled = settleWindow(estimates, firstShownNs, settleNs)
    return settled.map { it.second }.sorted()[settled.size / 2]
  }

  /** The estimates [settledAnchorNs] takes its median of. */
  fun settleWindow(estimates: List<Pair<Long, Long>>, firstShownNs: Long, settleNs: Long): List<Pair<Long, Long>> =
    estimates.filter { it.first - firstShownNs >= settleNs / 2 }.ifEmpty { estimates }

  /**
   * The monotonic time (ns) at which the picture showed timeline time [startMs]: the frame at
   * [presentationTimeUs] is on screen [displayLatencyNs] after its release time, and the picture
   * moves at the capture clock's rate.
   */
  fun anchorNs(releaseTimeNs: Long, presentationTimeUs: Long, startMs: Double, displayLatencyNs: Long): Long =
    releaseTimeNs + displayLatencyNs - ((presentationTimeUs - startMs * 1000) * 1000).roundToLong()
}
