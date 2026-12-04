package com.margelo.nitro.pulseeditor.voiceover

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Process
import android.util.Log
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverError
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverInput
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverInputClock
import com.margelo.nitro.pulseeditor.voiceover.core.VoiceoverSamples
import com.margelo.nitro.pulseeditor.voiceover.core.WavWriter
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * The microphone stays running while the voiceover tool is open (ios/VoiceoverCapture.swift). A
 * press selects samples from this already warm input by their capture time, so a take never
 * misses its opening to a cold recorder.
 *
 * One AudioRecord (MIC, 48 kHz mono 16-bit) is read on its own thread at urgent-audio priority in
 * 5 ms reads. Each read's capture time comes from AudioRecord.getTimestamp(TIMEBASE_MONOTONIC),
 * the clock of System.nanoTime and Media3's releaseTimeNs, through VoiceoverInputClock; neither
 * JS nor the player supplies guessed recording times. Takes are WAV files (WavWriter).
 *
 * While prepared it holds transient exclusive audio focus. Losing focus (a call, an alarm), the
 * system silencing this client (API 29+), and an audio device arriving or leaving all report
 * [onInterrupted]: the preview then releases the take and the microphone (as an AVAudioSession
 * interruption or route change does on iOS).
 *
 * Every method runs on [main]; only the read thread touches the AudioRecord's reads.
 */
internal class VoiceoverCapture(
  context: Context,
  private val main: Handler,
  /** A fresh take file (cacheDir/pulse-editor/voiceover-<uuid>.wav). */
  private val newFile: () -> File,
) {
  class Finished(val file: File, val firstHostSeconds: Double, val durationMs: Double)

  /** The system took the microphone away while prepared. Called on main. */
  var onInterrupted: () -> Unit = {}

  private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  private val input = VoiceoverInput(SAMPLE_RATE.toDouble())
  private var record: AudioRecord? = null
  private var released: AtomicBoolean? = null
  private var reader: Thread? = null
  @Volatile private var running = false
  /** Changes on every cancel: replies from an earlier microphone session are dropped. */
  private var generation = 0
  private var focusRequest: AudioFocusRequest? = null
  private var hasFocus = false
  private var deviceCallback: AudioDeviceCallback? = null
  private var recordingCallback: AudioManager.AudioRecordingCallback? = null
  /** The armed or running take's file, until it's delivered or deleted. */
  private var takeFile: File? = null
  private var finishing: ((Result<Finished>) -> Unit)? = null
  private var readyWaiter: ((Throwable?) -> Unit)? = null
  private val readyTimeout = Runnable {
    val waiter = readyWaiter ?: return@Runnable
    readyWaiter = null
    cancel()
    waiter(VoiceoverError(4, "The microphone did not become ready. Reopen Voiceover and try again."))
  }
  private val finishDeadline = Runnable {
    input.finishIfDelivered(force = true)?.let { delivered(generation, it) }
  }

  /** The microphone is open (from AudioRecord start until cancel). */
  var prepared = false
    private set

  private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
    // A ducking request (a notification sound) leaves the input alone.
    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) interrupted("audio focus lost ($change)")
  }

  /**
   * Open the microphone (RECORD_AUDIO already granted). [done] gets null once a timestamped read
   * has arrived, so push-to-talk can't race the input's start, or the error (2 s at most).
   */
  @SuppressLint("MissingPermission")
  fun prepare(done: (Throwable?) -> Unit) {
    if (prepared && running) {
      if (input.hasInput) {
        done(null)
      } else {
        // Already opening: wait with the earlier caller.
        val earlier = readyWaiter
        readyWaiter = { error ->
          earlier?.invoke(error)
          done(error)
        }
      }
      return
    }
    // A failed re-arm or stopped input must release its recorder before opening another.
    if (record != null || prepared) cancel()
    val gen = generation
    try {
      requestFocus()
      val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
      if (minBytes <= 0) throw noInput()
      // Room for 200 ms, so a late read thread loses nothing.
      val bytes = maxOf(minBytes * 2, SAMPLE_RATE / 5 * 2)
      val r = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes)
      if (r.state != AudioRecord.STATE_INITIALIZED) {
        r.release()
        throw noInput()
      }
      record = r
      val releasedFlag = AtomicBoolean(false)
      released = releasedFlag
      input.reset()
      watch(r)
      r.startRecording()
      if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw noInput()
      running = true
      prepared = true
      readyWaiter = done
      main.postDelayed(readyTimeout, READY_TIMEOUT_MS)
      reader = Thread({ read(r, releasedFlag, gen) }, "PulseVoiceoverInput").also { it.start() }
      if (Build.VERSION.SDK_INT >= 29 && r.activeRecordingConfiguration?.isClientSilenced == true) interrupted("silenced at start")
    } catch (e: Exception) {
      readyWaiter = null
      cancel()
      done(e)
    }
  }

  private fun read(r: AudioRecord, releasedFlag: AtomicBoolean, gen: Int) {
    try {
      Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
    } catch (e: Exception) {
      runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
    }
    val clock = VoiceoverInputClock(SAMPLE_RATE.toDouble())
    val stamp = AudioTimestamp()
    var framesRead = 0L
    var announced = false
    try {
      while (running) {
        // Kept by VoiceoverInput (a take's opening, before its anchor is known): a fresh array.
        val chunk = ShortArray(CHUNK_FRAMES)
        val n = r.read(chunk, 0, CHUNK_FRAMES)
        if (!running) break
        if (n < 0) {
          Log.w("PulseEditor", "Voiceover input read failed: $n")
          main.post { if (gen == generation) interrupted("read error $n") }
          break
        }
        if (n == 0) continue
        val first = framesRead
        framesRead += n
        // Some inputs report a zero or stale time while starting: only a recent one is a point on the line.
        if (r.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS &&
          stamp.nanoTime > 0 && abs(stamp.nanoTime - System.nanoTime()) < STAMP_MAX_AGE_NS) {
          val step = clock.update(stamp.framePosition, stamp.nanoTime)
          // A step inside a take fails it: say how far the input's times moved, and where.
          if (step != 0L) Log.i("PulseEditor", "Voiceover input clock stepped ${"%.2f".format(step / 1e6)} ms at frame ${stamp.framePosition}")
        }
        // Before the input's first timestamp a read has no capture time: it can't be placed.
        if (!clock.valid) continue
        input.onChunk(chunk, n, clock.nsAt(first) / 1e9)
        if (!announced) {
          announced = true
          main.post { inputReady(gen) }
        }
        input.finishIfDelivered(force = false)?.let { result -> main.post { delivered(gen, result) } }
      }
    } finally {
      if (releasedFlag.compareAndSet(false, true)) r.release()
    }
  }

  private fun inputReady(gen: Int) {
    if (gen != generation) return
    val waiter = readyWaiter ?: return
    readyWaiter = null
    main.removeCallbacks(readyTimeout)
    waiter(null)
  }

  /** The press: samples from here on are kept until [begin] names the take's first instant. */
  fun start() {
    if (!prepared || !running || !input.hasInput || input.busy) throw notReady()
    val file = newFile()
    file.parentFile?.mkdirs()
    val sink = WavWriter(file, SAMPLE_RATE, 1)
    try {
      input.arm(sink)
    } catch (e: Exception) {
      runCatching { sink.close() }
      file.delete()
      throw notReady()
    }
    takeFile = file
  }

  /** The take's anchor: the host time (s) at which the picture showed its start. */
  fun begin(anchorHostSeconds: Double) {
    runCatching { input.begin(anchorHostSeconds) }
  }

  /** A take released before its anchor was known: drop it, keep the microphone warm. */
  fun abandon() {
    input.abandon()
    takeFile?.delete()
    takeFile = null
  }

  /**
   * Finish after the input has delivered the read covering [stopHostSeconds] (a read's length is
   * the HAL's to choose, so a fixed delay could lose the final syllable), or fail at 1 s.
   */
  fun stop(stopHostSeconds: Double, done: (Result<Finished>) -> Unit) {
    if (!input.requestStop(stopHostSeconds)) {
      abandon()
      main.post { done(Result.failure(VoiceoverError.noCapture())) }
      return
    }
    finishing = done
    main.postDelayed(finishDeadline, FINISH_TIMEOUT_MS)
    input.finishIfDelivered(force = false)?.let { result -> main.post { delivered(generation, result) } }
  }

  private fun delivered(gen: Int, result: Result<VoiceoverSamples.Finished>) {
    // A canceled session deleted its take file already.
    if (gen != generation) return
    main.removeCallbacks(finishDeadline)
    val file = takeFile
    takeFile = null
    val done = finishing
    finishing = null
    val out = if (file == null) Result.failure(VoiceoverError.noCapture())
    else result.map { Finished(file, it.firstHostSeconds, it.durationMs) }
    if (out.isFailure) file?.delete()
    done?.invoke(out)
  }

  /** Called on tool exit, interruption, background and view destruction. */
  fun cancel() {
    generation++
    running = false
    main.removeCallbacks(readyTimeout)
    main.removeCallbacks(finishDeadline)
    unwatch()
    record?.let { r ->
      runCatching { r.stop() } // unblocks the read thread, which releases the recorder
      val flag = released
      if (reader?.isAlive != true && flag?.compareAndSet(false, true) != false) r.release()
    }
    record = null
    reader = null
    released = null
    input.reset()
    takeFile?.delete()
    takeFile = null
    abandonFocus()
    prepared = false
    readyWaiter?.let {
      readyWaiter = null
      it(VoiceoverError.noCapture())
    }
    finishing?.let {
      finishing = null
      it(Result.failure(VoiceoverError.noCapture()))
    }
  }

  private fun interrupted(why: String) {
    if (!prepared) return
    Log.i("PulseEditor", "Voiceover input interrupted: $why")
    onInterrupted()
  }

  private fun requestFocus() {
    val result = if (Build.VERSION.SDK_INT >= 26) {
      val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(
          AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
        )
        .setOnAudioFocusChangeListener(focusListener, main)
        .build()
      focusRequest = request
      audio.requestAudioFocus(request)
    } else {
      @Suppress("DEPRECATION")
      audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
    }
    hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    // Refused during a call: the microphone is someone else's.
    if (!hasFocus) throw notReadyToOpen()
  }

  private fun abandonFocus() {
    if (Build.VERSION.SDK_INT >= 26) {
      focusRequest?.let { audio.abandonAudioFocusRequest(it) }
      focusRequest = null
    } else if (hasFocus) {
      @Suppress("DEPRECATION")
      audio.abandonAudioFocus(focusListener)
    }
    hasFocus = false
  }

  private fun watch(r: AudioRecord) {
    // Registering reports every device already connected as added: only a new one counts.
    val known = audio.getDevices(AudioManager.GET_DEVICES_ALL).map { it.id }.toHashSet()
    val devices = object : AudioDeviceCallback() {
      override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
        val fresh = addedDevices.filter { it.id !in known }
        if (fresh.isNotEmpty()) interrupted("device added: ${fresh.map { it.type }}")
      }

      override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
        if (removedDevices.isNotEmpty()) interrupted("device removed: ${removedDevices.map { it.type }}")
      }
    }
    audio.registerAudioDeviceCallback(devices, main)
    deviceCallback = devices
    if (Build.VERSION.SDK_INT >= 29) {
      val silenced = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
          val session = runCatching { r.audioSessionId }.getOrNull() ?: return
          val mine = configs.firstOrNull { it.clientAudioSessionId == session } ?: return
          if (mine.isClientSilenced) interrupted("silenced")
        }
      }
      r.registerAudioRecordingCallback(Executor { main.post(it) }, silenced)
      recordingCallback = silenced
    }
  }

  private fun unwatch() {
    deviceCallback?.let { audio.unregisterAudioDeviceCallback(it) }
    deviceCallback = null
    val callback = recordingCallback
    if (callback != null && Build.VERSION.SDK_INT >= 29) runCatching { record?.unregisterAudioRecordingCallback(callback) }
    recordingCallback = null
  }

  private companion object {
    const val SAMPLE_RATE = 48_000
    /** 5 ms reads. */
    const val CHUNK_FRAMES = SAMPLE_RATE / 200
    const val READY_TIMEOUT_MS = 2_000L
    const val FINISH_TIMEOUT_MS = 1_000L
    const val STAMP_MAX_AGE_NS = 1_000_000_000L

    fun noInput() = VoiceoverError(1, "The microphone has no usable input.")
    fun notReady() = VoiceoverError(2, "The microphone is not ready. Reopen Voiceover and try again.")
    fun notReadyToOpen() = VoiceoverError(4, "The microphone did not become ready. Reopen Voiceover and try again.")
  }
}
