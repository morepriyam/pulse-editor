package com.margelo.nitro.pulseeditor.voiceover.core

/**
 * The warm microphone's sample stream, between the read thread and the preview (all calls are
 * synchronized). Unlike iOS, where the press is the shared host-clock anchor, an Android take's
 * anchor is known only once the first moving frame is released, a frame or more after the press.
 * So timestamped chunks are kept: the last [prerollSeconds] while idle, everything since the press
 * (up to [pendingSeconds]) while armed; [begin] replays them into the take's writer, which then
 * selects samples by timestamp exactly as on iOS.
 */
class VoiceoverInput(
  val sampleRate: Double,
  private val prerollSeconds: Double = 0.5,
  private val pendingSeconds: Double = 3.0,
) {
  private class Chunk(val samples: ShortArray, val count: Int, val host: Double)

  private val chunks = ArrayDeque<Chunk>()
  private var armedSink: PcmSink? = null
  private var take: VoiceoverSamples? = null

  /** The host time (s) just past the newest sample read; -infinity before the first. */
  var latestInputEnd = Double.NEGATIVE_INFINITY
    @Synchronized get
    private set

  @get:Synchronized val hasInput: Boolean get() = latestInputEnd.isFinite()
  @get:Synchronized val busy: Boolean get() = armedSink != null || take != null

  /** [count] samples whose first was captured at [host] seconds. The array is kept: don't reuse it. */
  @Synchronized
  fun onChunk(samples: ShortArray, count: Int, host: Double) {
    if (count <= 0) return
    latestInputEnd = host + count / sampleRate
    take?.let {
      it.append(samples, count, host)
      return
    }
    chunks.addLast(Chunk(samples, count, host))
    val keep = if (armedSink != null) pendingSeconds else prerollSeconds
    while (chunks.isNotEmpty() && chunks.first().let { it.host + it.count / sampleRate } < latestInputEnd - keep) chunks.removeFirst()
  }

  /** The press: keep everything from here until [begin] names the take's first instant. */
  @Synchronized
  fun arm(sink: PcmSink) {
    check(!busy) { "A take is already in progress." }
    armedSink = sink
  }

  /** The take starts at [start] host seconds: kept chunks go to its writer, later ones follow. */
  @Synchronized
  fun begin(start: Double) {
    val sink = checkNotNull(armedSink) { "No take is armed." }
    armedSink = null
    val writer = VoiceoverSamples(sampleRate, sink, start)
    for (c in chunks) writer.append(c.samples, c.count, c.host)
    chunks.clear()
    take = writer
  }

  @get:Synchronized val begun: Boolean get() = take != null

  /** The release: samples from [stop] host seconds on are left out. False when no take has begun. */
  @Synchronized
  fun requestStop(stop: Double): Boolean {
    val writer = take ?: return false
    writer.stop = stop
    return true
  }

  /**
   * The take, closed, once the input has delivered the samples up to its stop (or now, when
   * [force]d at the deadline). Null while it waits, and when there's no stopping take.
   */
  @Synchronized
  fun finishIfDelivered(force: Boolean): Result<VoiceoverSamples.Finished>? {
    val writer = take ?: return null
    if (!writer.stop.isFinite()) return null
    val delivered = latestInputEnd >= writer.stop
    if (!delivered && !force) return null
    take = null
    return try {
      val finished = writer.finish()
      if (!delivered) throw VoiceoverError.noCapture()
      Result.success(finished)
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  /** Drop an armed or running take (released before it could be placed); the input stays warm. */
  @Synchronized
  fun abandon() {
    take?.let { runCatching { it.finish() } }
    armedSink?.let { runCatching { it.close() } }
    take = null
    armedSink = null
  }

  /** Cancel: close (and forget) an armed or running take and the kept chunks. Files are the caller's. */
  @Synchronized
  fun reset() {
    take?.let { runCatching { it.finish() } }
    armedSink?.let { runCatching { it.close() } }
    take = null
    armedSink = null
    chunks.clear()
    latestInputEnd = Double.NEGATIVE_INFINITY
  }
}
