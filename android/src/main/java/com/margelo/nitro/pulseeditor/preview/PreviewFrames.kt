package com.margelo.nitro.pulseeditor.preview

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Frame math for the preview's seeks (plain Kotlin, checked on the JVM in android/jvm-tests).
 * A clip's place on the timeline: it starts at `startMs` and lasts `durationMs`, its window starts
 * `trimStartMs` into its file, it plays at `speed`, and its source frames are on `fps` (the
 * clip's average rate). `canvasFps` is the composition's frame rate.
 */
internal object PreviewFrames {
  /** The clip's frames come faster than the canvas's (sped up, or a higher frame rate): it plays on the canvas's grid. */
  fun spedPastCanvas(fps: Double, speed: Double, canvasFps: Double): Boolean =
    1000 / fps / speed < 1000 / canvasFps.coerceAtLeast(1.0) - 0.01

  /**
   * Where the frame showing at `timeMs` (inside the clip) starts on the timeline: the time a seek
   * goes to, since Media3's exact seek shows the first frame starting at or after it.
   *
   * Sped up past the canvas rate, the clip plays on the canvas's frame grid (merge keeps a frame
   * per canvas frame), counted from the clip's start. The clip's last canvas frame can start after
   * its last source frame does (that frame is still the picture there, as playing to the end and
   * the export show), and a paused seek past a clip's last frame start draws nothing on Android:
   * the composition kept the frame it had before (#32). So that seek goes to the last frame's start.
   */
  fun frameStartMs(
    timeMs: Double, startMs: Double, durationMs: Double, trimStartMs: Double, speed: Double, fps: Double, canvasFps: Double,
  ): Double {
    // The window's first frame (it starts on one).
    val first = ceil(trimStartMs * fps / 1000 - 1e-6)
    if (spedPastCanvas(fps, speed, canvasFps)) {
      val outputMs = 1000 / canvasFps.coerceAtLeast(1.0)
      val gridMs = startMs + floor((timeMs - startMs) / outputMs + 1e-6) * outputMs
      // The last source frame starting inside the window (which ends durationMs × speed into the file).
      val last = maxOf(first, ceil((trimStartMs + durationMs * speed) * fps / 1000 - 1e-6) - 1)
      return minOf(gridMs, startMs + (last * 1000 / fps - trimStartMs) / speed)
    }
    val sourceMs = trimStartMs + (timeMs - startMs) * speed
    val frame = maxOf(first, floor(sourceMs * fps / 1000 + 1e-6))
    return startMs + (frame * 1000 / fps - trimStartMs) / speed
  }
}
