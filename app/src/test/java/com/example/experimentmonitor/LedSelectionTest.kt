package com.example.experimentmonitor

import org.junit.Assert.*
import org.junit.Test

class LedSelectionTest {
    // Approximations from the six displayed previews. These values describe the
    // pixels, not shutter metadata, and the selector receives no exposure labels.
    private fun frame(
        level: Int, peak: Int, lit: Int, clip: Double, edge: Double,
        pieces: Int = 1, dot: Boolean = false, width: Int = 138, height: Int = 74,
        rows: Int = 960
    ) = LedMetrics(.045, .045 * clip, .0, peak, peak, StrokeQuality(
        width, height, lit, lit, clip, .0, pieces, 4, dot, edge, rows, 63488, level
    ))

    private val halo = LedMetrics(.248,.073,.070,238,255,StrokeQuality(
        173,160,22936,12099,.495,.478,1,0,false,.13,1016,63488,255))
    private val bright = frame(249,255,7265,.224,.38,width=141,height=75,rows=448)
    private val clipped = frame(247,253,6762,.162,.33,width=140,height=75,rows=448)
    private val good = frame(215,229,6084,.001,.32)
    private val soft = frame(180,189,5046,.0,.29,2,false,137,71)
    private val dark = frame(155,163,4355,.0,.28,3,true,135,70,896)
    private val options = listOf(bright,clipped,good,soft,dark)

    @Test fun expandedHaloIsNeverUsedAsDigitHeight() {
        assertTrue(halo.needsBracket)
        assertFalse(halo.shape.canGuide)
        assertTrue(good.shape.height < halo.shape.height*.54)
        assertTrue(good.clear)
        val result=LedPolicy.select(listOf(halo)+options)
        assertEquals(3,result.index)
        assertTrue(result.reasons.first().contains("번짐"))
        assertTrue(result.reasons[3].startsWith("선택"))
    }

    @Test fun cachedShutterCanMoveFirstButDoesNotDecide() {
        for (first in options) {
            val frames=listOf(halo,first)+(options-first)
            assertSame(good,frames[LedPolicy.choose(frames)])
        }
    }

    @Test fun faintDotAndSplitDigitsDoNotOutweighVisibleStrokes() {
        assertTrue(dark.shape.dot)
        assertTrue(dark.needsBracket)
        assertFalse(dark.clear)
        assertTrue(good.score > soft.score)
        assertTrue(soft.score > dark.score)
        assertEquals(2,LedPolicy.choose(listOf(halo,dark,soft)))
    }

    @Test fun borderlineBrightnessStillTriggersSearchOnNormalCaptures() {
        assertTrue(soft.balanced)
        assertTrue(soft.needsBracket)
        assertFalse(good.needsBracket)
        assertEquals(1,LedPolicy.choose(listOf(soft,good)))
    }

    @Test fun aDifferentLightLevelChangesTheWinningPosition() {
        // The former winner is now clipped. The next, shorter exposure is clean.
        val brighterScene=listOf(halo,bright,bright,clipped,good,dark)
        assertEquals(4,LedPolicy.choose(brighterScene))
        val dimmerScene=listOf(halo,clipped,good,soft,dark,dark)
        assertEquals(2,LedPolicy.choose(dimmerScene))
    }

    @Test fun completePeersProtectAgainstHalfScansWhenBaseIsUnusable() {
        val half=frame(224,237,2900,.0,.90,3,true,138,32,768)
        assertTrue(half.score > good.score)
        val result=LedPolicy.select(listOf(halo,half,good,soft))
        assertEquals(2,result.index)
        assertTrue(result.reasons[1].startsWith("제외"))
        assertEquals(2,LedPolicy.choose(listOf(halo,half,good)))
    }

    @Test fun singleCredibleAlternativeSurvivesFailedCaptures() {
        assertEquals(1,LedPolicy.choose(listOf(halo,good)))
        assertEquals(1,LedPolicy.choose(listOf(halo,soft)))
    }

    @Test fun balancedExposureWinsEvenWhenAnOverexposedFrameHasMoreEdges() {
        val glare=frame(251,255,6150,.24,.96,3,true)
        assertTrue(glare.score > good.score)
        assertEquals(2,LedPolicy.choose(listOf(halo,glare,good)))
    }

    @Test fun unusableFramesReturnTheOriginalWithAWarning() {
        val dim=frame(99,112,3100,.0,.66,3,true)
        val blank=LedPolicy.measure(IntArray(200),20)
        val result=LedPolicy.select(listOf(halo,dim,blank))
        assertEquals(0,result.index)
        assertTrue(result.reasons.first().contains("기본 보관"))
        assertEquals(3,result.reasons.size)
    }

    @Test fun ordinarySceneCannotWinOnAnIsolatedBrightPixel() {
        val px=IntArray(10000)
        px[5000]=0x00ff00
        val speck=LedPolicy.measure(px,100)
        assertFalse(speck.plausible)
        assertFalse(speck.needsBracket)
        assertEquals(0,LedPolicy.choose(listOf(good,speck)))
    }

    @Test fun litCoreBrightnessDoesNotDependOnBlackMarginsOrOneHighlight() {
        for (w in listOf(60,180,420)) {
            val pixels=IntArray(w*80)
            for (y in 10..39) for (x in 12..41) {
                pixels[y*w+x]=(if (x==12) 255 else if(x<=21) 140 else 202) shl 8
            }
            assertEquals(202,LedPolicy.measure(pixels,w).shape.level)
        }
    }
}
