import AVFoundation

@main struct VoiceoverMixRegression {
  static func main() async throws {
    let root = URL(fileURLWithPath: CommandLine.arguments[1])
    let video = root.appendingPathComponent("source.mp4")
    let narration = root.appendingPathComponent("narration.caf").path
    let clips = (0..<3).map { _ in MergeClip(uri: video.path, startMs: 0, endMs: 20_000,
      speed: 1, muted: false, rotation: 0, flipped: false, crop: nil) }
    let media = try await Probe.load(video)
    let options = MergeOptions(width: 160, height: 96, fps: 30, bitrate: 500_000,
      audio: MergeAudio(sampleRate: 48_000, channels: 1), voiceover: nil, sourceMuted: false, voiceoverMuted: false)
    let long = [VoiceoverAudio(uri: narration, timelineStartMs: 0, sourceStartMs: 0, sourceEndMs: 60_000)]
    let short = [
      VoiceoverAudio(uri: narration, timelineStartMs: 2000, sourceStartMs: 1000, sourceEndMs: 3000),
      VoiceoverAudio(uri: narration, timelineStartMs: 5000, sourceStartMs: 4000, sourceEndMs: 6000),
      VoiceoverAudio(uri: narration, timelineStartMs: 18_500, sourceStartMs: 2000, sourceEndMs: 5000),
      VoiceoverAudio(uri: narration, timelineStartMs: 39_000, sourceStartMs: 10_000, sourceEndMs: 12_000),
      VoiceoverAudio(uri: narration, timelineStartMs: 58_000, sourceStartMs: 100, sourceEndMs: 5100),
    ]
    let fitted = [
      VoiceoverAudio(uri: narration, timelineStartMs: 8000, sourceStartMs: 2000, sourceEndMs: 12_000, playbackRate: 1.25),
      VoiceoverAudio(uri: root.appendingPathComponent("fitted.caf").path, timelineStartMs: 50_000,
        sourceStartMs: 2000, sourceEndMs: 14_000, playbackRate: 1.2)
    ]
    for rate in [0.0, 0.0312, 32.001, Double.infinity, Double.nan] {
      var take = fitted[0]
      take.playbackRate = rate
      do {
        _ = try await Timeline.insertVoiceover([take], into: AVMutableComposition(), duration: CMTime(value: 60, timescale: 1))
        fatalError("Accepted invalid narration rate")
      } catch MergeError.invalid { }
    }
    for (name, takes, sourceMuted, voiceoverMuted) in [
      ("minute", long, false, false), ("takes", short, false, false),
      ("source-muted", short, true, false), ("voiceover-muted", short, false, true),
      ("both-muted", short, true, true), ("fitted", fitted, false, false),
    ] {
      var mix = options
      mix.voiceover = takes; mix.sourceMuted = sourceMuted; mix.voiceoverMuted = voiceoverMuted
      // The exact composition played by PulsePreview, encoded only for inspection.
      let target = RenderTarget(size: CGSize(width: 160, height: 96), transform: .identity,
        canvas: CGSize(width: 160, height: 96), fps: 30, bitrate: 500_000, audio: mix.audio)
      let preview = try await Timeline.compose(clips.map { ($0, media) }, target: target,
        voiceover: takes, sourceMuted: sourceMuted, voiceoverMuted: voiceoverMuted)
      precondition(Probe.ms(preview.duration) == 60_000)
      if !preview.audioTracks.isEmpty {
        try await AudioEncode.run(preview.composition, audio: mix.audio,
          to: root.appendingPathComponent("\(name)-preview.mp4"), progress: { _ in })
      }
      let result = try await Merge.run(clips, mix, progress: MergeProgress { _ in })
      let output = root.appendingPathComponent("\(name)-export.mp4")
      try? FileManager.default.removeItem(at: output)
      try FileManager.default.moveItem(at: fileURL(result.uri), to: output)
      precondition(abs(result.durationMs - 60_000) < 50)
      print("\(name): \(result.durationMs) ms, preview tracks=\(preview.audioTracks.count)")
    }
    // A sped-up middle clip shortens only picture/source sound. Narration stays on the draft
    // clock across both boundaries and through the final selective render-and-join path.
    let retimed = [clips[0], MergeClip(uri: video.path, startMs: 0, endMs: 20_000,
      speed: 2, muted: false, rotation: 0, flipped: false, crop: nil), clips[2]]
    let crossing = [
      VoiceoverAudio(uri: narration, timelineStartMs: 19_500, sourceStartMs: 1000, sourceEndMs: 4000),
      VoiceoverAudio(uri: narration, timelineStartMs: 28_500, sourceStartMs: 2000, sourceEndMs: 5000),
      VoiceoverAudio(uri: narration, timelineStartMs: 48_000, sourceStartMs: 3000, sourceEndMs: 7000),
    ]
    var mix = options
    mix.voiceover = crossing; mix.sourceMuted = true
    let target = RenderTarget(size: CGSize(width: 160, height: 96), transform: .identity,
      canvas: CGSize(width: 160, height: 96), fps: 30, bitrate: 500_000, audio: mix.audio)
    let preview = try await Timeline.compose(retimed.map { ($0, media) }, target: target,
      voiceover: crossing, sourceMuted: true)
    precondition(Probe.ms(preview.duration) == 50_000)
    try await AudioEncode.run(preview.composition, audio: mix.audio,
      to: root.appendingPathComponent("retimed-preview.mp4"), progress: { _ in })
    let result = try await Merge.run(retimed, mix, progress: MergeProgress { _ in })
    let output = root.appendingPathComponent("retimed-export.mp4")
    try? FileManager.default.removeItem(at: output)
    try FileManager.default.moveItem(at: fileURL(result.uri), to: output)
    precondition(abs(result.durationMs - 50_000) < 50)
    print("retimed: \(result.durationMs) ms, narration spans sped-up clip boundaries")

    // One recording spans five beats. Exercise both ends of the effective mix range,
    // including its allowance for measured picture windows rounded to whole milliseconds.
    let spoken = root.appendingPathComponent("markers.caf").path
    let sections: [(sourceMs: Double, endMs: Double, atMs: Double, rate: Double)] = [
      (0, 2000, 0, 1), (2000, 6000, 2000, 2), (6000, 8000, 4000, 0.5),
      (8000, 24_000, 8000, 32), (24_000, 24_250, 8500, 0.03125),
    ]
    let words = sections.map { section in
      VoiceoverAudio(uri: spoken, timelineStartMs: section.atMs, sourceStartMs: section.sourceMs,
        sourceEndMs: section.endMs, playbackRate: section.rate)
    }
    let markerClips = sections.map { section in
      MergeClip(uri: video.path, startMs: 0, endMs: (section.endMs - section.sourceMs) / section.rate,
        speed: 1, muted: false, rotation: 0, flipped: false, crop: nil)
    }
    var markers = options
    markers.sourceMuted = true
    markers.voiceover = words
    let markerPreview = try await Timeline.compose(markerClips.map { ($0, media) }, target: target,
      voiceover: words, sourceMuted: true)
    precondition(abs(Probe.ms(markerPreview.duration) - 16_500) < 1)
    try await AudioEncode.run(markerPreview.composition, audio: markers.audio,
      to: root.appendingPathComponent("markers-preview.mp4"), progress: { _ in })
    let markerExport = try await Merge.run(markerClips, markers, progress: MergeProgress { _ in })
    let markerOutput = root.appendingPathComponent("markers-export.mp4")
    try? FileManager.default.removeItem(at: markerOutput)
    try FileManager.default.moveItem(at: fileURL(markerExport.uri), to: markerOutput)

    // Extend a trimmed video before a different shot. Exercise the preview composition
    // and the actual exporter; verify.py inspects the decoded picture and sound.
    var held = MergeClip(uri: root.appendingPathComponent("moving.mp4").path, startMs: 500,
      endMs: 2000, speed: 1, muted: false, rotation: 0, flipped: false, crop: nil)
    held.holdEndMs = 1500
    let next = clips[0]
    let heldClips = [held, next]
    let composed = try await Timeline.compose([(held, try await Probe.load(fileURL(held.uri))), (next, media)], target: target)
    precondition(abs(Probe.ms(composed.starts[1]) - 3000) < 1)
    var heldMix = options
    heldMix.voiceover = [VoiceoverAudio(uri: narration, timelineStartMs: 500, sourceStartMs: 0, sourceEndMs: 2500)]
    let heldExport = try await Merge.run(heldClips, heldMix, progress: MergeProgress { _ in })
    let heldOutput = root.appendingPathComponent("held-export.mp4")
    try? FileManager.default.removeItem(at: heldOutput)
    try FileManager.default.moveItem(at: fileURL(heldExport.uri), to: heldOutput)

    // At 2× the final canvas frame can be earlier than the source frame just before the trim.
    let spedClip = MergeClip(uri: held.uri, startMs: 500, endMs: 2500, speed: 2, muted: false,
      rotation: 0, flipped: false, crop: nil, holdEndMs: 1500)
    let sped = try await Merge.run([spedClip], options, progress: MergeProgress { _ in })
    let spedOutput = root.appendingPathComponent("held-sped-export.mp4")
    try? FileManager.default.removeItem(at: spedOutput)
    try FileManager.default.moveItem(at: fileURL(sped.uri), to: spedOutput)
  }
}
