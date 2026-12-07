// Checks the plain-Kotlin voiceover code (NarrationLanes, CafHeader) on a JVM, no device:
//
//   gradle --offline -q -p android/jvm-tests run
//
// Prints one line per check (`ok` or `FAIL <section>: <name>: <detail>`), the count, and exits 1
// when any check fails.

package com.margelo.nitro.pulseeditor.checks

import com.margelo.nitro.pulseeditor.voiceover.CafHeader
import com.margelo.nitro.pulseeditor.voiceover.NarrationLanes
import com.margelo.nitro.pulseeditor.voiceover.NarrationPart
import com.margelo.nitro.pulseeditor.voiceover.NarrationStep
import com.margelo.nitro.pulseeditor.voiceover.NarrationTake
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.system.exitProcess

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

private fun throws(block: () -> Unit): String? = try {
  block()
  null
} catch (e: IllegalArgumentException) {
  e.message ?: "IllegalArgumentException"
}

fun main() {
  narrationLanes()
  cafHeader()
  println("$passed passed, $failed failed")
  if (failed > 0) exitProcess(1)
}

// --- NarrationLanes -------------------------------------------------------------------------

private fun take(at: Double, from: Double, to: Double, rate: Double? = null, file: Double? = null, uri: String = "t") =
  NarrationTake(uri, at, from, to, rate, file, sourceIsPcm = true)

/** Each step's [start, end) on the timeline, and whether the steps tile 0..picture exactly. */
private fun tiles(steps: List<NarrationStep>, pictureUs: Long): Boolean {
  var cursor = 0L
  for (s in steps) {
    when (s) {
      is NarrationStep.Gap -> { if (s.durationUs <= 0) return false; cursor += s.durationUs }
      is NarrationStep.Play -> { if (s.part.timelineStartUs != cursor) return false; cursor = s.part.timelineEndUs }
    }
  }
  return cursor == pictureUs
}

private fun narrationLanes() {
  val s = "NarrationLanes"
  val picture = 18_000_000L

  // The iOS-made draft (ios-voiceover.pulse): three takes, the second trimmed, the third right after it.
  val ios = listOf(
    take(0.0027083333407063037, 0.0, 5461.416666666667, 1.0, 5461.416666666667),
    take(7951.396125666343, 0.0, 2208.3260965558793, 1.0, 4086.5625000000005),
    take(10159.727666666766, 0.0, 2524.75, 1.0, 2524.75),
  )
  val iosParts = NarrationLanes.parts(ios, picture)
  check(iosParts.size == 3, s, "iOS draft: three parts") { "${iosParts.size}" }
  check(iosParts[0].timelineStartUs == 3L && iosParts[0].sourceEndUs == 5_461_417L, s, "iOS draft: first take as placed") {
    "${iosParts[0].timelineStartUs} ${iosParts[0].sourceEndUs}"
  }
  check(iosParts[1].sourceEndUs == 2_208_326L, s, "iOS draft: trimmed take keeps its trim")
  val iosLanes = NarrationLanes.lanes(iosParts)
  check(iosLanes.size == 1, s, "iOS draft: back-to-back takes share one lane") { "${iosLanes.size} lanes" }
  val iosSteps = NarrationLanes.steps(iosLanes[0], picture)
  check(tiles(iosSteps, picture), s, "iOS draft: the lane tiles the picture")

  // Clamping at the picture's end, in source time.
  val end = NarrationLanes.parts(listOf(take(16_000.0, 0.0, 5000.0)), picture).single()
  check(end.sourceEndUs == 2_000_000L && end.timelineEndUs == picture, s, "clamped at the picture's end") {
    "${end.sourceEndUs} ${end.timelineEndUs}"
  }
  val fitted = NarrationLanes.parts(listOf(take(16_000.0, 0.0, 5000.0, rate = 1.25)), picture).single()
  check(fitted.sourceEndUs == 2_500_000L && fitted.timelineEndUs == picture, s, "fitted take keeps the source past the last frame") {
    "${fitted.sourceEndUs} ${fitted.timelineEndUs}"
  }
  // The muted iOS draft's fitted final take: 1524.763 ms at 1.0026 from 16479.19 ms.
  val last = NarrationLanes.parts(listOf(take(16479.191709000675, 0.0, 1524.7629999994388, 1.0026003994214916, 1524.7708333333335)), picture).single()
  check(last.timelineEndUs <= picture && last.timelineEndUs >= picture - 1, s, "iOS fitted final take ends on the picture's end") {
    "${last.timelineEndUs}"
  }
  check(last.sourceEndUs in 1_524_762L..1_524_763L, s, "iOS fitted final take plays its whole trim (±1 µs)") { "${last.sourceEndUs}" }

  // Clamped to the file's length.
  val short = NarrationLanes.parts(listOf(take(1000.0, 500.0, 4000.0, file = 3000.0)), picture).single()
  check(short.sourceEndUs == 3_000_000L && short.timelineUs == 2_500_000L, s, "clamped to the file's length")

  // Skipping.
  check(NarrationLanes.parts(listOf(take(18_000.0, 0.0, 1000.0)), picture).isEmpty(), s, "a take at the picture's end is skipped")
  check(NarrationLanes.parts(listOf(take(20_000.0, 0.0, 1000.0)), picture).isEmpty(), s, "a take past the picture's end is skipped")
  check(NarrationLanes.parts(listOf(take(1000.0, 4000.0, 5000.0, file = 3000.0)), picture).isEmpty(), s, "a window past the file's end is skipped")
  check(NarrationLanes.plan(emptyList(), picture).isEmpty(), s, "no takes, no lanes")

  // Overlap → two lanes, both tiling the picture.
  val overlap = NarrationLanes.plan(listOf(take(1000.0, 0.0, 3000.0, uri = "a"), take(2000.0, 0.0, 3000.0, uri = "b"), take(5000.0, 0.0, 1000.0, uri = "c")), picture)
  check(overlap.size == 2, s, "overlap → 2 lanes") { "${overlap.size}" }
  check(overlap.all { tiles(it, picture) }, s, "overlap: every lane tiles the picture")
  val firstLaneUris = overlap[0].filterIsInstance<NarrationStep.Play>().map { it.part.uri }
  check(firstLaneUris == listOf("a", "c"), s, "overlap: a later take reuses the first free lane") { "$firstLaneUris" }
  val touching = NarrationLanes.plan(listOf(take(1000.0, 0.0, 1000.0), take(2000.0, 0.0, 1000.0)), picture)
  check(touching.size == 1, s, "takes that only touch share a lane")
  val order = NarrationLanes.plan(listOf(take(5000.0, 0.0, 1000.0, uri = "late"), take(1000.0, 0.0, 1000.0, uri = "early")), picture)
  check(order.size == 1 && (order[0].first { it is NarrationStep.Play } as NarrationStep.Play).part.uri == "early", s, "parts are placed in timeline order")

  // No µs drift over 50 parts at fractional ms and a fitted rate.
  val many = (0 until 50).map { i -> take(i * 333.3337 + 0.1234, 12.5, 12.5 + 300.123, rate = if (i % 2 == 0) 1.0 else 1.1) }
  val long = 60_000_000L
  val manyParts = NarrationLanes.parts(many, long)
  val manyLanes = NarrationLanes.plan(many, long)
  check(manyLanes.size == 1, s, "50 parts: one lane") { "${manyLanes.size}" }
  check(tiles(manyLanes[0], long), s, "50 parts: each part starts exactly at its µs")
  val drift = manyParts.withIndex().maxOf { (i, p) -> kotlin.math.abs(p.timelineStartUs - Math.round((i * 333.3337 + 0.1234) * 1000)) }
  check(drift == 0L, s, "50 parts: no drift from the requested starts") { "max $drift µs" }
  val rated = manyParts[1]
  check(rated.timelineUs == Math.round(300_123 / 1.1), s, "a 1.1× part lasts its source / rate") { "${rated.timelineUs}" }

  // Each window of one recording has the rate of its underlying footage. Extreme speed
  // edits on a previously retimed clip remain valid with a fitted take.
  val across = listOf(
    take(0.0, 0.0, 2000.0), take(2000.0, 2000.0, 6000.0, rate = 2.0),
    take(4000.0, 6000.0, 8000.0, rate = 0.5), take(8000.0, 8000.0, 24000.0, rate = 32.0),
    take(8500.0, 24000.0, 24250.0, rate = 0.03125),
  )
  val acrossLane = NarrationLanes.plan(across, 16_500_000L).single()
  val windows = acrossLane.filterIsInstance<NarrationStep.Play>().map { it.part }
  check(windows.size == across.size && tiles(acrossLane, 16_500_000L), s, "five adjacent rates fill the edited picture")
  check(windows.map { it.sourceEndUs } == listOf(2_000_000L, 6_000_000L, 8_000_000L, 24_000_000L, 24_250_000L), s,
    "the end of every recorded window survives both slowing and speeding")
  check(windows.zipWithNext().all { (left, right) -> left.timelineEndUs == right.timelineStartUs }, s, "no silence at a rate change")

  // Rates within 0.0001 of 1 play unchanged.
  check(NarrationLanes.parts(listOf(take(0.0, 0.0, 1000.0, rate = 1.00005)), picture).single().rate == 1.0, s, "a rate within 0.0001 of 1 is 1")

  // Invalid takes throw.
  for ((name, t) in listOf(
    "rate below 1/32" to take(0.0, 0.0, 1000.0, rate = 0.0312),
    "rate above 32" to take(0.0, 0.0, 1000.0, rate = 32.001),
    "NaN rate" to take(0.0, 0.0, 1000.0, rate = Double.NaN),
    "negative start" to take(-1.0, 0.0, 1000.0),
    "negative trim" to take(0.0, -1.0, 1000.0),
    "empty trim" to take(0.0, 1000.0, 1000.0),
    "infinite end" to take(0.0, 0.0, Double.POSITIVE_INFINITY),
  )) {
    check(throws { NarrationLanes.parts(listOf(t), picture) } == NarrationLanes.INVALID, s, "invalid: $name")
  }
  check(throws { NarrationLanes.steps(listOf(part(0, 1000), part(500, 1500)), picture) } != null, s, "steps refuse overlapping parts")
}

private fun part(startUs: Long, endUs: Long) = NarrationPart("p", 0, endUs - startUs, 1.0, startUs, endUs, sourceIsPcm = true)

// --- CafHeader ------------------------------------------------------------------------------

private class Bytes(private val b: ByteArray) : CafHeader.Source {
  var position = 0
  override fun read(count: Int): ByteArray {
    require(position + count <= b.size) { "End of file." }
    return b.copyOfRange(position, position + count).also { position += count }
  }

  override fun skip(count: Long) {
    require(position + count <= b.size) { "End of file." }
    position += count.toInt()
  }
}

private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun chunk(type: String, size: Long, body: ByteArray): ByteArray {
  val out = ByteArrayOutputStream()
  out.write(type.toByteArray(Charsets.US_ASCII))
  out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(size).array())
  out.write(body)
  return out.toByteArray()
}

private fun desc(rate: Double, format: String, flags: Int, bytesPerPacket: Int, framesPerPacket: Int, channels: Int, bits: Int): ByteArray =
  ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).putDouble(rate).put(format.toByteArray(Charsets.US_ASCII))
    .putInt(flags).putInt(bytesPerPacket).putInt(framesPerPacket).putInt(channels).putInt(bits).array()

private fun caf(vararg chunks: ByteArray): ByteArray {
  val out = ByteArrayOutputStream()
  out.write(hex("63616666 0001 0000"))
  chunks.forEach { out.write(it) }
  return out.toByteArray()
}

private fun cafHeader() {
  val s = "CafHeader"

  // The first 80 bytes of a real iOS take (ios-voiceover.pulse, c880f636...caf), then its free
  // chunk's size and its data chunk at 4084: 48 kHz mono Float32 LE, samples from byte 4096.
  val iosHead = hex(
    "6361666600010000 64657363 0000000000000020 40e7700000000000 6c70636d 00000003 00000004 00000001 00000001 00000020" +
      "6368616e 000000000000000c 006400010000000000000000",
  )
  val ios = caf(
    *arrayOf(iosHead.copyOfRange(8, iosHead.size)),
    chunk("free", 3992, ByteArray(3992)),
    chunk("data", 1_048_596, hex("00000000") + hex("82a48aba 7fcf5fba")),
  )
  val source = Bytes(ios)
  val h = CafHeader.parse(source)
  check(h.sampleRate == 48_000.0 && h.channels == 1 && h.bitsPerChannel == 32 && h.isFloat && h.littleEndian, s, "iOS take: 48 kHz mono Float32 LE")
  check(h.dataOffset == 4096L && source.position == 4096, s, "iOS take: samples from byte 4096 (afinfo's data offset)") { "${h.dataOffset}" }
  check(h.frames(-1) == 262_148L, s, "iOS take: 262148 frames (afinfo's valid frames)") { "${h.frames(-1)}" }
  check(CafHeader.isCaf(ios) && !CafHeader.isCaf(hex("52494646 00000000")), s, "sniff: caff only")

  // Float → 16-bit: the take's first two samples, and the extremes.
  val out = ByteArray(4)
  h.toPcm16(ios, 4096, 2, out)
  val first = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
  val expected = Math.round(java.lang.Float.intBitsToFloat(0xba8aa482.toInt()) * 32768.0).toInt()
  check(first == expected, s, "float → 16-bit: first sample") { "$first vs $expected" }
  val extremes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putFloat(1.5f).putFloat(-1.5f).putFloat(0.5f).putFloat(Float.NaN).array()
  val ext = ByteArray(8)
  h.toPcm16(extremes, 0, 4, ext)
  val e = ByteBuffer.wrap(ext).order(ByteOrder.LITTLE_ENDIAN)
  check(listOf(e.short, e.short, e.short, e.short).map { it.toInt() } == listOf(32767, -32768, 16384, 0), s, "float → 16-bit: clipped, scaled, NaN silent")

  // Big-endian 16-bit stereo, data before an unknown trailing chunk, size -1 (to the end).
  val be16 = caf(
    chunk("desc", 32, desc(44_100.0, "lpcm", 0, 4, 1, 2, 16)),
    chunk("info", 4, hex("00000000")),
    chunk("data", -1, hex("00000000") + hex("1234 fedc 0001 8000")),
  )
  val hb = CafHeader.parse(Bytes(be16))
  check(!hb.isFloat && !hb.littleEndian && hb.channels == 2 && hb.frames(be16.size.toLong()) == 2L, s, "big-endian 16-bit stereo, data to the end")
  val bo = ByteArray(8)
  hb.toPcm16(be16, hb.dataOffset.toInt(), 2, bo)
  val bb = ByteBuffer.wrap(bo).order(ByteOrder.LITTLE_ENDIAN)
  check(listOf(bb.short, bb.short, bb.short, bb.short).map { it.toInt() } == listOf(0x1234, -292, 1, -32768), s, "big-endian 16-bit → little-endian")

  // 24-bit little-endian integer keeps its top 16 bits.
  val le24 = caf(chunk("desc", 32, desc(48_000.0, "lpcm", 2, 3, 1, 1, 24)), chunk("data", 10, hex("00000000") + hex("563412 0000ff")))
  val h24 = CafHeader.parse(Bytes(le24))
  val o24 = ByteArray(4)
  h24.toPcm16(le24, h24.dataOffset.toInt(), 2, o24)
  val b24 = ByteBuffer.wrap(o24).order(ByteOrder.LITTLE_ENDIAN)
  check(listOf(b24.short, b24.short).map { it.toInt() } == listOf(0x1234, -256), s, "24-bit LE → 16-bit") { "${o24.toList()}" }

  // Refusals.
  check(throws { CafHeader.parse(Bytes(caf(chunk("desc", 32, desc(44_100.0, "aac ", 0, 0, 1024, 2, 0)), chunk("data", 4, hex("00000000"))))) }?.contains("aac") == true, s, "AAC in CAF is refused")
  check(throws { CafHeader.parse(Bytes(caf(chunk("data", 4, hex("00000000"))))) } != null, s, "data before desc is refused")
  check(throws { CafHeader.parse(Bytes(caf(chunk("desc", 32, desc(48_000.0, "lpcm", 1, 2, 1, 1, 16))))) } != null, s, "16-bit float is refused")
  check(throws { CafHeader.parse(Bytes(hex("52494646 00000000 57415645"))) } != null, s, "a WAV file is refused")
  check(throws { CafHeader.parse(Bytes(iosHead)) } != null, s, "a truncated file is refused")
}
