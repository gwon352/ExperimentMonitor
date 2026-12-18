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
    val peak: Int, val shape: StrokeQuality
) {
    val plausible get() = green >= .0007 && peak >= 72 && contrast >= 30 && shape.usable
    val needsBracket get() = shape.lit >= 6 && (green >= .0004 || white >= .0004) &&
        (shape.clippedRatio > .055 || shape.whiteRatio > .025 ||
            !shape.distinct || shape.density>.64 || shape.edge < .27)
    val score get() = shape.score + 14 * min(1.0,contrast/120.0) +
        12 * min(1.0,peak/140.0) - (if(peak<92) 12.0 else 0.0)
    val clear get() = plausible && !needsBracket && score >= 53 &&
        (shape.holes>=2 || shape.pieces>=3)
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
        var green=0; var clipped=0; var white=0
        for (rgb in argb) {
            val g = (rgb ushr 8) and 255
            val other = max((rgb ushr 16) and 255, rgb and 255)
            histogram[g]++
            val lit = g >= 65 && g - other >= max(22, g / 7)
            if (lit) green++
            if (g >= 245 && other >= 222) white++
            if (g >= 250 && (lit || other >= 222)) clipped++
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
        return LedMetrics(green/n, clipped/n, white/n, peak-percentile(.35), peak,
            StrokeQuality.inspect(argb,width,peak))
    }

    fun choose(samples: List<LedMetrics>): Int {
        val baseline = samples.first()
        var winner = 0
        var best = if (baseline.plausible) baseline.score + 2.0 else 22.0
        for (i in 1 until samples.size) {
            val m=samples[i]
            if (!m.plausible || !m.shape.keepsShapeOf(baseline.shape)) continue
            if (m.score > best) { winner=i; best=m.score }
        }
        return winner
    }
}
