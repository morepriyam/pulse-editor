package com.margelo.nitro.pulseeditor.voiceover

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import androidx.media3.common.Player
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.ReactContext
import com.facebook.react.common.LifecycleState
import com.facebook.react.modules.core.PermissionAwareActivity
import com.facebook.react.modules.core.PermissionListener
import com.facebook.react.uimanager.ThemedReactContext
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverCaptureWindow
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverError
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverFileOwnership
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverStallWatch
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverStallWatch.Companion.SETTLE_NS
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverStallWatch.Companion.UNSET
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverStallWatch.Companion.WATCH_MS
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverTiming
import java.io.File
import kotlin.math.min

/** What the voiceover recorder needs from the preview (HybridPulsePreview). */
internal interface VoiceoverHost {
  val player: Player?
  val durationMs: Double
  val fps: Double
  /** Loaded and settled: no rebuild, seek, swap or drag on its way. */
  fun settled(): Boolean
  /** onTime. */
  fun time(timeMs: Double, playing: Boolean)
  /** onStatus with this error (null clears one). */
  fun status(error: String?)
}

/** A finished take: VoiceoverTake's fields. */
internal class VoiceoverTaken(val uri: String, val take: VoiceoverTiming.Take)

/**
 * The preview's voiceover recording (prepare/start/stop/cancel), as ios/HybridPulsePreview.swift
 * does it, kept out of HybridPulsePreview: the preview forwards its four methods and a few events
 * (frames released, playing changes, pause, seek, drag, rebuild, drop).
 *
 * The anchor. iOS starts the player at the press's host time, so the press is the anchor. Media3
 * has no start-at-host-time: the press calls play(), and the anchor (the monotonic time at which
 * the picture showed the start) comes from the moving frames' release times
 * (VideoFrameMetadataListener) plus the time from release to the screen ([DISPLAY_LATENCY_NS]),
 * settled over the first second of moving picture ([SETTLE_NS]). The microphone's kept reads
 * cover the gap (VoiceoverInput).
 *
 * Everything runs on [main], where the player lives.
 */
internal class VoiceoverRecorder(
  private val context: ReactContext,
  private val main: Handler,
  private val host: VoiceoverHost,
  newFile: () -> File,
) {
  /** The app's context: a view's ThemedReactContext never updates its own lifecycle state. */
  private val app: ReactContext = (context as? ThemedReactContext)?.reactApplicationContext ?: context
  private val capture = VoiceoverCapture(context, main, newFile).also { it.onInterrupted = { interrupt() } }
  private var generation = 0
  private var recording = false
  private var stopping = false
  private var allowsOverrun = false
  private var holdPicture = false
  val holdingPicture: Boolean get() = recording && holdPicture
  private var pressNs = 0L
  private var anchorNs = UNSET
  private var firstFrameNs = UNSET
  /** The newest frame released while recording: its time, when it's on screen, and the gap to it. */
  private var framePtsUs = 0L
  private var frameShownNs = UNSET
  private var frameGapMs = 0.0
  /** Each moving frame's estimate of the anchor until it settles: when it's shown, the estimate. */
  private val anchorEstimates = ArrayList<Pair<Long, Long>>()
  private var startMs = 0.0
  /** The player's volume before a take muted it (monitoring is off while recording). */
  private var heldVolume: Float? = null
  private var result: Result<VoiceoverTaken>? = null
  private var resultFile: VoiceoverFileOwnership? = null
  private val waiters = mutableListOf<(Result<VoiceoverTaken>) -> Unit>()
  /** Preparation waiting for the activity to resume (after the permission dialog). */
  private var onResume: (() -> Unit)? = null

  private val lifecycle = object : LifecycleEventListener {
    override fun onHostResume() {
      onResume?.let {
        onResume = null
        it()
      }
    }

    // Backgrounding releases the microphone, as didEnterBackground does on iOS. Not while the
    // permission dialog is up: nothing is prepared then.
    override fun onHostPause() = interrupt()

    override fun onHostDestroy() = release(discardCompleted = true)
  }

  /** The take's stall decisions, at the composition's frame rate. */
  private var stalls = VoiceoverStallWatch(30.0)

  /** CompositionPlayer may briefly buffer between a frozen frame and the next video. */
  private val Player.bufferingToPlay: Boolean
    get() = playWhenReady && playbackState == Player.STATE_BUFFERING

  /** While playing: the picture keeps to the capture clock, and its first moving frame comes. */
  private val watchdog = object : Runnable {
    override fun run() {
      if (!recording) return
      val p = host.player ?: return
      val now = System.nanoTime()
      // A fit take whose picture ended before settling: settle on the frames shown.
      if (anchorNs == UNSET && p.playbackState == Player.STATE_ENDED) settleAnchor(ended = true)
      if (anchorNs == UNSET) {
        if (stalls.anchorLate(now, pressNs, firstFrameNs)) {
          interrupt(STALLED)
          return
        }
      } else if ((p.isPlaying || p.bufferingToPlay) && stalls.tick(pictureMs(p, now), startMs, (now - anchorNs) / 1e6)) {
        interrupt(STALLED)
        return
      }
      main.postDelayed(this, WATCH_MS)
    }
  }

  init {
    app.addLifecycleEventListener(lifecycle)
  }

  // MARK: The preview's methods

  fun prepare(done: (Throwable?) -> Unit) {
    val gen = generation
    withPermission { granted ->
      when {
        gen != generation -> done(closed())
        !granted -> done(VoiceoverError(0, "Allow microphone access in Settings to record voiceover."))
        else -> whenResumed {
          if (gen != generation) {
            done(closed())
            return@whenResumed
          }
          capture.prepare { error ->
            when {
              gen != generation -> done(closed())
              error != null -> done(error)
              else -> {
                host.status(null)
                done(null)
              }
            }
          }
        }
      }
    }
  }

  fun start(allowEndOverrun: Boolean, holdPicture: Boolean, done: (Result<Double>) -> Unit) {
    val p = host.player
    if (p == null || !host.settled() || recording || stopping) {
      done(Result.failure(VoiceoverError(0, "Wait for the preview to finish loading before recording.")))
      return
    }
    p.pause()
    val start = p.currentPosition.toDouble()
    if (!holdPicture && start >= host.durationMs - 1) {
      done(Result.failure(VoiceoverError(0, "Move the playhead before the end to record voiceover.")))
      return
    }
    try {
      capture.start()
    } catch (e: Exception) {
      done(Result.failure(e))
      return
    }
    discardCompleted()
    allowsOverrun = allowEndOverrun
    this.holdPicture = holdPicture
    startMs = start
    anchorNs = UNSET
    firstFrameNs = UNSET
    frameShownNs = UNSET
    anchorEstimates.clear()
    stalls = VoiceoverStallWatch(host.fps)
    heldVolume = heldVolume ?: p.volume
    p.volume = 0f
    recording = true
    pressNs = System.nanoTime()
    if (holdPicture) {
      // A paused image has no advancing frame to wait for, including a one-frame clip.
      anchorNs = pressNs
      capture.begin(anchorNs / 1e9)
    } else {
      p.play()
      main.removeCallbacks(watchdog)
      main.postDelayed(watchdog, WATCH_MS)
    }
    done(Result.success(start))
  }

  fun stop(done: (Result<VoiceoverTaken>) -> Unit) {
    val completed = result
    when {
      completed != null -> deliver(done, completed)
      recording || stopping -> {
        waiters += done
        if (recording) finish()
      }
      else -> done(Result.failure(VoiceoverError(0, "There is no voiceover take to finish.")))
    }
  }

  fun cancel() = release()

  // MARK: Preview events

  /** A frame released on its way to the screen (VideoFrameMetadataListener), on main. */
  fun onFrame(presentationTimeUs: Long, releaseTimeNs: Long) {
    if (!recording || holdPicture) return
    if (firstFrameNs == UNSET) {
      if (!VoiceoverTiming.isMovingFrame(presentationTimeUs, releaseTimeNs, startMs, pressNs)) return
      firstFrameNs = releaseTimeNs + DISPLAY_LATENCY_NS
      frameGapMs = 0.0
    } else if (presentationTimeUs > framePtsUs) {
      frameGapMs = min(MAX_FRAME_GAP_MS, (presentationTimeUs - framePtsUs) / 1000.0)
    }
    framePtsUs = presentationTimeUs
    frameShownNs = releaseTimeNs + DISPLAY_LATENCY_NS
    if (anchorNs != UNSET) return
    anchorEstimates += frameShownNs to VoiceoverTiming.anchorNs(releaseTimeNs, presentationTimeUs, startMs, DISPLAY_LATENCY_NS)
    if (stalls.settleDue(frameShownNs, firstFrameNs, ended = false)) settleAnchor(ended = false)
  }

  /**
   * The take's anchor from the frames so far (VoiceoverTiming.settledAnchorNs); its samples start
   * there. Once [SETTLE_NS] of picture has been shown, a picture that shifted meanwhile cancels
   * the take; a take released (or a picture ended) sooner settles on what it has.
   */
  private fun settleAnchor(ended: Boolean) {
    if (anchorNs != UNSET || anchorEstimates.isEmpty()) return
    val anchor = VoiceoverTiming.settledAnchorNs(anchorEstimates, firstFrameNs, SETTLE_NS)
    if (!ended && stalls.shiftedWhileSettling(anchorEstimates, firstFrameNs, anchor)) {
      interrupt(STALLED)
      return
    }
    anchorNs = anchor
    anchorEstimates.clear()
    capture.begin(anchor / 1e9)
  }

  fun onPlayingChanged(isPlaying: Boolean) {
    if (!recording || holdPicture || isPlaying) return
    val p = host.player ?: return
    if (p.playbackState == Player.STATE_ENDED || p.currentPosition >= host.durationMs - 1) {
      // The picture ended before the anchor settled (a take started in the final beat).
      settleAnchor(ended = true)
      // Keep the microphone on its clock until release: JS needs the whole take to tell a small
      // overrun from a phrase too long to fit.
      if (allowsOverrun) return
      finish()
    } else if (!p.bufferingToPlay) interrupt(STOPPED)
  }

  /** The person paused (the view's pause()). */
  fun onPause() {
    if (recording) interrupt(STOPPED)
  }

  /** A seek or a drag moved the playhead. */
  fun onPlayheadMoved() {
    if (recording) interrupt(MOVED)
  }

  /** A new timeline is being swapped in. */
  fun onRebuild() {
    if (recording || stopping) interrupt()
  }

  /** The view is going away. */
  fun onDrop() {
    release(discardCompleted = true)
    app.removeLifecycleEventListener(lifecycle)
  }

  // MARK: Takes

  /** The picture on screen at [nowNs], from the frames released since the anchor. */
  private fun pictureMs(p: Player, nowNs: Long): Double =
    if (p.playbackState == Player.STATE_ENDED) host.durationMs
    else min(host.durationMs, VoiceoverTiming.pictureMs(framePtsUs, frameShownNs, nowNs, maxOf(1000 / maxOf(1.0, host.fps), frameGapMs)))

  private fun finish() {
    if (!recording) return
    val p = host.player
    recording = false
    main.removeCallbacks(watchdog)
    p?.pause()
    val now = System.nanoTime()
    // Released before the picture settled: the frames so far place the take.
    settleAnchor(ended = true)
    val anchor = anchorNs
    if (p == null || anchor == UNSET) {
      // Released before the picture moved: there is nothing to place. The microphone stays warm.
      restoreVolume()
      capture.abandon()
      settle(Result.failure(VoiceoverError.noCapture()))
      return
    }
    val duration = host.durationMs
    val elapsedMs = (now - anchor) / 1e6
    val picture = if (holdPicture) startMs else pictureMs(p, now)
    val end = VoiceoverCaptureWindow.endMs(picture, duration, startMs, elapsedMs, allowsOverrun, holdPicture)
    if (!holdPicture && end < duration - 1 && stalls.atRelease(picture, startMs, elapsedMs)) {
      stopping = true
      interrupt(STALLED)
      return
    }
    stopping = true
    restoreVolume()
    host.time(if (holdPicture) startMs else min(end, duration), false)
    val gen = generation
    val start = startMs
    val press = pressNs
    val frameNs = firstFrameNs
    capture.stop(VoiceoverTiming.stopHost(now / 1e9, anchor / 1e9, start, end)) { captured ->
      if (gen != generation) {
        // Cancellation ran after the writer finished but before this reply. No JS caller
        // received that file, so it has no owner to dispose it later.
        captured.getOrNull()?.let { VoiceoverFileOwnership(it.file).discardIfUnclaimed() }
        return@stop
      }
      val taken = captured.map {
        VoiceoverTaken(
          Uri.fromFile(it.file).toString(),
          VoiceoverTiming.take(
            startMs = start, endMs = end, anchorHost = anchor / 1e9, pressHost = press / 1e9,
            firstHostSeconds = it.firstHostSeconds, capturedDurationMs = it.durationMs,
            pressToPlaybackMs = if (frameNs == UNSET) -1.0 else (frameNs - press) / 1e6,
          ),
        )
      }
      captured.getOrNull()?.let { resultFile = VoiceoverFileOwnership(it.file) }
      settle(taken)
    }
  }

  private fun settle(taken: Result<VoiceoverTaken>) {
    stopping = false
    result = taken
    val waiting = waiters.toList()
    waiters.clear()
    waiting.forEach { deliver(it, taken) }
  }

  private fun deliver(done: (Result<VoiceoverTaken>) -> Unit, taken: Result<VoiceoverTaken>) {
    if (taken.isSuccess) resultFile?.transferToHost()
    done(taken)
  }

  private fun discardCompleted() {
    resultFile?.discardIfUnclaimed()
    resultFile = null
    result = null
  }

  private fun restoreVolume() {
    val volume = heldVolume ?: return
    heldVolume = null
    host.player?.volume = volume
  }

  private fun release(discardCompleted: Boolean = false) {
    generation++
    val active = recording || stopping
    // Cleared first: the player reports its pause to onPlayingChanged at once.
    recording = false
    stopping = false
    if (active) host.player?.pause()
    restoreVolume()
    onResume = null
    main.removeCallbacks(watchdog)
    if (discardCompleted) discardCompleted()
    capture.cancel()
    val waiting = waiters.toList()
    waiters.clear()
    waiting.forEach { it(Result.failure(VoiceoverError(0, "Voiceover recording was cancelled."))) }
  }

  private fun interrupt(reason: String = INTERRUPTED) {
    if (!capture.prepared && !recording && !stopping) return
    release(discardCompleted = false)
    host.status(reason)
  }

  // MARK: Permission

  private fun withPermission(done: (Boolean) -> Unit) {
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
      done(true)
      return
    }
    val activity = app.currentActivity as? PermissionAwareActivity
    if (activity == null) {
      done(false)
      return
    }
    activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST, object : PermissionListener {
      override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray): Boolean {
        if (requestCode != PERMISSION_REQUEST) return false
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        main.post { done(granted) }
        return true
      }
    })
  }

  /** The permission dialog pauses the activity: open the microphone once it's back in front. */
  private fun whenResumed(block: () -> Unit) {
    if (app.lifecycleState == LifecycleState.RESUMED) block() else onResume = block
  }

  private companion object {
    /** The longest a frame is expected to stay up (a 10 fps clip) before the picture counts as held. */
    const val MAX_FRAME_GAP_MS = 100.0
    /**
     * From a frame's release time to it being on screen: the effects pipeline, the TextureView's
     * draw and composition. TODO-measure (M5 loopback lip-sync test, issue #26 risk 1): one 60 Hz
     * refresh until then.
     */
    const val DISPLAY_LATENCY_NS = 16_667_000L
    const val PERMISSION_REQUEST = 0x766f
    const val INTERRUPTED = "Voiceover stopped because the microphone was interrupted. Reopen Voiceover to continue."
    const val STOPPED = "Voiceover was cancelled because video playback stopped. Try recording again."
    const val STALLED = "Voiceover was cancelled because video playback stalled. Try recording again."
    const val MOVED = "Voiceover was cancelled because the playhead moved. Try recording again."

    fun closed() = VoiceoverError(0, "Voiceover was closed.")
  }
}
