package com.margelo.nitro.pulseeditor.voiceover

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToLong

/** One narration take as merge and the preview receive it (`VoiceoverAudio`), plus its file's length. */
class NarrationTake(
  val uri: String,
  val timelineStartMs: Double,
  val sourceStartMs: Double,
  val sourceEndMs: Double,
  /** Effective rate for this source window, after fitting and picture speed edits (null = 1). */
  val rate: Double?,
  /** The take file's length, ms (null when unknown): the part past it is left out, as on iOS. */
  val fileDurationMs: Double?,
  val sourceIsPcm: Boolean,
)

/** What plays of a take: its source window, µs, at `rate`, from `timelineStartUs` to `timelineEndUs`. */
class NarrationPart(
  val uri: String,
  val sourceStartUs: Long,
  val sourceEndUs: Long,
  val rate: Double,
  val timelineStartUs: Long,
  val timelineEndUs: Long,
  val sourceIsPcm: Boolean,
) {
  val timelineUs: Long get() = timelineEndUs - timelineStartUs
}

/** A lane laid end to end from 0 to the picture's end: silence, or a part. */
sealed class NarrationStep {
  class Gap(val durationUs: Long) : NarrationStep()

  class Play(val part: NarrationPart) : NarrationStep()
}

/**
 * Narration takes → lanes Media3 can play: each lane an audio-only sequence of gaps and parts that
 * don't overlap, so overlapping takes go to separate lanes and mix (iOS gives each take its own
 * composition track: `Timeline.insertVoiceover`). Same rules as iOS:
 * - a take with an invalid placement, trim or rate fails the whole timeline;
 * - a take starting at or after the picture's end is skipped;
 * - each take is clamped to the picture's end in source time (so a fitted final take keeps
 *   the tail recorded past the last frame), and to its file's length.
 * Every lane runs to the picture's end, so no lane makes the timeline longer. Plain Kotlin, for
 * the JVM tests.
 */
object NarrationLanes {
  const val INVALID = "A voiceover take has an invalid placement, trim or playback rate."

  // Match iOS spectral time-pitch. Whole-ms cut rounding can take the measured rate
  // just outside the nominal 1/16…20× range from take fit and picture speed edits.
  private val effectiveRates = 0.03125..32.0

  /** Rates within this of 1 play unchanged (as merge's clip speeds). */
  private const val UNIT_RATE_TOLERANCE = 0.0001

  fun parts(takes: List<NarrationTake>, pictureUs: Long): List<NarrationPart> {
    val parts = mutableListOf<NarrationPart>()
    for (take in takes) {
      val requested = take.rate ?: 1.0
      require(
        requested.isFinite() && requested in effectiveRates &&
          take.timelineStartMs.isFinite() && take.sourceStartMs.isFinite() && take.sourceEndMs.isFinite() &&
          take.timelineStartMs >= 0 && take.sourceStartMs >= 0 && take.sourceEndMs > take.sourceStartMs,
      ) { INVALID }
      val rate = if (abs(requested - 1) <= UNIT_RATE_TOLERANCE) 1.0 else requested
      val atUs = (take.timelineStartMs * 1000).roundToLong()
      if (atUs >= pictureUs) continue
      val startUs = (take.sourceStartMs * 1000).roundToLong()
      // The picture left after `at`, in source time: a fitted take plays faster, so more of it fits.
      var endUs = min((take.sourceEndMs * 1000).roundToLong(), startUs + floor((pictureUs - atUs) * rate).toLong())
      take.fileDurationMs?.takeIf { it.isFinite() && it >= 0 }?.let { endUs = min(endUs, (it * 1000).roundToLong()) }
      if (endUs <= startUs) continue
      val lengthUs = min(((endUs - startUs) / rate).roundToLong(), pictureUs - atUs)
      if (lengthUs <= 0) continue
      parts += NarrationPart(take.uri, startUs, endUs, rate, atUs, atUs + lengthUs, take.sourceIsPcm)
    }
    return parts
  }

  /** Parts packed into as few lanes as possible: each part, in timeline order, goes to the first lane free by its start. */
  fun lanes(parts: List<NarrationPart>): List<List<NarrationPart>> {
    val lanes = mutableListOf<MutableList<NarrationPart>>()
    for (part in parts.sortedBy { it.timelineStartUs }) {
      val lane = lanes.firstOrNull { it.last().timelineEndUs <= part.timelineStartUs }
      if (lane != null) lane += part else lanes += mutableListOf(part)
    }
    return lanes
  }

  /** A lane as Media3 lays a sequence out: each part after a gap to its start, then a gap to the picture's end. */
  fun steps(lane: List<NarrationPart>, pictureUs: Long): List<NarrationStep> {
    val steps = mutableListOf<NarrationStep>()
    var cursorUs = 0L
    for (part in lane) {
      require(part.timelineStartUs >= cursorUs && part.timelineEndUs <= pictureUs) { "Narration parts overlap in a lane." }
      if (part.timelineStartUs > cursorUs) steps += NarrationStep.Gap(part.timelineStartUs - cursorUs)
      steps += NarrationStep.Play(part)
      cursorUs = part.timelineEndUs
    }
    if (pictureUs > cursorUs) steps += NarrationStep.Gap(pictureUs - cursorUs)
    return steps
  }

  /** Takes → each lane's steps, empty when nothing plays. */
  fun plan(takes: List<NarrationTake>, pictureUs: Long): List<List<NarrationStep>> =
    lanes(parts(takes, pictureUs)).map { steps(it, pictureUs) }
}
