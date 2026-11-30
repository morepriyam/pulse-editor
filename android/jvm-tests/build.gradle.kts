// Compiles pulse-editor's plain-Kotlin cores (no android.* imports) with the runners in
// src/main/kotlin and runs one of them:
//
//   gradle --offline -q -p android/jvm-tests run
//   gradle --stop
//
// `-PmainClass=<fqcn>` picks another runner (default: voiceover recording), so a later runner needs
// no edit here. Output stays in this folder's build/ (git-ignored).

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  kotlin("jvm") version "2.1.20"
  application
}

val pulseEditor = "../src/main/java/com/margelo/nitro/pulseeditor"

kotlin {
  // Voiceover recording: VoiceoverSamples, VoiceoverCaptureWindow, the input clock, WAV writer...
  sourceSets["main"].kotlin.srcDir("$pulseEditor/voiceover/core")
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_17)
    allWarningsAsErrors.set(true)
  }
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

application {
  mainClass.set(
    providers.gradleProperty("mainClass").orElse("com.margelo.nitro.pulseeditor.voiceover.recording.VoiceoverRecordingMain"),
  )
}
