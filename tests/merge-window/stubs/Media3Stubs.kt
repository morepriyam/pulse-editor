@file:Suppress("unused")

package androidx.media3.common

class Format(val initializationData: List<ByteArray> = emptyList()) {
  fun initializationDataEquals(other: Format): Boolean = false
}
