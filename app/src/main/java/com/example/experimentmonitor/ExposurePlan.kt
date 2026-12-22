package com.example.experimentmonitor

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class Shutter(val iso: Int, val ns: Long) {
    val label get() = "ISO $iso · " + timeLabel(ns)
}
internal fun timeLabel(ns: Long): String = if (ns < 500_000_000L && ns > 0)
    "1/" + (1_000_000_000.0 / ns).roundToInt() + "초"
else String.format(Locale.US, "%.3f초", ns / 1e9)

internal data class Reading(
    val iso: Int? = null, val ns: Long? = null, val source: String = "미기록",
    val autoExposure: Boolean? = null
) {
    fun matches(wanted: Shutter): Boolean? {
        if (autoExposure == true) return false
        if (ns == null || iso == null) return null
        if (ns <= 0 || iso <= 0 || wanted.ns <= 0 || wanted.iso <= 0) return false
        // Compare the absolute deviation first to include both tolerance endpoints.
        return abs(ns - wanted.ns) / wanted.ns.toDouble() <= .12 &&
            abs(iso - wanted.iso) / wanted.iso.toDouble() <= .15
    }
    val text get() = if (iso == null && ns == null) "측정값 없음" else
        "$source  ISO ${iso ?: "—"} · ${ns?.let { timeLabel(it) } ?: "시간 미기록"}"
}
internal data class SensorLimits(
    val id: String, val isoMin: Int, val isoMax: Int, val minNs: Long, val maxNs: Long
) {
    init { require(isoMin > 0 && isoMax >= isoMin && minNs > 0 && maxNs >= minNs) }
    val description get() = "후면 $id · ISO $isoMin–$isoMax · ${timeLabel(minNs)}~${timeLabel(maxNs)}"
}

internal data class LedSettings(
    val iso: Int = 100,
    val testSpeed: Int = 0, // only the diagnostic button uses a single shutter override
    val useManual: Boolean = true,
    val pair: Boolean = false
) {
    companion object {
        val isos = listOf(50,100,200,400)
        val speeds = listOf(60,125,250,500,1000)
    }

    fun plan(limits: SensorLimits?, compare: Boolean, last: Long? = null): List<Shutter> {
        if (!useManual || limits == null) return emptyList()
        val rates = if (compare && testSpeed in speeds) listOf(testSpeed) else speeds
        val shots = rates.map {
            Shutter(iso.coerceIn(limits.isoMin, limits.isoMax),
                (1_000_000_000L / it).coerceIn(limits.minNs, limits.maxNs))
        }.distinct()
        // The first shot of every capture is still automatic. Reuse only a verified shutter.
        return if (!compare && last != null) shots.sortedBy { if (it.ns==last) 0 else 1 } else shots
    }
}

// Back camera. Map normalized, upright JPEG coordinates back to unrotated sensor axes.
internal fun LedBox.sensorCenter(degrees: Int): Pair<Float, Float> {
    val x = (left+right)*.5f
    val y = (top+bottom)*.5f
    return when (degrees) {
        0 -> x to y
        90 -> y to 1f-x
        180 -> 1f-x to 1f-y
        270 -> 1f-y to x
        else -> error("카메라 방향 확인 필요")
    }
}
