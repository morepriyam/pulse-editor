// Compiles pulse-editor's plain-Kotlin voiceover and preview-seek code (no android.* imports) with the runners in
// src/main/kotlin and runs every runner:
//
//   gradle --offline -q -p android/jvm-tests run
//   gradle --stop
//
// Each runner prints one line per check (`ok` or `FAIL ...`) and its count, and exits 1 when any
// check fails. A new runner is one more line in `runners`. Output stays in this folder's build/
// (git-ignored).

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  kotlin("jvm") version "2.1.20"
}

kotlin {
  // NarrationLanes, CafHeader and the recording core (voiceover/core). VoiceoverCapture and
  // VoiceoverRecorder use AudioRecord and Media3, so they only build in the Android module.
  sourceSets["main"].kotlin.srcDir("../src/main/java/com/margelo/nitro/pulseeditor/voiceover")
  sourceSets["main"].kotlin.exclude("VoiceoverCapture.kt", "VoiceoverRecorder.kt")
  // The preview's seek frame math (PreviewFrames); the rest of preview/ uses Media3.
  sourceSets["main"].kotlin.srcDir("../src/main/java/com/margelo/nitro/pulseeditor/preview")
  sourceSets["main"].kotlin.exclude("DragLayer.kt", "PreviewComposition.kt")
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_17)
    allWarningsAsErrors.set(true)
  }
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

val runners = mapOf(
  "narrationChecks" to "com.margelo.nitro.pulseeditor.checks.VoiceoverChecksKt",
  "previewFrameChecks" to "com.margelo.nitro.pulseeditor.checks.PreviewFramesChecksKt",
  "recordingChecks" to "com.margelo.nitro.pulseeditor.voiceover.recording.VoiceoverRecordingMain",
).map { (name, main) ->
  tasks.register<JavaExec>(name) {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set(main)
  }
}

tasks.register("run") { dependsOn(runners) }
