package app.ezcall.android

import kotlin.math.abs
import kotlin.math.sqrt

internal data class PcmLevel(val peak: Int, val rms: Int) {
    companion object {
        fun read(pcm: ByteArray): PcmLevel {
            var peak = 0
            var energy = 0L
            for (offset in 0 until pcm.lastIndex step 2) {
                val sample = (pcm[offset].toInt() and 0xff) or (pcm[offset + 1].toInt() shl 8)
                peak = maxOf(peak, abs(sample))
                energy += sample.toLong() * sample
            }
            return PcmLevel(peak, sqrt(energy.toDouble() / (pcm.size / 2).coerceAtLeast(1)).toInt())
        }
    }
}
