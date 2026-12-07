// MergePlan's clip window at a video's end (#365). Host-only: no phone, emulator or media files.
import com.margelo.nitro.pulseeditor.MergeClip
import com.margelo.nitro.pulseeditor.ProbeResult
import com.margelo.nitro.pulseeditor.ProbeVideo
import com.margelo.nitro.pulseeditor.Transfer
import com.margelo.nitro.pulseeditor.merge.MergeException
import com.margelo.nitro.pulseeditor.merge.MergePlan

fun check(ok: Boolean, what: () -> String) { if (!ok) { System.err.println("FAIL: ${what()}"); kotlin.system.exitProcess(1) } }

fun main() {
  // A 12 s, 30 fps file: 360 frames, the last starting at 11966.67 ms.
  val video = ProbeVideo("h264", 1080.0, 1920.0, 0.0, false, 30.0, 6e6, 8.0, Transfer.SDR, 12_000.0)
  val media = ProbeResult(12_000.0, video, null)
  val noFps = ProbeResult(12_000.0, null, null)
  fun clip(startMs: Double, endMs: Double, speed: Double = 1.0) = MergeClip("file:///x.mp4", startMs, endMs, speed, false, 0.0, false, null)
  val lastFrameUs = 359L * 1_000_000 / 30 // 11_966_666

  // A split 9.5 ms before the end, stored as [11990.5, 12000]: rounds onto the end. It plays as
  // the last frame instead of failing the timeline.
  for (startMs in listOf(11_990.5, 11_984.0, 11_999.4)) {
    val (s, e) = MergePlan.windowUs(clip(startMs, 12_000.0), media)!!
    check(s == lastFrameUs) { "start $startMs: $s" }
    check(e in 11_999_000..12_000_000) { "end $startMs: $e" }
    check(MergePlan.timelineMs(clip(startMs, 12_000.0), media) == 33.0) { "length $startMs" }
  }
  // Without a frame rate the grid is 1 µs, so only a start under 0.5 µs before the end rounds onto
  // it: the last ms.
  val (ns, ne) = MergePlan.windowUs(clip(11_999.9996, 12_000.0), noFps)!!
  check(ns == 11_999_000L && ne == 12_000_000L) { "no fps: $ns-$ne" }
  // At 0.5x the same source window: still the last frame (timeline length whole ms).
  val (ss, se) = MergePlan.windowUs(clip(11_990.5, 12_000.0, 0.5), media)!!
  check(ss == lastFrameUs && se <= 12_000_000) { "slow: $ss-$se" }
  check(MergePlan.timelineMs(clip(11_990.5, 12_000.0, 0.5), media) == 66.0) { "slow length" }
  // A start before the last half frame is unchanged: its nearest frame.
  check(MergePlan.windowUs(clip(11_980.0, 12_000.0), media)!!.first == lastFrameUs) { "inside" }
  check(MergePlan.windowUs(clip(11_000.0, 12_000.0), media)!!.first == 11_000_000L) { "earlier" }

  val held = clip(1000.0, 3000.0, 2.0).copy(holdEndMs = 1500.0)
  check(MergePlan.motionMs(held, media) == 1000.0)
  check(MergePlan.timelineMs(held, media) == 2500.0)
  check(MergePlan.windowUs(held, media) == MergePlan.windowUs(held.copy(holdEndMs = null), media))
  check(MergePlan.needsRender(clip(0.0, 12_000.0).copy(holdEndMs = 100.0)))

  // A start at or past the end still throws.
  for (startMs in listOf(12_000.0, 12_010.0, 15_000.0)) {
    val threw = try { MergePlan.windowUs(clip(startMs, startMs + 500), media); false } catch (e: MergeException) { true }
    check(threw) { "start $startMs should throw" }
  }
  println("merge window: ok")
}
