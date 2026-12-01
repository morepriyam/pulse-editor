// A JVM-only build that runs pulse-editor's plain-Kotlin voiceover code
// (../src/main/java/com/margelo/nitro/pulseeditor/voiceover) on a Mac or a CI runner: no Android
// Gradle Plugin, no React Native, no device. The Kotlin JVM plugin and kotlin-stdlib come from the
// Gradle cache (`gradle --offline`) or Maven Central.

pluginManagement {
  repositories {
    gradlePluginPortal()
    mavenCentral()
  }
}

dependencyResolutionManagement {
  repositories {
    mavenCentral()
  }
}

rootProject.name = "pulse-editor-jvm-tests"
