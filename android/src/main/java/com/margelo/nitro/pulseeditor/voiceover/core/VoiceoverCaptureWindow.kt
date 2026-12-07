package com.margelo.nitro.pulseeditor.voiceover.core

import kotlin.math.max
import kotlin.math.min

/**
 * At the last frame a fit-enabled recording continues against the capture clock until release.
 * Returning an end in source-timeline ms keeps the tail available for a later rate change.
 * A port of ios/VoiceoverCaptureWindow.swift.
 */
object VoiceoverCaptureWindow {
  fun endMs(pictureMs: Double, durationMs: Double, startMs: Double, elapsedMs: Double, allowOverrun: Boolean, holdPicture: Boolean = false): Double {
    if (holdPicture) return startMs + elapsedMs
    val end = min(durationMs, max(startMs, pictureMs))
    if (!allowOverrun || end < durationMs - 1) return end
    return max(end, startMs + elapsedMs)
  }
}
