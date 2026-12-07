// The Nitro transport structs and the few Media3/AndroidX names MergePlan.kt imports, so the
// shipping window code compiles on the JVM without the Android SDK or React Native.
@file:Suppress("unused")

package com.margelo.nitro.pulseeditor

enum class Transfer { SDR, HLG, PQ }
data class MergeCrop(val x: Double, val y: Double, val w: Double, val h: Double)
data class MergeClip(val uri: String, val startMs: Double, val endMs: Double, val speed: Double, val muted: Boolean, val rotation: Double, val flipped: Boolean, val crop: MergeCrop?, val holdEndMs: Double? = null)
data class ProbeVideo(val codec: String, val width: Double, val height: Double, val rotation: Double, val mirrored: Boolean, val fps: Double, val bitrate: Double, val bitDepth: Double, val transfer: Transfer, val durationMs: Double)
data class ProbeAudio(val codec: String, val sampleRate: Double, val channels: Double)
data class ProbeResult(val durationMs: Double, val video: ProbeVideo?, val audio: ProbeAudio?)
data class MergeAudio(val sampleRate: Double, val channels: Double)
data class MergeOptions(val width: Double, val height: Double, val fps: Double, val bitrate: Double, val audio: MergeAudio)
