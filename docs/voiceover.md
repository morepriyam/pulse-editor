# Voiceover (recording, preview and export on iOS and Android)

`PulsePreview` records draft-level narration while playing its existing timeline. The host
owns the saved media and take list; recording never edits, splits or reorders video clips.

1. Call `prepareVoiceover()` when opening the tool, before enabling its hold button. It
   requests microphone permission, activates a play-and-record audio session, preopens a
   PCM CAF and keeps an input tap running between takes.
2. Hold: call `startVoiceover()`. Native code starts the prepared player and selects input
   samples using one host-clock anchor, returning the player's starting timeline position.
   Pass `startVoiceover(true)` when the host has chosen the final beat as a fit target. The
   picture holds its last frame while the microphone continues until release or Stop.
   This retains all speech so the host can determine whether the complete take fits its
   time and rate limits. Finishing capture emits the paused time at the picture end.
   For narration over a single still, pass `startVoiceover(false, true)` to keep the current
   picture paused. The same warm microphone captures from the press until release using the
   input host clock, including at the last frame or on a one-frame clip. The returned take
   uses the paused position as its timeline origin and `onTime` keeps reporting that position.
   Choose either behavior on each press after one preparation.
   Playback is temporarily muted while recording; `MergeOptions` mute settings are untouched.
3. Release: call `stopVoiceover()`. Video pauses immediately. Capture includes samples
   through that pause's timeline position, including a buffer delivered after the release.
   Completion waits for a buffer covering that cutoff, with a one-second failure bound.
   Move/copy the returned CAF into durable storage before changing the saved take list.
4. Call `cancelVoiceover()` when leaving. It removes an unfinished take and microphone tap,
   stops the audio engine and restores the previous audio-session category. An unsaved
   completed cache file remains available for a failed-save retry. Once a successful stop
   promise delivers a file to JavaScript, the host owns its deletion after save or final disposal.
   Canceling, dropping the preview or starting another take never deletes a delivered file that
   the host may still be copying. Native cleanup removes only results that were never delivered.

Backgrounding, audio interruption/route loss, an unexpected playback pause or stall, seeking,
scrubbing and changing the composition cancel an in-progress take rather than saving audio
against a stopped or changed picture. Successful re-preparation clears the interruption status.
Input host timestamps must also remain continuous: a gap or reversal larger than 1 ms or two
sample frames (whichever is greater) rejects the take instead of compressing narration timing.
Changes to saved takes rebuild the composition; wait for its ready status and seek completion
before starting another capture. Recording rejects during a pending build, swap or seek.

`VoiceoverTake.startMs` is the first captured sample's actual timeline position. `endMs` is
the capture end on the timeline, capped to the last available sample. It can extend past the
picture end when final-beat overrun is enabled. `durationMs` is source length
and `sourceStartMs` its source trim. The input sample grid can move an edge by less than one
sample. Repeated stop calls return the same completed take, allowing the host to retry saving.

A clip can retain its last picture after its edited source window. Pass `holdEndMs` in
timeline milliseconds on that `MergeClip`. Preview and export play the existing trim and
speed, then hold its last displayed frame for the requested time. Source audio ends with
the moving picture. Narration continues through the hold and the next cut moves later.

Preview and export take the same `MergeOptions.voiceover` entries
(`uri`, `timelineStartMs`, `sourceStartMs`, `sourceEndMs`, optional `playbackRate`), plus independent `sourceMuted` and
`voiceoverMuted` flags. Unmuted tracks mix without automatic source ducking. Takes may span
clip boundaries and overlap. The host splits a single recording into consecutive source windows wherever
the picture changes its playback rate. Each window keeps its original pitch at its effective
rate, including rates below 1. The authored fit rate of 1 through 1.25 is multiplied by
the ratio of the current and recorded picture speeds (each 0.25 through 4). The nominal result
is 1/16 through 20. The native mix accepts 1/32 through 32 to allow for rounding at measured
cuts within the pitch-preserving range common to both platforms. An omitted rate defaults to 1.

### Android preview and export

Android plays and exports the same `MergeOptions.voiceover` entries, so a draft made on an
iPhone previews and exports with its narration:

- **Reading takes.** iOS takes are linear PCM CAF files (48 kHz mono Float32). A small Media3
  extractor (`media/CafExtractor.kt`) reads them as 16-bit PCM for the preview's
  CompositionPlayer, Transformer (merge), the probe and `extractAudio`. Compressed CAF is refused.
- **Placement.** `voiceover/NarrationLanes.kt` applies the iOS rules: the same validation, a take
  at or after the picture's end skipped, each take clamped to the picture's end in source time
  and to its file's length. It then packs takes that don't overlap into lanes. Each lane is an
  audio-only sequence of gaps and takes as long as the picture, and overlapping takes go to
  separate lanes and mix.
- **Preview.** Each take is clipped to its window and retimed at its rate with pitch kept.
  `voiceoverMuted` adds no lanes; `sourceMuted` drops the clips' sound and keeps the lanes.
- **Export.** PCM recordings (WAV and CAF) seek directly to each source window. An encoded input
  is decoded from its start to preserve its priming. After retiming, `TrimAudioProcessor` cuts each
  window to its exact output sample count. Both join and encode produce one AAC track for the mix.

### Android recording

Android records through the same four methods and returns the same `VoiceoverTake`. The steps
above apply, with these differences:

- **Microphone.** `prepareVoiceover()` asks for `RECORD_AUDIO` (the host app declares it), then
  opens one `AudioRecord` (MIC, 48 kHz mono 16-bit) read in 5 ms chunks on an urgent-audio thread,
  and holds transient exclusive audio focus. Each chunk's capture time comes from
  `AudioRecord.getTimestamp(TIMEBASE_MONOTONIC)`, the clock of `System.nanoTime` and Media3's
  frame release times. Takes are WAV files (`cacheDir/pulse-editor/voiceover-<uuid>.wav`).
- **Input clock.** `getTimestamp` points jitter: on a Pixel 6a a point arrives every 20 ms, mostly
  within 0.5 ms of the sample line, with single points up to 4 ms late. `VoiceoverInputClock`
  moves its line toward each new point by a sixteenth of its error, at most 0.2 ms, so reads stay
  continuous inside the 1 ms check above. A shorter run of points off the line only slews it.
  Twenty-five points in a row
  (half a second on the Pixel 6a) more than 2 ms off on the same side (input the app never read)
  move the line at once, which fails the take. So on Android a gap in the input fails a take from
  about 7 ms; a shorter one is absorbed, and the following audio moves back to the line over
  about a second. The preview logs each step (`Voiceover input clock stepped … ms`).
- **Anchor.** Media3 can't start playback at a host time, so the press calls `play()` and each
  moving frame's release time (`VideoFrameMetadataListener`) plus `DISPLAY_LATENCY_NS` (release
  to screen) estimates the anchor in `voiceover/VoiceoverRecorder.kt`. As playback starts, Media3
  can release the first frames a refresh or a whole frame late and then skip one to catch up, so
  the anchor is the median of the estimates from the second half of the first second of moving
  picture (or of all of them for a shorter take). The microphone's reads since the press are kept
  until the anchor is known. `DISPLAY_LATENCY_NS` is one 60 Hz refresh until the loopback
  lip-sync test measures it.
- **Stall check.** The picture is the newest released frame's time, moving on from when it's
  shown until its successor is due, not `Player.currentPosition`: CompositionPlayer reports the
  furthest of its sequence players (the narration lanes' among them), which runs tens of
  milliseconds from the picture as playback starts. Before the anchor settles, a picture that
  doesn't move within a second of the press, or stops 1.25 s after its first frame, cancels the
  take. Frame estimates that stay outside the settled anchor's tolerance for two watchdog
  intervals (166 ms) also cancel it. Media3 can briefly buffer and release late frames when
  switching from a frozen image to a video. The stall check continues during buffering. A take whose
  picture ends sooner (a fit take started in the final beat) settles on the frames shown. After
  that the tolerance is 50 ms or 1.5 frames, and a drift counts only on two watchdog ticks in a
  row (83 ms apart): frames reach the recorder through the main thread, and a hitch or two
  dropped frames can put one tick 50–70 ms off. The release is checked the same way (drifted
  now and on the last tick) rather than against iOS's one frame. A frame is expected to stay up
  100 ms at most: a clip slowed to 0.25× holds each frame 133 ms, which uses 33 ms of the
  tolerance and can be cancelled as stalled (Pulse's speed menu stops at 0.5×).
- **Interruptions.** Losing audio focus (a call, an alarm), the system silencing the input
  (API 29+), an audio device arriving or leaving, and backgrounding release the take and the
  microphone with a status error, as an AVAudioSession interruption or route change does on iOS.
  A Bluetooth headset microphone isn't used.

`voiceover/core` (the capture window, sample selection, input clock, take timing, WAV writer and
file ownership) is plain Kotlin and runs on a JVM with the vectors of
`tests/voiceover-samples.swift` and `tests/voiceover-file-ownership.swift`, plus 66 s of a
Pixel 6a's own `getTimestamp` points (`android/jvm-tests/src/main/resources`) replayed under ten
60 s takes.

`NarrationLanes`, the CAF header parser and `voiceover/core` are checked on a JVM, no device:

```sh
gradle --offline -q -p android/jvm-tests run
gradle --stop
```

## Timing evidence

Each take reports milliseconds measured from the native start command:

| Field                | Meaning                                                                            |
| -------------------- | ---------------------------------------------------------------------------------- |
| `pressToPlaybackMs`  | First moving frame observed by the preview display callback; −1 if none            |
| `pressToCaptureMs`   | First retained input sample's host timestamp minus the native command time         |
| `stopAlignmentMs`    | Captured sample duration minus the paused player's corresponding timeline duration |
| `audioVideoOffsetMs` | Input sample clock relative to the scheduled video clock                           |

These exclude JS touch delivery and do not measure acoustic microphone-to-picture latency.
Physical microphone, speaker/headphone latency and real one-minute spoken narration still
require device review; a simulator build or synthetic buffer test does not establish them.

Run `sh scripts/check-voiceover-samples.sh` on macOS for the actual PCM writer regression:
one minute, five successive short takes and a seek/retake at 44.1 and 48 kHz. It decodes every
CAF sample to check for omission, repetition, reordering and accumulated timestamp drift,
and checks that empty captures and missing/reordered input buffers fail. Mixing/export
validation is documented by the host app.

Run `sh scripts/check-voiceover-file-ownership.sh` for the shipping cleanup regression. It keeps
the first capture's copy pending until after cancellation and a new take starts, then verifies
that its bytes still copy intact. Undelivered replacement, preview-drop and canceled-completion
files are reclaimed.
