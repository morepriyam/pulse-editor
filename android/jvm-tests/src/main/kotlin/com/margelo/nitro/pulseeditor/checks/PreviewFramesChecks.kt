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
  val f = 1000 / 30.0
  // The frame a seek to `at` shows in a clip at 0 (first source frame starting at or after it).
  fun shown(at: Double, speed: Double) = kotlin.math.ceil(floor(at) * speed / f - 1e-6).toInt()
  // The frame merge keeps for the clip's last canvas frame: the first source frame at or after the
  // last canvas frame that has one, in a window of `durationMs` (no start trim).
  fun mergeLast(durationMs: Double, speed: Double): Int {
    val lastFrame = kotlin.math.ceil(durationMs * speed / f - 1e-6).toInt() - 1
    var n = floor((durationMs - 1e-9) / f).toInt()
    while (n * f > lastFrame * f / speed + 1e-6) n--
    return kotlin.math.ceil(n * f * speed / f - 1e-6).toInt()
  }
  // Pixel 1.1x e: window 50180 ms; its last canvas frame (50166.67) starts after frame 1655
  // (50151.52), the last: the seek goes a canvas frame earlier, where merge keeps 1655.
  run {
    val at = PreviewFrames.frameStartMs(50166.67, 0.0, 50180.0, 0.0, 1.1, 30.0, 30.0)
    check("1.1x e: a canvas frame earlier", near(at, 1504 * f), "got $at")
    check("1.1x e: shows 1655", shown(at, 1.1) == 1655, "got ${shown(at, 1.1)}")
    val mid = PreviewFrames.frameStartMs(30010.0, 0.0, 50180.0, 0.0, 1.1, 30.0, 30.0)
    check("1.1x mid: canvas grid unchanged", near(mid, 900 * f), "got $mid")
  }
  // Pixel 1.1x d: endMs 56000 -> timeline 50909, lastFrameAt 50900 -> 1679, as play and export.
  run {
    val at = PreviewFrames.frameStartMs(50900.0, 0.0, 50909.0, 0.0, 1.1, 30.0, 30.0)
    check("1.1x d: shows 1679", shown(at, 1.1) == 1679, "got $at -> ${shown(at, 1.1)}")
  }
  // Emulator: two source frames (1980 at 60000, 1981 at 60030.3) before the last canvas frame
  // (60033.3), which has none: merge ends on 1980.
  run {
    val at = PreviewFrames.frameStartMs(60033.4, 0.0, 60050.0, 0.0, 1.1, 30.0, 30.0)
    check("1.1x two frames in the last canvas frame: 1980", shown(at, 1.1) == 1980, "got $at -> ${shown(at, 1.1)}")
  }
  // 1.25x with a trimmed start and a slot later on the timeline: source 1000..11062.5 (frames
  // 30..331); the last canvas frame (8033.33 in) starts after 331 (8026.67): one earlier, 8000.
  run {
    val trim = 1000.0
    val at = PreviewFrames.frameStartMs(5000.0 + 8049.0, 5000.0, 8050.0, trim, 1.25, 30.0, 30.0)
    check("1.25x end with start trim: a canvas frame earlier", near(at, 13000.0), "got $at")
    check("1.25x clip start: its first frame", near(PreviewFrames.frameStartMs(5000.0, 5000.0, 8050.0, trim, 1.25, 30.0, 30.0), 5000.0))
  }
  // Every end at 1.1x to 2x: the last canvas frame's seek shows the frame merge ends on, and
  // every seek stays on the grid at or before the time.
  run {
    var ok = true
    var detail = ""
    for (speed in listOf(1.1, 1.2, 1.25, 1.5, 2.0)) for (endFrame in 100..400) {
      val dur = floor(endFrame * f / speed + 1e-6)
      val at = PreviewFrames.frameStartMs(dur - 0.5, 0.0, dur, 0.0, speed, 30.0, 30.0)
      if (shown(at, speed) != mergeLast(dur, speed)) { ok = false; detail = "speed $speed end $endFrame: ${shown(at, speed)} vs ${mergeLast(dur, speed)}" }
      var t = 0.0
      while (t < dur) {
        val g = PreviewFrames.frameStartMs(t, 0.0, dur, 0.0, speed, 30.0, 30.0)
        if (g > t + 1e-6 || g < t - 2 * f - 1e-6) ok = false
        t += 7.0
      }
    }
    check("sped clips: the last canvas frame shows merge's last frame", ok, detail)
  }
  // 1x is unchanged: the frame containing the time.
  run {
    val at = PreviewFrames.frameStartMs(50180.0, 0.0, 50190.0, 0.0, 1.0, 30.0, 30.0)
    check("1x: frame containing the time", near(at, 1505 * f), "got $at")
    check("1x: not sped past canvas", !PreviewFrames.spedPastCanvas(30.0, 1.0, 30.0))
    check("1.1x: sped past canvas", PreviewFrames.spedPastCanvas(30.0, 1.1, 30.0))
  }
  println("$count checks, $failures failed")
  if (failures > 0) exitProcess(1)
}
