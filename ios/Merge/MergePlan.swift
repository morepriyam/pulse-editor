import Foundation

/// Which path a merge takes.
/// - join: every clip shares one format that fits the output, and none has a rendered edit or a
///   trimmed start.
/// - selective: the clips share that format, but some have a rotate / flip / crop / speed edit or
///   a trimmed start: only those are rendered into the shared format, then everything joins.
/// - encode: the clips don't share a format that fits: the whole timeline is encoded once.
struct MergePlan {
  enum Path {
    case join
    case selective(render: [Int])
    case encode(reasons: [String])
  }

  /// A VBR encode overshoots its target: recordings aimed at 5 Mbps average 6–7 Mbps. Clips up to
  /// this multiple of the chosen bitrate still count as at it (1.6× of 5 Mbps is the 8 Mbps an
  /// import may carry and still pass through untouched in Pulse's import rules).
  static let bitrateTolerance = 1.6

  let path: Path

  init(clips: [MergeClip], media: [Probe.Media], options: MergeOptions) {
    let blockers = Self.joinBlockers(media: media, options: options)
    // A clip trimmed at its start is rendered too. Copied, it would keep the frames back to its
    // keyframe, hidden by an edit list: Firefox ignores a video edit list (it shows those frames
    // and plays the picture behind the sound), and next to rendered clips FFmpeg drops the frames
    // before each such join (trac #6584).
    let render = clips.indices.filter { Self.needsRender(clips[$0]) || clips[$0].startMs > 0 }
    if !blockers.isEmpty {
      path = .encode(reasons: blockers)
    } else if render.isEmpty {
      path = .join
    } else {
      path = .selective(render: render)
    }
  }

  /// Edits that change pixels or timing, so the clip can't be copied.
  static func needsRender(_ clip: MergeClip) -> Bool {
    clip.rotation.truncatingRemainder(dividingBy: 360) != 0 || clip.flipped || clip.crop != nil
      || Swift.abs(clip.speed - 1) > 0.0001 || (clip.holdEndMs ?? 0) > 0
  }

  /// Why these clips can't be joined without re-encoding (empty when they can).
  static func joinBlockers(media: [Probe.Media], options: MergeOptions) -> [String] {
    var reasons: [String] = []
    guard let first = media.first?.result.video else { return ["clip 1 has no video"] }

    for (i, m) in media.enumerated() {
      let n = i + 1
      guard let v = m.result.video, m.videoTrack != nil else {
        reasons.append("clip \(n) has no video")
        continue
      }
      if v.codec != "h264" { reasons.append("clip \(n) is \(v.codec), not h264") }
      if v.transfer != .sdr || v.bitDepth > 8 { reasons.append("clip \(n) is HDR or 10-bit") }
      if v.mirrored { reasons.append("clip \(n) is mirrored") }
      let swapped = Int(v.rotation) % 180 != 0
      let (w, h) = swapped ? (v.height, v.width) : (v.width, v.height)
      if w != options.width || h != options.height {
        reasons.append("clip \(n) displays \(Int(w))x\(Int(h)), not \(Int(options.width))x\(Int(options.height))")
      }
      if v.width != first.width || v.height != first.height || v.rotation != first.rotation {
        reasons.append("clip \(n) is coded differently from clip 1")
      }
      if v.fps > 0 && v.fps.rounded() != options.fps.rounded() {
        reasons.append("clip \(n) is \(v.fps.rounded()) fps, not \(options.fps.rounded())")
      }
      if v.bitrate > options.bitrate * bitrateTolerance {
        reasons.append("clip \(n) is \(Int(v.bitrate / 1000)) kbps, above the chosen \(Int(options.bitrate / 1000))")
      }
      // Audio from more than one clip is re-encoded by the join anyway (into the draft's layout),
      // so differing sample rates or channel counts don't need the video re-encoded. A single
      // clip's audio is copied, so it has to be AAC already.
      if let a = m.result.audio, a.codec != "aac" { reasons.append("clip \(n) audio is \(a.codec), not aac") }
    }
    return reasons
  }
}
