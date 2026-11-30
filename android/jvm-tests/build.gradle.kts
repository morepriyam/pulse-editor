// Compiles the plain-Kotlin voiceover code with the checks in src/main/kotlin and runs them:
//
//   gradle --offline -q -p android/jvm-tests run
//
// Prints one line per check (`ok` or `FAIL ...`) and the count, and exits 1 when any check
// fails. Output stays in this folder's build/ (git-ignored).

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  kotlin("jvm") version "2.1.20"
  application
}

kotlin {
  sourceSets["main"].kotlin.srcDir("../src/main/java/com/margelo/nitro/pulseeditor/voiceover")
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
  mainClass.set("com.margelo.nitro.pulseeditor.checks.VoiceoverChecksKt")
}
