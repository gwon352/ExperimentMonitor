package com.example.experimentmonitor

import org.junit.Assert.*
import org.junit.Test

class StrokeQualityTest {
    private fun display(dot:Boolean=true, level:Int=190, margin:Int=10, chopped:Boolean=false,
                        white:Boolean=false, solid:Boolean=false):LedMetrics {
        val w=194+2*margin
        val px=IntArray(w*(90+2*margin))
        for(y in 0 until 90)for(x in 0 until 194){
            if(chopped && y<52)continue
            val segment=listOf(0,66,140).any { start ->
                val u=x-start
                u in 1..50 && y in 1..85 && (solid || u<7 || u>44 || y<7 || y>79 || y in 40..46)
            }
            if(segment || (dot && y in 79..85 && x in 124..130))
                px[(y+margin)*w+x+margin]=if(white)0xFFFFFF else level shl 8
        }
        return LedPolicy.measure(px,w)
    }
    @Test fun countsEnclosedDarkGaps() {
        val panel=display()
        assertEquals(6,panel.shape.holes)
        assertTrue(panel.shape.dot)
        assertEquals(3,panel.shape.pieces)
        assertTrue(panel.clear)
    }
    @Test fun blackPaddingDoesNotHideClippedStrokes() {
        val small=display(level=255)
        val large=display(level=255,margin=130)
        assertTrue(small.clipped>large.clipped*3)
        assertEquals(1.0,large.shape.clippedRatio,.0001)
        assertEquals(small.shape.clippedRatio,large.shape.clippedRatio,.0001)
        assertTrue(large.needsBracket)
    }
    @Test fun saturatedWhiteOutputTriggersNewExposure(){
        val hot=display(white=true,solid=true)
        assertTrue(hot.needsBracket)
        assertFalse(hot.clear)
        assertEquals(1,LedPolicy.choose(listOf(hot,display())))
    }
    @Test fun missingDotIsNotAnImprovement() {
        val b=display(level=255)
        val noDot=display(dot=false)
        assertTrue(b.shape.dot)
        assertFalse(noDot.shape.dot)
        assertEquals(0,LedPolicy.choose(listOf(b,noDot)))
    }
    @Test fun rejectsPartialScan() {
        assertEquals(0,LedPolicy.choose(listOf(display(level=255),display(chopped=true))))
    }
    @Test fun unlitOrDarkShotsNeverDefeatABaseline(){
        assertEquals(0,LedPolicy.choose(listOf(display(level=255),display(level=0),display(level=35))))
    }
    @Test fun clearsClippedStrokeProblemAndDoesNotOverRewardSolidWhite() {
        val blurred=display(white=true,solid=true)
        val bright=display(level=255)
        val clear=display(level=178)
        assertTrue(blurred.score<clear.score)
        assertEquals(2,LedPolicy.choose(listOf(blurred,bright,clear)))
    }
}
