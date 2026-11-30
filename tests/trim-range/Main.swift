import AVFoundation

// Join.trimRange at a video's end (#365). Host-only: no simulator, no media files.
@main struct TrimRangeCheck {
  static func main() throws {
    let frame = CMTime(value: 1, timescale: 30)
    // A 12 s, 30 fps track: 360 frames, the last starting at 11966.7 ms.
    let track = CMTimeRange(start: .zero, duration: CMTime(value: 360, timescale: 30))
    func ms(_ t: CMTime) -> Double { (t.seconds * 1000 * 10).rounded() / 10 }

    // A split 9.5 ms before the end, stored as [11990.5, 12000]: rounds onto the end. It plays as
    // the last frame instead of failing the timeline.
    for startMs in [11_990.5, 11_984, 11_999.4] {
      let r = try Join.trimRange(startMs: startMs, endMs: 12_000, in: track, frame: frame)
      precondition(ms(r.start) == 11_966.7, "start \(startMs): \(ms(r.start))")
      precondition(ms(r.end) >= 11_999 && r.end <= track.end, "end \(startMs): \(ms(r.end))")
    }
    // Without a frame grid: the last ms.
    let noFrame = try Join.trimRange(startMs: 11_999.6, endMs: 12_000, in: track)
    precondition(ms(noFrame.start) == 11_999 && ms(noFrame.end) == 12_000, "no frame: \(ms(noFrame.start))-\(ms(noFrame.end))")
    // At 0.5x the same source window: still the last frame (timeline length whole ms).
    let slow = try Join.trimRange(startMs: 11_990.5, endMs: 12_000, in: track, frame: frame, speed: 0.5)
    precondition(ms(slow.start) == 11_966.7 && slow.end <= track.end, "slow: \(ms(slow.start))")
    // A start before the last half frame is unchanged: its nearest frame.
    let inside = try Join.trimRange(startMs: 11_980, endMs: 12_000, in: track, frame: frame)
    precondition(ms(inside.start) == 11_966.7, "inside: \(ms(inside.start))")
    let earlier = try Join.trimRange(startMs: 11_000, endMs: 12_000, in: track, frame: frame)
    precondition(ms(earlier.start) == 11_000, "earlier: \(ms(earlier.start))")

    // A start at or past the end still throws.
    for startMs in [12_000.0, 12_010, 15_000] {
      var threw = false
      do { _ = try Join.trimRange(startMs: startMs, endMs: startMs + 500, in: track, frame: frame) } catch { threw = true }
      precondition(threw, "start \(startMs) should throw")
    }
    print("trimRange: ok")
  }
}
