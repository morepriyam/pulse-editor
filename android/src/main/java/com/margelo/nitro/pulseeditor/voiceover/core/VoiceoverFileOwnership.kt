package com.margelo.nitro.pulseeditor.voiceover.core

import java.io.File

/**
 * A completed native capture is ours only until a stop promise hands it to JavaScript. The host
 * may still be copying that file when another voiceover workflow starts. A port of
 * ios/VoiceoverFileOwnership.swift.
 */
class VoiceoverFileOwnership(private val file: File) {
  @Volatile private var delivered = false

  /** Call before resolving the promise: its recipient can immediately start another take. */
  fun transferToHost() {
    delivered = true
  }

  /** Replacement, view destruction and canceled completion clean up unclaimed files only. */
  fun discardIfUnclaimed() {
    if (delivered) return
    file.delete()
  }
}
