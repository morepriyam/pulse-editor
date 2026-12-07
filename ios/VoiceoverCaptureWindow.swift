/// At the last frame a fit-enabled recording continues against the capture clock until release.
/// Returning an end in source-timeline ms keeps the tail available for a later rate change.
enum VoiceoverCaptureWindow {
  static func endMs(pictureMs: Double, durationMs: Double, startMs: Double, elapsedMs: Double, allowOverrun: Bool, holdPicture: Bool = false) -> Double {
    if holdPicture { return startMs + elapsedMs }
    let end = min(durationMs, max(startMs, pictureMs))
    guard allowOverrun, end >= durationMs - 1 else { return end }
    return max(end, startMs + elapsedMs)
  }
}
