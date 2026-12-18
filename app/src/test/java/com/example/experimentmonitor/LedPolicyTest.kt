package com.example.experimentmonitor

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class LedPolicyTest {
    private val width = 240
    // Three synthetic seven-segment 8s on a dark panel, green channel only.
    private fun panel(level: Int, blur: Int = 0, count: Int = 3): LedMetrics {
        val px = IntArray(width * 90)
        for (i in px.indices) {
            val x = i % width
            val y = i / width
            val u = x % 80
            val segment = x / 80 < count && (
                (u in 17..62 && (abs(y - 10) < 4 || abs(y - 45) < 4 || abs(y - 80) < 4)) ||
                (y in 10..80 && (abs(u - 17) < 4 || abs(u - 62) < 4)))
            px[i] = if (segment) level else 6
        }
        repeat(blur) {
            val copy = px.clone()
            for (i in width until px.size - width) {
                if (i % width in 1..238)
                    px[i] = (copy[i] * 4 + copy[i-1] + copy[i+1] + copy[i-width] + copy[i+width]) / 8
            }
        }
        return LedPolicy.measure(IntArray(px.size) { px[it] shl 8 }, width)
    }

    @Test fun jpegSampleSizeIsPositiveAndBoundedInBothOrientations() {
        assertEquals(1, LedPolicy.decodeSampleSize(640, 480))
        assertEquals(1, LedPolicy.decodeSampleSize(2048, 1536))
        assertEquals(2, LedPolicy.decodeSampleSize(3024, 4032))
        assertEquals(2, LedPolicy.decodeSampleSize(4032, 3024))
        assertEquals(4, LedPolicy.decodeSampleSize(4097, 3072))
        assertEquals(8, LedPolicy.decodeSampleSize(12000, 9000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidJpegDimensionsAreRejected() {
        LedPolicy.decodeSampleSize(0, -1)
    }

    @Test fun respectsDeviceStepAndRange() {
        assertEquals(listOf(-3, -6), LedPolicy.steps(0, -12, 1.0 / 3))
        assertEquals(listOf(-2, -3), LedPolicy.steps(0, -3, 0.5))
        assertEquals(listOf(-1), LedPolicy.steps(0, -1, 0.5))
        assertEquals(listOf(0, -2), LedPolicy.steps(2, -3, 0.5))
    }

    @Test fun unsupportedCameraSkipsExtraShots() {
        assertTrue(LedPolicy.steps(0, 0, 0.0).isEmpty())
        assertTrue(LedPolicy.steps(0, -3, Double.NaN).isEmpty())
        assertTrue(LedPolicy.steps(-2, -2, 1.0).isEmpty())
    }

    @Test fun boxSurvivesRestartAndRejectsRotation() {
        val b = LedBox(.1f, .3f, .7f, .55f, 4f/3, 1)
        assertEquals(b, LedBox.parse(b.serialize()))
        assertTrue(b.matches(1600, 1200, 1))
        assertFalse(b.matches(1200, 1600, 1))
        assertFalse(b.matches(1600, 1200, 3))
    }

    @Test fun tapMakesSmallBoxInFrameIncludingNearEdges() {
        for (aspect in listOf(0.75f, 4f/3, 16f/9)) {
            for (x in listOf(0f, .64f, 1f)) for (y in listOf(0f, .37f, 1f)) {
                val box = LedBox.around(x, y, aspect, 0)
                assertTrue(box.valid)
                assertTrue(x in box.left..box.right && y in box.top..box.bottom)
            }
        }
    }

    @Test fun corruptRoiFallsBackToNormal() {
        for (text in listOf(null, "", "a,b", "0,0,0.01,0.01,1,0", "0,0,1.2,1,1,0", "0,0,NaN,1,1,0"))
            assertNull(LedBox.parse(text))
    }

    @Test fun ordinarySceneKeepsBaseline() {
        val gray = LedPolicy.measure(IntArray(2400) { 0x767676 }, 120)
        val red = LedPolicy.measure(IntArray(2400) { 0xff0000 }, 120)
        assertFalse(gray.needsBracket)
        assertFalse(red.needsBracket)
        assertEquals(0, LedPolicy.choose(listOf(gray, red)))
    }

    @Test fun clearDisplayDoesNotTriggerExtraExposure() {
        val good = panel(194)
        assertTrue(good.plausible)
        assertFalse(good.needsBracket)
        assertEquals(0, LedPolicy.choose(listOf(good, panel(186), panel(120))))
    }

    @Test fun selectsSharperUnclippedDigitsOverBlownOrDarkExposure() {
        val blown = panel(255, 5)
        assertTrue(blown.needsBracket)
        assertEquals(1, LedPolicy.choose(listOf(blown, panel(190), panel(30))))
        assertEquals(2, LedPolicy.choose(listOf(blown, panel(252), panel(170))))
    }

    @Test fun catchesWhiteClippingEvenWhenNoGreenRemains() {
        val blown = LedPolicy.measure(IntArray(2400) { if (it % 10 == 0) 0xffffff else 0 }, 120)
        assertTrue(blown.needsBracket)
        assertEquals(1, LedPolicy.choose(listOf(blown, panel(176))))
    }

    @Test fun candidatesWithMissingDigitsOrNoLightLose() {
        val base = panel(255)
        assertEquals(0, LedPolicy.choose(listOf(base, panel(187, count = 1), panel(0))))
    }

    @Test fun holdsOriginalWhenThereIsNoClearGain() {
        val base = panel(191)
        assertEquals(0, LedPolicy.choose(listOf(base, base, base)))
        assertEquals(0, LedPolicy.choose(listOf(panel(0))))
        assertEquals(0, LedPolicy.choose(listOf(panel(20), panel(15))))
    }
}
