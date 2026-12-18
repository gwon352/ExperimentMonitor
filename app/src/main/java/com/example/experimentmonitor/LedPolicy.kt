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
    val dim get() = shape.level < 170 || contrast < 70
    val needsBracket get() = shape.lit >= 6 && (green >= .0004 || white >= .0004) &&
        (shape.level < 185 || contrast < 70 || !plausible || shape.clippedRatio > .055 || shape.whiteRatio > .025 ||
            shape.density > .64 || shape.edge < .27)
    val score get() = shape.score + 12 * min(1.0, contrast / 218.0) +
        24 * min(1.0, shape.level / 225.0) -
        20 * ((205 - shape.level) / 80.0).coerceIn(0.0, 1.0)
    val balanced get() = plausible && !dim && shape.clippedRatio <= .10 &&
        shape.whiteRatio <= .025 && shape.density <= .72 && shape.edge >= .22
    val clear get() = balanced && !needsBracket && score >= 46 &&
        (shape.holes >= 2 || shape.pieces >= 3)
}

internal data class LedDecision(val index: Int, val reasons: List<String>)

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

    fun choose(samples: List<LedMetrics>): Int = select(samples).index

    /** Index 0 is the original exposure and the last resort if no candidate is credible. */
    fun select(samples: List<LedMetrics>): LedDecision {
        val base = samples.first()
        val reference = base.shape.takeIf { base.plausible && it.canGuide }
        val peers = samples.drop(1).filter { it.plausible && it.shape.canGuide }

        fun exclude(m: LedMetrics): String? {
            val s = m.shape
            if (s.whiteRatio >= .08) return "백색 번짐"
            if (!m.plausible) return "숫자 형태 불확실"
            if (s.level < 125) return "획이 너무 어두움"
            if (reference != null) {
                if (!s.keepsShapeOf(reference)) return "획 누락 의심"
                if (reference.dot && !s.dot) return "기본 사진의 점 후보 누락"
            } else if (peers.isNotEmpty()) {
                // Count the candidate's own vote. A full frame can retain a partial
                // frame's rows, but a partial frame cannot retain a full frame's rows.
                // Do not require a decimal detected only in the dimmest frame.
                val support = peers.count { s.keepsShapeOf(it.shape) }
                if (support * 2 <= peers.size) return "다른 후보와 획 위치 불일치"
            }
            return null
        }

        val excluded = samples.map(::exclude)
        val eligible = samples.indices.filter { excluded[it] == null }
        val winner = eligible.maxWithOrNull(
            compareBy<Int> { samples[it].balanced }
                .thenBy { samples[it].score }
                .thenBy { samples[it].shape.level }
        ) ?: 0
        val reasons = samples.mapIndexed { i, m ->
            when {
                eligible.isEmpty() && i == 0 -> "유효 후보 없음 · 기본 보관"
                excluded[i] != null -> "제외 · ${excluded[i]}"
                i == winner && m.balanced -> "선택 · 밝기와 획 보존"
                i == winner -> "선택 · 판독 확인 필요"
                m.dim -> "획 밝기 또는 대비 부족"
                m.shape.clippedRatio > .10 -> "획 포화 높음"
                !m.balanced -> "번짐 또는 경계 불명확"
                else -> "적정 노출 · 점수 비교"
            }
        }
        return LedDecision(winner, reasons)
    }
}
