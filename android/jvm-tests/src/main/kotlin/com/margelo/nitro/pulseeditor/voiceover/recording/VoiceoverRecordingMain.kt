// Checks Android voiceover recording's plain-Kotlin core (android/src/main/java/.../voiceover/core)
// on a JVM, with no Android build:
//
//   gradle --offline -q -p android/jvm-tests run
//   gradle --stop
//
// The vectors are tests/voiceover-samples.swift's (the capture window, seven takes at 44.1 and
// 48 kHz in 256-frame chunks, the empty, missing and reordered captures), plus Android's own path:
// 5 ms reads, the take's anchor known only after the press (VoiceoverInput's kept chunks), the
// AudioTimestamp line (jitter, drift, single late points, a lost read, and the Pixel 6a's own
// timestamps replayed), the take arithmetic, the WAV header and file
// ownership (tests/voiceover-file-ownership.swift). Prints one line per check (`ok` or
// `FAIL <section>: <name>: <detail>`), the count, and exits 1 when any check fails.

package com.margelo.nitro.pulseeditor.voiceover.recording

import com.margelo.nitro.pulseeditor.voiceover.core.PcmSink
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverCaptureWindow
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverError
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverFileOwnership
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverInput
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverInputClock
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverSamples
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverStallWatch
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverTiming
import com.margelo.nitro.pulseeditor.voiceover.core.WavWriter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlin.system.exitProcess

object VoiceoverRecordingMain {
  private var passed = 0
  private var failed = 0

  private fun check(ok: Boolean, section: String, name: String, detail: () -> String = { "" }) {
    if (ok) {
      passed++
      println("ok      $section: $name")
    } else {
      failed++
      println("FAIL    $section: $name: ${detail()}")
    }
  }

  private fun <T> same(section: String, name: String, actual: T, expected: T) =
    check(actual == expected, section, name) { "expected $expected, got $actual" }

  /** A take's samples in memory. */
  private class MemorySink : PcmSink {
    var data = ShortArray(1 shl 16)
    var size = 0
    var closed = false

    override fun write(samples: ShortArray, offset: Int, count: Int) {
      check(!closed) { "write after close" }
      if (size + count > data.size) data = data.copyOf(max(data.size * 2, size + count))
      System.arraycopy(samples, offset, data, size, count)
      size += count
    }

    override fun close() {
      closed = true
    }
  }

  /** The synthetic input: sample n of the stream is n % 127 (as the Swift test's ramp). */
  private fun pattern(frame: Long): Short = (frame % 127).toShort()
  private fun chunk(frame: Long, count: Int) = ShortArray(count) { pattern(frame + it) }

  /** Every sample of [sink] is the stream's, from frame [first]: none skipped, repeated or reordered. */
  private fun samplesIntact(sink: MemorySink, first: Long): Boolean {
    for (i in 0 until sink.size) if (sink.data[i] != pattern(first + i)) return false
    return true
  }

  private fun errorCode(block: () -> Unit): Int? = try {
    block()
    null
  } catch (e: VoiceoverError) {
    e.code
  }

  private const val ANCHOR = 12_345.0
  private val RATES = listOf(44_100.0, 48_000.0)
  /** tests/voiceover-samples.swift: a one-minute capture, five quick takes and a retake at 23.853 s. */
  private val TAKES = listOf(
    0.013 to 60.0, 0.017 to 0.31, 0.327 to 0.23, 0.557 to 0.49, 1.047 to 0.37, 1.417 to 0.41, 23.853 to 0.137,
  )

  private fun window() {
    val s = "window"
    fun end(picture: Double, elapsed: Double, fit: Boolean = true) =
      VoiceoverCaptureWindow.endMs(pictureMs = picture, durationMs = 10_000.0, startMs = 2000.0, elapsedMs = elapsed, allowOverrun = fit)
    same(s, "before the end: the picture's time", end(8500.0, 6502.0), 8500.0)
    same(s, "at the end without fit: the end", end(10_000.0, 9000.0, fit = false), 10_000.0)
    same(s, "at the end with fit: the capture clock", end(10_000.0, 9000.0), 11_000.0)
    same(s, "excess audio kept for the host to decline the fit", end(10_000.0, 10_400.0), 12_400.0)
    same(s, "a held one-frame still at the end uses the input clock",
      VoiceoverCaptureWindow.endMs(33.0, 33.0, 33.0, 4250.0, allowOverrun = false, holdPicture = true), 4283.0)
    same(s, "a held still in the middle can end before the next beat",
      VoiceoverCaptureWindow.endMs(2000.0, 10_000.0, 2000.0, 250.0, allowOverrun = false, holdPicture = true), 2250.0)
    same(s, "a paused time before the start: the start", end(1500.0, 10.0), 2000.0)
  }

  /** The Swift vectors through VoiceoverSamples itself, in [chunkFrames]-frame chunks. */
  private fun samples(rate: Double, chunkFrames: Int) {
    val s = "samples ${rate.toInt()} Hz, $chunkFrames-frame chunks"
    for ((index, take) in TAKES.withIndex()) {
      val (offset, length) = take
      val start = ANCHOR + offset
      val stop = start + length
      val sink = MemorySink()
      val writer = VoiceoverSamples(rate, sink, start)
      writer.stop = stop
      val firstFrame = max(0L, floor(offset * rate / chunkFrames).toLong() * chunkFrames - chunkFrames)
      val lastFrame = ceil((offset + length) * rate / chunkFrames).toLong() * chunkFrames + chunkFrames
      var frame = firstFrame
      while (frame < lastFrame) {
        writer.append(chunk(frame, chunkFrames), chunkFrames, ANCHOR + frame / rate)
        frame += chunkFrames
      }
      val finished = writer.finish()
      val expectedFirst = ceil(offset * rate - 1e-6).toLong()
      val expectedLast = ceil((offset + length) * rate - 1e-6).toLong()
      val frames = expectedLast - expectedFirst
      val name = "take $index (${offset}s + ${length}s)"
      same(s, "$name: sample count", sink.size.toLong(), frames)
      check(abs(finished.firstHostSeconds - (ANCHOR + expectedFirst / rate)) < 1e-8, s, "$name: first included sample's time") {
        "${finished.firstHostSeconds} vs ${ANCHOR + expectedFirst / rate}"
      }
      check(abs(finished.durationMs - frames / rate * 1000) < 1e-6, s, "$name: duration") { "${finished.durationMs}" }
      check(abs((finished.firstHostSeconds - start) * 1000) <= 1000 / rate + 1e-6, s, "$name: < 1 sample from the press") {
        "${(finished.firstHostSeconds - start) * 1000} ms"
      }
      check(samplesIntact(sink, expectedFirst), s, "$name: every sample preserved in order")
      check(sink.closed, s, "$name: closed by finish")
    }
    same(s, "empty capture fails (code 3)", errorCode { VoiceoverSamples(rate, MemorySink(), ANCHOR).finish() }, 3)
    // A missing or repeated read must not silently concatenate later speech at an earlier picture
    // position.
    for ((name, secondFrame) in listOf("missing" to 2L * chunkFrames, "reordered" to 0L)) {
      val writer = VoiceoverSamples(rate, MemorySink(), ANCHOR)
      writer.append(chunk(0, chunkFrames), chunkFrames, ANCHOR)
      writer.append(chunk(secondFrame, chunkFrames), chunkFrames, ANCHOR + secondFrame / rate)
      same(s, "$name chunk fails the take (code 5)", errorCode { writer.finish() }, 5)
    }
    // The continuity tolerance: max(1 ms, 2 samples).
    for ((shiftMs, passes) in listOf(0.9 to true, 1.1 to false)) {
      val writer = VoiceoverSamples(rate, MemorySink(), ANCHOR)
      writer.append(chunk(0, chunkFrames), chunkFrames, ANCHOR)
      writer.append(chunk(chunkFrames.toLong(), chunkFrames), chunkFrames, ANCHOR + chunkFrames / rate + shiftMs / 1000)
      same(s, "a ${shiftMs} ms step ${if (passes) "passes" else "fails"}", errorCode { writer.finish() }, if (passes) null else 5)
    }
  }

  /**
   * Android's path: one continuous 5 ms-read stream into VoiceoverInput. Each take is armed at the
   * press (60 ms before its start), begun when its first moving frame is known (50 ms after its
   * start, so its opening comes from the kept chunks), stopped at release (3 ms after its stop),
   * and finished once the read covering the stop arrives (reads land 15 ms after their last sample).
   */
  private fun input(rate: Double) {
    val s = "input ${rate.toInt()} Hz"
    val chunkFrames = (rate * 0.005).roundToInt()
    // The Swift takes in sequence on one stream, after the minute (a take can't start while one stops).
    val takes = TAKES.mapIndexed { i, (offset, length) -> (if (i == 0) offset else offset + 61 + i * 0.2) to length }
    val input = VoiceoverInput(rate)
    val endFrame = ceil((takes.maxOf { it.first + it.second } + 1) * rate).toLong()
    var frame = 0L
    for ((index, take) in takes.withIndex()) {
      val (offset, length) = take
      val start = ANCHOR + offset
      val stop = start + length
      val sink = MemorySink()
      var armed = false
      var begun = false
      var stopped = false
      var result: Result<VoiceoverSamples.Finished>? = null
      while (result == null && frame < endFrame) {
        val host = ANCHOR + frame / rate
        val arrives = host + chunkFrames / rate + 0.015
        if (!armed && arrives >= start - 0.060) {
          input.arm(sink)
          armed = true
        }
        if (armed && !begun && arrives >= start + 0.050) {
          input.begin(start)
          begun = true
        }
        if (begun && !stopped && arrives >= stop + 0.003) {
          input.requestStop(stop)
          stopped = true
        }
        input.onChunk(chunk(frame, chunkFrames), chunkFrames, host)
        frame += chunkFrames
        if (stopped) result = input.finishIfDelivered(force = false)
      }
      val name = "take $index (${"%.3f".format(offset)}s + ${length}s)"
      val finished = result?.getOrNull()
      check(finished != null, s, "$name: finished") { "${result?.exceptionOrNull()}" }
      if (finished == null) continue
      val expectedFirst = ceil(offset * rate - 1e-6).toLong()
      val expectedLast = ceil((offset + length) * rate - 1e-6).toLong()
      same(s, "$name: sample count", sink.size.toLong(), expectedLast - expectedFirst)
      check(abs(finished.firstHostSeconds - (ANCHOR + expectedFirst / rate)) < 1e-8, s, "$name: first included sample's time")
      check(samplesIntact(sink, expectedFirst), s, "$name: every sample preserved in order (opening from kept chunks)")
      check(!input.busy, s, "$name: ready for the next take")
    }

    // An injected gap: a read lost in the middle of a take fails it.
    run {
      val gap = VoiceoverInput(rate)
      val sink = MemorySink()
      gap.arm(sink)
      gap.begin(ANCHOR + 0.0101)
      var f = 0L
      while (f < (rate * 2).toLong()) {
        if (f != chunkFrames * 100L) gap.onChunk(chunk(f, chunkFrames), chunkFrames, ANCHOR + f / rate)
        f += chunkFrames
        if (f == chunkFrames * 300L) gap.requestStop(ANCHOR + 1.2)
      }
      val r = gap.finishIfDelivered(force = false)
      same(s, "a lost read mid-take fails it (code 5)", (r?.exceptionOrNull() as? VoiceoverError)?.code, 5)
    }
    // A read lost before the press (outside the kept chunks) doesn't touch the take.
    run {
      val idle = VoiceoverInput(rate)
      var f = 0L
      while (f < (rate * 2).toLong()) {
        if (f != chunkFrames * 10L) idle.onChunk(chunk(f, chunkFrames), chunkFrames, ANCHOR + f / rate)
        f += chunkFrames
      }
      val sink = MemorySink()
      idle.arm(sink)
      idle.begin(ANCHOR + 1.9)
      idle.requestStop(ANCHOR + 1.95)
      same(s, "a read lost before the kept chunks doesn't fail a later take", idle.finishIfDelivered(force = false)?.isSuccess, true)
      check(samplesIntact(sink, ceil(1.9 * rate - 1e-6).toLong()), s, "  ... and its samples are intact")
    }
    // An anchor older than the kept chunks: the opening is gone, so the take fails.
    run {
      val late = VoiceoverInput(rate)
      var f = 0L
      while (f < (rate * 2).toLong()) {
        late.onChunk(chunk(f, chunkFrames), chunkFrames, ANCHOR + f / rate)
        f += chunkFrames
      }
      late.arm(MemorySink())
      late.begin(ANCHOR + 0.5)
      late.requestStop(ANCHOR + 1.9)
      same(s, "an anchor before the kept chunks fails (code 5)", (late.finishIfDelivered(false)?.exceptionOrNull() as? VoiceoverError)?.code, 5)
    }
    // The input stops before the release's samples arrive: at the deadline, no audio.
    run {
      val cut = VoiceoverInput(rate)
      cut.arm(MemorySink())
      cut.begin(ANCHOR)
      var f = 0L
      while (f < (rate * 0.5).toLong()) {
        cut.onChunk(chunk(f, chunkFrames), chunkFrames, ANCHOR + f / rate)
        f += chunkFrames
      }
      cut.requestStop(ANCHOR + 0.8)
      same(s, "waits for the read covering the stop", cut.finishIfDelivered(force = false), null)
      same(s, "at the deadline without it: no audio (code 3)", (cut.finishIfDelivered(force = true)?.exceptionOrNull() as? VoiceoverError)?.code, 3)
    }
    run {
      val twice = VoiceoverInput(rate)
      twice.arm(MemorySink())
      check(runCatching { twice.arm(MemorySink()) }.isFailure, s, "a second press while armed is refused")
      twice.onChunk(chunk(0, chunkFrames), chunkFrames, ANCHOR)
      val dropped = MemorySink()
      twice.abandon()
      check(!twice.busy && twice.hasInput, s, "an abandoned take frees the input and keeps it warm")
      twice.arm(dropped)
      twice.abandon()
      check(dropped.closed, s, "an abandoned take's file is closed")
      twice.reset()
      check(!twice.busy && !twice.hasInput, s, "cancel forgets the take and the input")
    }
  }

  /**
   * AudioRecord.getTimestamp through VoiceoverInputClock into one long take. The true capture time
   * of read frame n is T0 + n / (rate · (1 + ppm)), plus [lostMs] from frame [lostAt] on (frames
   * the app never read). Each 5 ms read polls a timestamp for a frame ~10 ms back, off by up to
   * [jitterMs]; every [lateEvery]th one is [lateMs] late instead (the Pixel 6a's single late points),
   * and from frame [burstAt] for [burstMs] of reads every point is [burstLateMs] late.
   */
  private class ClockRun(val result: Result<VoiceoverSamples.Finished>?, val worstMs: Double, val steps: Int, val largestStepMs: Double)

  private fun clock(
    rate: Double, ppm: Double, jitterMs: Double, seconds: Double, lostAt: Long = -1, lostMs: Double = 0.0,
    lateEvery: Int = 0, lateMs: Double = 0.0, burstAt: Long = -1, burstMs: Double = 0.0, burstLateMs: Double = 0.0,
  ): ClockRun {
    val t0Ns = 12_345_000_000_000L
    fun trueNs(n: Long): Double = t0Ns + n * 1e9 / (rate * (1 + ppm * 1e-6)) + (if (lostAt in 0..n) lostMs * 1e6 else 0.0)
    val random = Random(42)
    val clock = VoiceoverInputClock(rate)
    val input = VoiceoverInput(rate)
    val chunkFrames = (rate * 0.005).roundToInt()
    val sink = MemorySink()
    input.arm(sink)
    var begun = false
    var worstMs = 0.0
    var steps = 0
    var largestStepMs = 0.0
    var previousEnd = Double.NaN
    var n = 0L
    var reads = 0
    val end = (seconds * rate).toLong()
    while (n < end + chunkFrames * 4) {
      val f = max(0L, n + chunkFrames - (rate * 0.01).toLong())
      val late = lateEvery > 0 && ++reads % lateEvery == 0
      val burst = burstAt >= 0 && n >= burstAt && n < burstAt + (burstMs / 1000 * rate).toLong()
      val offMs = if (burst) burstLateMs else if (late) lateMs else random.nextDouble(-jitterMs, jitterMs)
      clock.update(f, (trueNs(f) + offMs * 1e6).roundToLong())
      val hostNs = clock.nsAt(n)
      val host = hostNs / 1e9
      worstMs = max(worstMs, abs(hostNs - trueNs(n)) / 1e6)
      if (!previousEnd.isNaN() && abs(host - previousEnd) > 1e-9) {
        steps++
        largestStepMs = max(largestStepMs, abs(host - previousEnd) * 1000)
      }
      previousEnd = host + chunkFrames / rate
      if (!begun) {
        input.begin(host + 0.0007)
        input.requestStop(host + seconds - 0.01)
        begun = true
      }
      input.onChunk(chunk(n, chunkFrames), chunkFrames, host)
      n += chunkFrames
    }
    return ClockRun(input.finishIfDelivered(force = true), worstMs, steps, largestStepMs)
  }

  private fun clocks() {
    val s = "clock"
    for (rate in RATES) {
      val r = rate.toInt()
      val steady = clock(rate, ppm = 0.0, jitterMs = 0.3, seconds = 60.0)
      check(steady.result?.isSuccess == true, s, "$r Hz, 0.3 ms timestamp jitter, 60 s: the take passes") { "${steady.result?.exceptionOrNull()}" }
      check(steady.largestStepMs < 0.05, s, "$r Hz, jitter moves the line in steps under 0.05 ms") { "${steady.largestStepMs} ms" }
      check(steady.worstMs <= 0.31, s, "$r Hz, jitter: every read within 0.3 ms of its true time") { "${steady.worstMs} ms" }
      for (ppm in listOf(50.0, -80.0)) {
        for (jitter in listOf(0.3, 0.7)) {
          val drift = clock(rate, ppm = ppm, jitterMs = jitter, seconds = 60.0)
          val name = "$r Hz, $ppm ppm drift + $jitter ms jitter, 60 s"
          check(drift.result?.isSuccess == true, s, "$name: the take passes") { "${drift.result?.exceptionOrNull()}" }
          check(drift.worstMs <= 0.5 + jitter + 0.05, s, "$name: every read within ${0.5 + jitter} ms of its true time") { "${drift.worstMs} ms" }
          check(drift.largestStepMs <= jitter, s, "$name: the line moves in steps under the jitter (${drift.steps} steps)") { "${drift.largestStepMs} ms" }
        }
      }
      val lost = clock(rate, ppm = 0.0, jitterMs = 0.3, seconds = 60.0, lostAt = (rate * 30).toLong(), lostMs = 10.0)
      same(s, "$r Hz, a lost 10 ms read at 30 s fails the take (code 5)", (lost.result?.exceptionOrNull() as? VoiceoverError)?.code, 5)
      // A run of late points shorter than the clock's confirmation (playback starting, a clip
      // changing) only slews the line: the take passes and its reads stay continuous.
      for ((burstMs, burstLateMs) in listOf(100.0 to 10.0, 100.0 to -10.0, 50.0 to 40.0)) {
        val burst = clock(rate, ppm = 0.0, jitterMs = 0.3, seconds = 60.0, burstAt = (rate * 30).toLong(), burstMs = burstMs, burstLateMs = burstLateMs)
        val name = "$r Hz, points $burstLateMs ms off for $burstMs ms at 30 s"
        check(burst.result?.isSuccess == true, s, "$name: the take passes") { "${burst.result?.exceptionOrNull()}" }
        check(burst.largestStepMs <= 0.201, s, "$name: steps of at most 0.2 ms") { "${burst.largestStepMs} ms" }
      }
      for (lateMs in listOf(1.5, 4.0, -3.0)) {
        val spiky = clock(rate, ppm = 0.0, jitterMs = 0.3, seconds = 60.0, lateEvery = 97, lateMs = lateMs)
        val name = "$r Hz, a single point $lateMs ms off every 97 reads, 60 s"
        check(spiky.result?.isSuccess == true, s, "$name: the take passes") { "${spiky.result?.exceptionOrNull()}" }
        check(spiky.largestStepMs <= 0.201, s, "$name: steps of at most 0.2 ms") { "${spiky.largestStepMs} ms" }
        check(spiky.worstMs <= 0.6, s, "$name: every read within 0.6 ms of its true time") { "${spiky.worstMs} ms" }
      }
      // A gap the line slews under 2 ms before 25 points in a row agree is followed (the reads move
      // back to the line); from about 7 ms on, the 25 points are off and the take fails.
      for (gapMs in listOf(2.5, 5.0)) {
        val small = clock(rate, ppm = 0.0, jitterMs = 0.3, seconds = 60.0, lostAt = (rate * 30).toLong(), lostMs = gapMs)
        check(small.result?.isSuccess == true, s, "$r Hz, a $gapMs ms gap is absorbed (the documented limit)") { "${small.result?.exceptionOrNull()}" }
      }
      val eight = clock(rate, ppm = 0.0, jitterMs = 0.3, seconds = 60.0, lostAt = (rate * 30).toLong(), lostMs = 8.0)
      same(s, "$r Hz, an 8 ms gap fails the take (code 5)", (eight.result?.exceptionOrNull() as? VoiceoverError)?.code, 5)
      val lostRead = clock(rate, ppm = 0.0, jitterMs = 0.3, seconds = 60.0, lostAt = (rate * 30).toLong(), lostMs = 20.0, lateEvery = 97, lateMs = 4.0)
      same(s, "$r Hz, a lost 20 ms read among late points fails the take (code 5)", (lostRead.result?.exceptionOrNull() as? VoiceoverError)?.code, 5)
    }
    val c = VoiceoverInputClock(48_000.0)
    check(!c.valid, s, "no line before the first timestamp")
    c.update(480, 1_000_000_000)
    same(s, "frame 0 is 10 ms before a timestamp at frame 480", c.nsAt(0), 990_000_000L)
    c.update(1440, 1_024_000_000)
    val once = c.nsAt(0)
    repeat(3) { c.update(1440, 1_024_000_000) }
    same(s, "the same point polled again leaves the line where it was", c.nsAt(0), once)
    check(once - 990_000_000L in 1..200_000, s, "one point 4 ms late moves the line by at most 0.2 ms") { "${(once - 990_000_000L) / 1e6} ms" }
    // update() reports a step (VoiceoverCapture logs it) and nothing for a slew.
    val d = VoiceoverInputClock(48_000.0)
    d.update(0, 1_000_000_000)
    val steps = (1..25).map { d.update(it * 960L, 1_000_000_000L + it * 20_000_000L + 10_000_000L) }
    check(steps.dropLast(1).all { it == 0L } && steps.last() > 2_000_000L, s, "25 points 10 ms off step the line once and report it") { "$steps" }
  }

  /**
   * The Pixel 6a's own AudioRecord.getTimestamp points (resources/pixel6a-audiorecord-timestamps.txt,
   * 66 s, a point every 20 ms, mostly within 0.5 ms of the sample line, single points up to 4 ms
   * late) replayed through 5 ms reads as VoiceoverCapture polls them: each read sees the newest
   * point the device had published by then (it runs ~15 ms ahead of the frames read). Every
   * 60 s take started along it must pass, and each read's time must stay on the points' own line.
   */
  private fun pixelReplay() {
    val s = "pixel 6a timestamps"
    val text = checkNotNull(javaClass.getResource("/pixel6a-audiorecord-timestamps.txt")) { "vector missing" }.readText()
    val points = ArrayList<Pair<Long, Long>>()
    var position = 0L
    var nanoTime = 0L
    for (line in text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }) {
      val (dp, dn) = line.trim().split(" ").map { it.toLong() }
      position += dp
      nanoTime = if (points.isEmpty()) 30_000_000_000L else nanoTime + dn
      points += position to nanoTime
    }
    // The points' least-squares line: where each frame truly was, as well as the device tells.
    val n = points.size
    val mx = points.sumOf { it.first.toDouble() } / n
    val my = points.sumOf { it.second.toDouble() } / n
    val slope = points.sumOf { (it.first - mx) * (it.second - my) } / points.sumOf { (it.first - mx) * (it.first - mx) }
    fun lineNs(frame: Long) = my + (frame - mx) * slope
    val rate = 48_000.0
    val chunkFrames = 240
    val lead = 720L // frames the device's newest point runs ahead of the frames read (as captured)
    val lastFrame = points.last().first - lead - chunkFrames
    var passes = 0
    var worstMs = 0.0
    var largestStepMs = 0.0
    // A 60 s take started every 0.5 s of the first 5 s, after 1 s of warm input.
    for (startAt in 0 until 10) {
      val clock = VoiceoverInputClock(rate)
      val input = VoiceoverInput(rate)
      val sink = MemorySink()
      var next = 0
      var frame = 0L
      var previousEnd = Double.NaN
      val takeFrom = (rate * (1.0 + startAt * 0.5)).toLong()
      var armed = false
      while (frame < lastFrame) {
        while (next < n && points[next].first <= frame + chunkFrames + lead) {
          clock.update(points[next].first, points[next].second)
          next++
        }
        // Polled once per read: the same point again leaves the line where it was.
        if (next > 0) clock.update(points[next - 1].first, points[next - 1].second)
        if (clock.valid) {
          val hostNs = clock.nsAt(frame)
          val host = hostNs / 1e9
          if (frame >= rate) worstMs = max(worstMs, abs(hostNs - lineNs(frame)) / 1e6)
          if (!previousEnd.isNaN()) largestStepMs = max(largestStepMs, abs(host - previousEnd) * 1000)
          previousEnd = host + chunkFrames / rate
          if (!armed && frame >= takeFrom) {
            input.arm(sink)
            input.begin(host)
            input.requestStop(host + 60.0)
            armed = true
          }
          input.onChunk(chunk(frame, chunkFrames), chunkFrames, host)
        }
        frame += chunkFrames
      }
      val result = input.finishIfDelivered(force = false)
      if (result?.isSuccess == true) passes++ else println("        take from ${1.0 + startAt * 0.5} s: ${result?.exceptionOrNull()}")
    }
    println("        device replay: largest step ${"%.3f".format(largestStepMs)} ms, worst ${"%.3f".format(worstMs)} ms off the line")
    same(s, "ten 60 s takes along 66 s of device timestamps all pass", passes, 10)
    check(largestStepMs < 0.25, s, "reads stay continuous (steps under 0.25 ms)") { "$largestStepMs ms" }
    check(worstMs < 1.0, s, "every read within 1 ms of the device's sample line") { "$worstMs ms" }
  }

  private fun timing() {
    val s = "timing"
    // press == anchor reproduces HybridPulsePreview.swift:410-418 literally.
    run {
      val start = 2000.0
      val end = 8500.0
      val host = 100.0
      val first = host + 0.000007
      val duration = 6500.2
      val t = VoiceoverTiming.take(start, end, host, host, first, duration, 51.4)
      val offset = max(0.0, (first - host) * 1000)
      same(s, "iOS: startMs", t.startMs, start + offset)
      same(s, "iOS: endMs", t.endMs, minOf(end, start + offset + duration))
      same(s, "iOS: durationMs / sourceStartMs", t.durationMs to t.sourceStartMs, duration to 0.0)
      same(s, "iOS: pressToCaptureMs == audioVideoOffsetMs", t.pressToCaptureMs to t.audioVideoOffsetMs, offset to offset)
      same(s, "iOS: stopAlignmentMs", t.stopAlignmentMs, duration - max(0.0, end - start - offset))
      same(s, "iOS: pressToPlaybackMs passed through", t.pressToPlaybackMs, 51.4)
      val short = VoiceoverTiming.take(start, 2010.0, host, host, host + 0.001, 30.0, -1.0)
      same(s, "the end never passes the last captured sample... (capped at the picture end)", short.endMs, 2010.0)
      val long = VoiceoverTiming.take(start, 9000.0, host, host, host, 4000.0, -1.0)
      same(s, "...and never passes the last sample when the input ran short", long.endMs, 6000.0)
    }
    // Android: the anchor is from the first moving frame, the press is earlier.
    run {
      val pressNs = 5_000_000_000L
      val startMs = 23_853.0 // a retake at 23.853 s after a seek
      val frameUs = 23_886_333L
      val releaseNs = pressNs + 70_000_000
      val latencyNs = 17_000_000L
      check(!VoiceoverTiming.isMovingFrame(23_853_000L, releaseNs, startMs, pressNs), s, "the paused frame is not a moving frame")
      check(!VoiceoverTiming.isMovingFrame(frameUs, pressNs - 1, startMs, pressNs), s, "a frame released before the press is not")
      check(VoiceoverTiming.isMovingFrame(frameUs, releaseNs, startMs, pressNs), s, "the next frame after the press is")
      val anchorNs = VoiceoverTiming.anchorNs(releaseNs, frameUs, startMs, latencyNs)
      same(s, "anchor = release + display latency - (frame - start)", anchorNs, pressNs + 70_000_000 + 17_000_000 - 33_333_000)
      // A take on that anchor, on a 48 kHz grid that doesn't line up with it.
      val rate = 48_000.0
      val anchor = anchorNs / 1e9
      val input = VoiceoverInput(rate)
      val sink = MemorySink()
      var f = 0L
      val gridStart = anchor - 0.3 + 0.0000123
      input.arm(sink)
      while (gridStart + f / rate < anchor + 0.1) {
        input.onChunk(chunk(f, 240), 240, gridStart + f / rate)
        f += 240
      }
      input.begin(anchor)
      input.requestStop(anchor + 2.0)
      while (gridStart + f / rate < anchor + 2.1) {
        input.onChunk(chunk(f, 240), 240, gridStart + f / rate)
        f += 240
      }
      val finished = input.finishIfDelivered(false)?.getOrNull()
      check(finished != null, s, "retake at 23.853 s records")
      if (finished != null) {
        val t = VoiceoverTiming.take(startMs, startMs + 2000, anchor, pressNs / 1e9, finished.firstHostSeconds, finished.durationMs, 87.0)
        check(t.startMs >= startMs && t.startMs - startMs < 1000 / rate, s, "retake placed within one sample after 23.853 s") { "${t.startMs}" }
        check(abs(t.endMs - (startMs + 2000)) < 1000 / rate, s, "retake ends within one sample of the release") { "${t.endMs}" }
        check(abs(t.pressToCaptureMs - (anchor - pressNs / 1e9) * 1000) < 1000 / rate, s, "pressToCaptureMs counts from the press") { "${t.pressToCaptureMs}" }
        check(abs(t.stopAlignmentMs) < 1000 / rate, s, "stopAlignmentMs under a sample") { "${t.stopAlignmentMs}" }
      }
    }
    same(s, "stopHost: the release", VoiceoverTiming.stopHost(10.5, 10.0, 0.0, 600.0), 10.5)
    same(s, "stopHost: the picture's end of the take", VoiceoverTiming.stopHost(10.7, 10.0, 0.0, 600.0), 10.6)
    // Stall at release: max(20 ms, a frame).
    // The settled anchor, from two Pixel 6a takes' frame estimates (ms after the press, a frame
    // every 33.3 ms): 129.3 for the first nine frames, then a skipped frame and 95.9; 71.6 for ten
    // frames, then a frame held a refresh and 87.8.
    fun estimates(firstShownMs: Double, early: Double, earlyFrames: Int, late: Double, frames: Int) =
      (0 until frames).map { i -> ((firstShownMs + i * 33.333) * 1e6).roundToLong() to ((if (i < earlyFrames) early else late) * 1e6).roundToLong() }
    val skipped = estimates(163.0, 129.3, 9, 95.9, 31)
    same(s, "a frame skipped as playback starts: the anchor is the picture's after it", VoiceoverTiming.settledAnchorNs(skipped, skipped[0].first, 1_000_000_000), 95_900_000L)
    val held = estimates(138.3, 71.6, 10, 87.8, 31)
    same(s, "a frame held a refresh as playback starts: the anchor is the picture's after it", VoiceoverTiming.settledAnchorNs(held, held[0].first, 1_000_000_000), 87_800_000L)
    same(s, "a take released within half a second: the median of its frames", VoiceoverTiming.settledAnchorNs(skipped.take(5), skipped[0].first, 1_000_000_000), 129_300_000L)
    // A shift while settling: sustained drift of 60 ms in the second half cancels; the device
    // patterns (a frame skipped or held in the first half, 12 ms spread later) don't.
    val w = VoiceoverStallWatch(30.0)
    check(!w.shiftedWhileSettling(skipped, skipped[0].first, 95_900_000L), s, "settle: a frame skipped as playback starts is no shift")
    val spread = estimates(163.0, 88.0, 20, 100.0, 31)
    check(!w.shiftedWhileSettling(spread, spread[0].first, VoiceoverTiming.settledAnchorNs(spread, spread[0].first, 1_000_000_000)), s, "settle: 12 ms of refresh spread is no shift")
    val shifted = estimates(163.0, 95.9, 25, 155.9, 31)
    check(w.shiftedWhileSettling(shifted, shifted[0].first, VoiceoverTiming.settledAnchorNs(shifted, shifted[0].first, 1_000_000_000)), s, "settle: the picture 60 ms later in the second half cancels")
    // Timed image -> H.264: the first decoded frame arrived 81 ms late, then the output caught up.
    val cut = estimates(35.0, 18.0, 31, 18.0, 31).toMutableList()
    cut[17] = cut[17].first to 99_000_000L
    check(!w.shiftedWhileSettling(cut, cut[0].first, 18_000_000L), s, "settle: one late frame at a cut leaves the take aligned")
    cut[20] = cut[20].first to 99_000_000L
    val decoderBurst = cut.filterIndexed { i, _ -> i !in 18..19 }
    check(!w.shiftedWhileSettling(decoderBurst, cut[0].first, 18_000_000L), s, "settle: two late decoder frames 100 ms apart recover on time")
    for (i in 18..23) cut[i] = cut[i].first to 99_000_000L
    check(w.shiftedWhileSettling(cut, cut[0].first, 18_000_000L), s, "settle: a persistent 81 ms shift at the cut cancels the take")
    // (1) A fit take started in the final beat: the picture ends 0.3 s after its first moving frame.
    same(s, "settle: not due 0.3 s into the picture", w.settleDue(1_300_000_000, 1_000_000_000, ended = false), false)
    same(s, "settle: due when the picture ended first (fit take in the final beat)", w.settleDue(1_300_000_000, 1_000_000_000, ended = true), true)
    same(s, "settle: due after a second of picture", w.settleDue(2_000_000_000, 1_000_000_000, ended = false), true)
    same(s, "settle: never before a moving frame", w.settleDue(2_000_000_000, VoiceoverStallWatch.UNSET, ended = true), false)
    // (5) Deadlines before the anchor: no moving frame a second after the press; frames that
    // stop, 1.25 s after the first. A first frame 0.95 s after the press isn't raced at 2 s.
    same(s, "deadline: no moving frame 1.1 s after the press", w.anchorLate(1_100_000_000, 0, VoiceoverStallWatch.UNSET), true)
    same(s, "deadline: a first frame at 0.95 s is not late at 2.0 s", w.anchorLate(2_000_000_000, 0, 950_000_000), false)
    same(s, "deadline: frames stopped before settling, 2.3 s", w.anchorLate(2_300_000_000, 0, 950_000_000), true)
    // (2) Two ticks in a row. Frame k (timeline 2000 ms + k frames) is due on screen at
    // k * 33.3 ms + [phaseMs]; ticks every 83 ms. [shownAt] gives when frame k reaches the main
    // thread's view of the picture (null: dropped), [last] the last frame released.
    fun watchRun(phaseMs: Double, last: Int, ticks: Int, shownAt: (Int) -> Double?, single: Boolean = false): Int? {
      val watch = VoiceoverStallWatch(30.0)
      for (t in 1..ticks) {
        val nowMs = t * 83.0
        val newest = (0..last).lastOrNull { k -> shownAt(k)?.let { it <= nowMs } == true } ?: continue
        val picture = VoiceoverTiming.pictureMs(2_000_000L + newest * 33_333L, (shownAt(newest)!! * 1e6).roundToLong(), (nowMs * 1e6).roundToLong(), 33.3)
        val elapsed = nowMs - phaseMs
        if (if (single) VoiceoverTiming.drifted(picture, 2000.0, elapsed, 30.0) else watch.tick(picture, 2000.0, elapsed)) return t
      }
      return null
    }
    val phase = -10.0
    fun due(k: Int) = k * 33.333 + phase
    same(s, "watch: a picture on time never stalls", watchRun(phase, 200, 60, { due(it) }), null)
    // Frames 16 and 17 dropped: the picture holds 100 ms, 67 ms behind just before frame 18; the
    // tick at 581 ms sees 57 ms. One tick alone would cancel; two in a row don't.
    val dropped: (Int) -> Double? = { k -> if (k in 16..17) null else due(k) }
    check(watchRun(phase, 200, 60, dropped, single = true) != null, s, "watch: two dropped frames drift on one tick") { "never" }
    same(s, "watch: two dropped frames at 30 fps don't stall", watchRun(phase, 200, 60, dropped), null)
    // A UI-thread hitch: frames 15-18 reach main 90 ms late, so one tick judges a stale frame.
    val hitch: (Int) -> Double? = { k -> if (k in 15..18) due(k) + 90 else due(k) }
    check(watchRun(phase, 200, 60, hitch, single = true) != null, s, "watch: a 90 ms hitch drifts on one tick") { "never" }
    same(s, "watch: one tick judging stale frames (a 90 ms hitch) doesn't stall", watchRun(phase, 200, 60, hitch), null)
    // A real stall: no frame after 1.0 s.
    val at = watchRun(phase, 30, 60, { due(it) })
    check(at != null && at * 83 in 1083..1300, s, "watch: a picture stopped at 1.0 s stalls on the second drifted tick") { "tick $at" }
    val release = VoiceoverStallWatch(30.0)
    check(!release.atRelease(2000.0, 2000.0, 100.0), s, "release: one drifted look (no drifted tick before) doesn't stall")
    release.tick(2000.0, 2000.0, 100.0)
    check(release.atRelease(2000.0, 2000.0, 180.0), s, "release: drifted on the last tick and now stalls")
    // The picture from the newest released frame (shown at 1 s, timeline 2000 ms, 30 fps).
    same(s, "a frame on screen moves on at the clock's rate", VoiceoverTiming.pictureMs(2_000_000, 1_000_000_000, 1_020_000_000, 33.3), 2020.0)
    same(s, "a frame not shown yet gives the time before it", VoiceoverTiming.pictureMs(2_000_000, 1_000_000_000, 960_000_000, 33.3), 1960.0)
    same(s, "past its successor's time the picture holds", VoiceoverTiming.pictureMs(2_000_000, 1_000_000_000, 1_500_000_000, 33.3), 2033.3)
    // Pixel 6a, a 20 s take: frame-based anchors moved 71.6 → 87.8 ms (one vsync) and the
    // player's position ran 37–47 ms behind them; the picture model sees only the vsync.
    check(!VoiceoverTiming.drifted(VoiceoverTiming.pictureMs(500_000, 87_800_000 + 500_000_000, 600_000_000, 33.3), 0.0, (600_000_000 - 71_600_000) / 1e6, 30.0),
      s, "a frame one vsync late (16 ms) is tolerated")
    check(VoiceoverTiming.drifted(VoiceoverTiming.pictureMs(500_000, 571_600_000, 700_000_000, 33.3), 0.0, (700_000_000 - 71_600_000) / 1e6, 30.0),
      s, "a picture held 95 ms (no new frame) interrupts")
    // While playing and at release: max(50 ms, 1.5 frames).
    check(!VoiceoverTiming.drifted(2950.0, 2000.0, 1000.0, 30.0), s, "a 50 ms drift at 30 fps is tolerated")
    check(VoiceoverTiming.drifted(2949.0, 2000.0, 1000.0, 30.0), s, "a 51 ms drift at 30 fps interrupts")
    check(!VoiceoverTiming.drifted(3060.0, 2000.0, 1000.0, 24.0), s, "1.5 frames (62.5 ms) at 24 fps is tolerated")
  }

  private fun wav(directory: File) {
    val s = "wav"
    same(s, "header is 44 bytes", WavWriter.header(48_000, 1, 0).size, WavWriter.HEADER_BYTES)
    val file = File(directory, "voiceover-test.wav")
    val writer = WavWriter(file)
    val a = shortArrayOf(0, 1, -1, Short.MAX_VALUE, Short.MIN_VALUE, 0x1234)
    val b = ShortArray(240) { (it * 97 - 12_000).toShort() }
    writer.write(a, 0, a.size)
    writer.write(b, 10, 200)
    writer.close()
    writer.close()
    val bytes = file.readBytes()
    val dataBytes = (a.size + 200) * 2
    same(s, "file size", bytes.size, 44 + dataBytes)
    val h = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun tag(at: Int) = String(bytes, at, 4, Charsets.US_ASCII)
    same(s, "RIFF", tag(0), "RIFF")
    same(s, "RIFF size patched on finish", h.getInt(4), 36 + dataBytes)
    same(s, "WAVE / fmt", tag(8) + tag(12), "WAVEfmt ")
    same(s, "fmt chunk size", h.getInt(16), 16)
    same(s, "PCM", h.getShort(20).toInt(), 1)
    same(s, "mono", h.getShort(22).toInt(), 1)
    same(s, "48 kHz", h.getInt(24), 48_000)
    same(s, "byte rate", h.getInt(28), 96_000)
    same(s, "block align", h.getShort(32).toInt(), 2)
    same(s, "16-bit", h.getShort(34).toInt(), 16)
    same(s, "data", tag(36), "data")
    same(s, "data size patched on finish", h.getInt(40), dataBytes)
    val read = ShortArray(a.size + 200) { h.getShort(44 + it * 2) }
    same(s, "samples little-endian, in order", read.toList(), a.toList() + b.copyOfRange(10, 210).toList())
    // A minute at 48 kHz.
    val minute = File(directory, "voiceover-minute.wav")
    val m = WavWriter(minute)
    val chunk = ShortArray(240)
    repeat(60 * 200) { m.write(chunk, 0, 240) }
    m.close()
    val mh = ByteBuffer.wrap(minute.readBytes(), 0, 44).order(ByteOrder.LITTLE_ENDIAN)
    same(s, "60 s: data size", mh.getInt(40), 5_760_000)
    same(s, "60 s: RIFF size", mh.getInt(4), 5_760_036)
    check(runCatching { writer.write(a, 0, 1) }.isFailure, s, "no writes after finish")
  }

  /** tests/voiceover-file-ownership.swift. */
  private fun ownership(directory: File) {
    val s = "ownership"
    val bytes = "completed narration awaiting a durable copy".toByteArray()
    fun capture(name: String): Pair<File, VoiceoverFileOwnership> {
      val file = File(directory, "$name.wav")
      file.writeBytes(bytes)
      return file to VoiceoverFileOwnership(file)
    }
    // A is delivered, then interrupted/disposed while its host save has not opened the file. A new
    // workflow starts B on the same preview and clears A's cached result. That native cleanup must
    // leave A available for the original host's delayed copy.
    val (aFile, a) = capture("delivered-A")
    a.transferToHost()
    a.discardIfUnclaimed() // cancellation/view destruction
    val (bFile, b) = capture("new-B")
    a.discardIfUnclaimed() // clearing the preceding result on the next start
    a.transferToHost() // a repeated stop result does not reclaim host ownership
    val saved = File(directory, "durable-A.wav")
    aFile.copyTo(saved)
    check(saved.readBytes().contentEquals(bytes), s, "delivered capture copies intact after cancel and replacement")
    b.discardIfUnclaimed()
    check(!bFile.exists(), s, "an unclaimed replacement is reclaimed")
    check(aFile.exists(), s, "the delivered capture survives")
    // Results never delivered to a stop promise remain native-owned.
    for (name in listOf("unclaimed-replacement", "unclaimed-drop", "canceled-completion")) {
      val (file, o) = capture(name)
      o.discardIfUnclaimed()
      o.discardIfUnclaimed() // cleanup is idempotent
      check(!file.exists(), s, "$name is reclaimed (idempotent)")
    }
  }

  @JvmStatic
  fun main(args: Array<String>) {
    val directory = Files.createTempDirectory("pulse-voiceover-recording").toFile()
    try {
      window()
      for (rate in RATES) {
        samples(rate, 256)
        samples(rate, (rate * 0.005).roundToInt())
        input(rate)
      }
      clocks()
      pixelReplay()
      timing()
      wav(directory)
      ownership(directory)
    } finally {
      directory.deleteRecursively()
    }
    println("${passed + failed} checks, $failed failed")
    if (failed > 0) exitProcess(1)
  }
}
