package com.margelo.nitro.pulseeditor.checks

import com.margelo.nitro.pulseeditor.preview.PreviewFrames
import kotlin.math.abs
import kotlin.math.floor
import kotlin.system.exitProcess

/** PreviewFrames: where the preview's seeks go (#32: the last canvas frame of a sped-up clip). */
private var failures = 0
private var count = 0

private fun check(name: String, ok: Boolean, detail: String = "") {
  count++
  if (ok) println("ok $name") else { failures++; println("FAIL $name $detail") }
}

private fun near(a: Double, b: Double) = abs(a - b) < 1e-6

fun main() {
  // 1.1x, 30 fps clip on a 30 fps canvas, end trimmed: window 0..55198 ms of source = 50180 ms of
  // timeline (the Pixel's 1.1x e). The last canvas frame starts at 50166.67, after source frame
  // 1655's start (55166.67 / 1.1 = 50151.52): the seek goes to 1655's start.
  run {
    val last = 1655 * 1000 / 30.0 / 1.1
    val at = PreviewFrames.frameStartMs(50166.67, 0.0, 50180.0, 0.0, 1.1, 30.0, 30.0)
    check("1.1x end: last canvas frame seeks to the last source frame", near(at, last), "got $at want $last")
    check("1.1x end: seek ms lands at or before that frame", floor(at) <= last && floor(at) > last - 1)
    val mid = PreviewFrames.frameStartMs(30010.0, 0.0, 50180.0, 0.0, 1.1, 30.0, 30.0)
    check("1.1x mid: canvas grid unchanged", near(mid, 900 * 1000 / 30.0), "got $mid")
  }
  // 1.1x d: endMs 56000 -> timeline 50909, lastFrameAt 50900 -> source frame 1679.
  run {
    val at = PreviewFrames.frameStartMs(50900.0, 0.0, 50909.0, 0.0, 1.1, 30.0, 30.0)
    val last = 1679 * 1000 / 30.0 / 1.1
    check("1.1x d: seeks to frame 1679", near(at, last), "got $at want $last")
  }
  // 1.25x with a trimmed start and a slot later on the timeline.
  run {
    val trim = 1000.0 // frame 30
    val dur = 8050.0 // source 1000..11062.5: frames 30..331; the last canvas frame starts at 8033.33, frame 331 at 8026.67
    val at = PreviewFrames.frameStartMs(5000.0 + 8049.0, 5000.0, dur, trim, 1.25, 30.0, 30.0)
    val last = 5000.0 + (331 * 1000 / 30.0 - trim) / 1.25
    check("1.25x end with start trim: last frame", near(at, last), "got $at want $last")
    check("1.25x clip start: its first frame", near(PreviewFrames.frameStartMs(5000.0, 5000.0, dur, trim, 1.25, 30.0, 30.0), 5000.0))
  }
  // Every canvas time in sped clips: never past the last source frame start, never before the grid's previous frame.
  run {
    var ok = true
    for (speed in listOf(1.1, 1.25, 1.5, 2.0)) for (endFrame in 100..160) {
      val windowMs = endFrame * 1000 / 30.0
      val dur = floor(windowMs / speed / 1.0 + 1e-6)
      val lastStart = (kotlin.math.ceil(dur * speed * 30 / 1000 - 1e-6) - 1) * 1000 / 30.0 / speed
      var t = 0.0
      while (t < dur) {
        val at = PreviewFrames.frameStartMs(t, 0.0, dur, 0.0, speed, 30.0, 30.0)
        if (at > lastStart + 1e-6 || at > t + 1e-6 || at < t - 1000 / 30.0 - 1e-6) ok = false
        t += 7.0
      }
    }
    check("sped clips: seeks stay inside the clip's frames", ok)
  }
  // 1x is unchanged: the frame containing the time.
  run {
    val at = PreviewFrames.frameStartMs(50180.0, 0.0, 50190.0, 0.0, 1.0, 30.0, 30.0)
    check("1x: frame containing the time", near(at, 1505 * 1000 / 30.0), "got $at")
    check("1x: not sped past canvas", !PreviewFrames.spedPastCanvas(30.0, 1.0, 30.0))
    check("1.1x: sped past canvas", PreviewFrames.spedPastCanvas(30.0, 1.1, 30.0))
  }
  println("$count checks, $failures failed")
  if (failures > 0) exitProcess(1)
}
