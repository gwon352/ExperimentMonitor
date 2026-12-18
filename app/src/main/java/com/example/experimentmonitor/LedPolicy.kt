package com.example.experimentmonitor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Coordinates are relative to the upright JPEG, never to PreviewView or its letterbox. */
internal data class LedBox(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val aspect: Float, val displayRotation: Int
) {
    val valid: Boolean get() = left >= 0 && top >= 0 && right <= 1 && bottom <= 1 &&
        right - left >= 0.04f && bottom - top >= 0.02f && aspect > 0 &&
        aspect.isFinite() && displayRotation in 0..3

    fun matches(width: Int, height: Int, rotation: Int) = valid && rotation == displayRotation &&
        width > 0 && height > 0 && abs(width.toFloat() / height / aspect - 1f) < 0.025f

    fun serialize() = listOf(left, top, right, bottom, aspect, displayRotation).joinToString(",")
    companion object {
        fun around(x: Float, y: Float, aspect: Float, rotation: Int): LedBox {
            // Give a small display a fixed margin, even if it sits near a frame edge.
            val w = .16f
            val h = (.52f * w * aspect).coerceIn(.04f, .35f)
            val l = (x - w / 2f).coerceIn(0f, 1f - w)
            val t = (y - h / 2f).coerceIn(0f, 1f - h)
            return LedBox(l, t, minOf(1f, l + w), minOf(1f, t + h), aspect, rotation)
        }

        fun parse(value: String?): LedBox? = runCatching {
            val v = requireNotNull(value).split(',')
            require(v.size == 6)
            LedBox(v[0].toFloat(), v[1].toFloat(), v[2].toFloat(), v[3].toFloat(),
                v[4].toFloat(), v[5].toInt()).takeIf { it.valid }
        }.getOrNull()
    }
}

internal data class LedMetrics(
    val green: Double, val clipped: Double, val white: Double, val contrast: Int,
    val peak: Int, val sharpness: Double, val columns: Int
) {
    // Estimates, not a reading of the digits. Never discard the only exposure on a low score.
    val plausible get() = green in 0.003..0.67 && peak >= 78 && contrast >= 38
    val needsBracket get() = (green >= 0.002 || white >= 0.003) &&
        (clipped > 0.015 || white > 0.003 || peak >= 238 || green > 0.30 || sharpness < 0.13)
    val score get() = 50 * min(1.0, sharpness / 0.42) +
        30 * min(1.0, contrast / 145.0) + 20 * min(1.0, peak / 165.0) -
        27 * min(1.0, clipped / max(green + white, 0.001)) -
        25 * min(1.0, white / max(green + white, 0.001)) -
        30 * ((green - 0.30) / 0.37).coerceIn(0.0, 1.0)
}

internal object LedPolicy {
    /** Decode the same power-of-two preview for both region selection and scoring. */
    fun decodeSampleSize(width: Int, height: Int): Int {
        require(width > 0 && height > 0)
        val longest = max(width, height).toLong()
        var sample = 1
        while (longest > 2048L * sample) sample *= 2
        return sample
    }

    // CameraX indices are device specific. Request -1 and -2 EV relative to the original.
    fun steps(base: Int, minimum: Int, evPerIndex: Double): List<Int> {
        if (minimum >= base || !evPerIndex.isFinite() || evPerIndex <= 0) return emptyList()
        return listOf(1, 2).map {
            max(minimum, base - max(1, (it / evPerIndex).roundToInt()))
        }.distinct()
    }

    fun measure(argb: IntArray, width: Int): LedMetrics {
        require(width > 1 && argb.size >= width * 2 && argb.size % width == 0)
        val histogram = IntArray(256)
        val previous = IntArray(width)
        val occupied = IntArray(12)
        var green = 0
        var clipped = 0
        var white = 0
        var edgeEnergy = 0.0
        var edgeTotal = 0.0
        var left = 0
        for (i in argb.indices) {
            val x = i % width
            val rgb = argb[i]
            val g = (rgb ushr 8) and 255
            val other = max((rgb ushr 16) and 255, rgb and 255)
            histogram[g]++
            val lit = g >= 65 && g - other >= max(22, g / 7)
            if (lit) green++
            if (g >= 245 && other >= 222) white++
            if (g >= 250 && (lit || other >= 222)) clipped++
            // Green-channel gradients, weighted toward steep transitions. Ignore background texture.
            val signal = if (g - other >= 12 || (g >= 225 && other >= 205)) g else 0
            if (signal > 0 || previous[x] > 0 || (x > 0 && left > 0)) {
                val dx = if (x > 0) abs(left - signal) else 0
                val dy = if (i >= width) abs(previous[x] - signal) else 0
                edgeTotal += (dx + dy).toDouble()
                edgeEnergy += (dx * dx + dy * dy).toDouble()
            }
            previous[x] = signal
            left = signal
        }
        fun percentile(f: Double): Int {
            val target = (argb.size * f).roundToInt().coerceAtLeast(1)
            var count = 0
            for (v in histogram.indices) {
                count += histogram[v]
                if (count >= target) return v
            }
            return 255
        }
        val peak = percentile(0.998)
        val n = argb.size.toDouble()
        val minLit = max(2, argb.size / 1200)
        // Compare bright stroke coverage instead of the dim halo around the display.
        // Include white cores on the clipped baseline, even when little green remains.
        val core = max(68, peak * 7 / 10)
        for (i in argb.indices) {
            val g = (argb[i] ushr 8) and 255
            if (g < core) continue
            val other = max((argb[i] ushr 16) and 255, argb[i] and 255)
            if (g - other >= max(22, g / 7) || (g >= 245 && other >= 222)) {
                occupied[(i % width) * 12 / width]++
            }
        }
        var mask = 0
        occupied.forEachIndexed { i, count -> if (count >= minLit) mask = mask or (1 shl i) }
        return LedMetrics(green / n, clipped / n, white / n, peak - percentile(0.35), peak,
            edgeEnergy / max(1.0, edgeTotal * max(peak, 1)), mask)
    }

    fun choose(samples: List<LedMetrics>): Int {
        val original = samples.first()
        var best = 0
        var target = if (original.plausible) original.score + 6.0 else 32.0
        for (i in 1 until samples.size) {
            val m = samples[i]
            if (!m.plausible) continue
            // Reject most partially extinguished displays (e.g. LED multiplexing).
            val visible = Integer.bitCount(original.columns)
            if (visible >= 4 && Integer.bitCount(m.columns and original.columns) * 3 < visible * 2) continue
            if (original.plausible && original.white < 0.003 && m.green < original.green * 0.16) continue
            if (m.score > target) {
                target = m.score
                best = i
            }
        }
        return best
    }
}
