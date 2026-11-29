/// At the last frame a fit-enabled recording can continue briefly against the capture clock.
/// Returning an end in source-timeline ms keeps the tail available for a later rate change.
enum VoiceoverCaptureWindow {
  static let maxOverrunMs = 2000.0

  static func endMs(pictureMs: Double, durationMs: Double, startMs: Double, elapsedMs: Double, allowOverrun: Bool) -> Double {
    let end = min(durationMs, max(startMs, pictureMs))
    guard allowOverrun, end >= durationMs - 1 else { return end }
    return min(durationMs + maxOverrunMs, max(end, startMs + elapsedMs))
  }
}
