package com.example.experimentmonitor

import org.junit.Assert.*
import org.junit.Test

class SensorPlanTest {
    private val camera = SensorLimits("0", 50, 3200, 125000, 1000000000)
    @Test fun noSensorSupportDoesNotIssueManualRequests() {
        assertTrue(LedSettings().plan(null,false).isEmpty())
        assertTrue(LedSettings(useManual=false).plan(camera,true).isEmpty())
    }
    @Test fun limitsAreRespectedAndClampedRequestsAreUnique() {
        val narrow = camera.copy(isoMin=125, minNs=4_000_000L, maxNs=8_000_000L)
        assertEquals(listOf(Shutter(125,8_000_000),Shutter(125,4_000_000)),LedSettings().plan(narrow,true))
        assertEquals(160, LedSettings(iso=400).plan(camera.copy(isoMax=160),false).first().iso)
    }
    @Test fun comparisonStepsAreDeterministic() {
        val steps = LedSettings().plan(camera,true,2_000_000L)
        assertEquals(listOf(16_666_666L,8_000_000L,4_000_000L,2_000_000L,1_000_000L),steps.map { it.ns })
        assertTrue(steps.all { it.iso==100 })
    }
    @Test fun diagnosticSpeedDoesNotLockAutomaticShots() {
        val s=LedSettings(iso=200,testSpeed=500)
        assertEquals(listOf(Shutter(200,2_000_000L)),s.plan(camera,true))
        assertEquals(5,s.plan(camera,false).size)
    }
    @Test fun normalSequenceTriesVerifiedSettingFirstWithoutDuplicates() {
        val s=LedSettings()
        assertEquals(2_000_000L,s.plan(camera,false,2_000_000L).first().ns)
        assertEquals(s.plan(camera,true).toSet(), s.plan(camera,false,2_000_000L).toSet())
        assertEquals(s.plan(camera,true),s.plan(camera,false,42L))
    }
    @Test fun metadataMissingMeansUnverified() {
        val req=Shutter(100,1_000_000L)
        assertNull(Reading().matches(req))
        assertNull(Reading(iso=100).matches(req))
        assertEquals("측정값 없음",Reading().text)
    }
    @Test fun actualSettingMustMatchAndAeMustNotOverride() {
        val req=Shutter(100,2_000_000L)
        assertEquals(true,Reading(101,1_985_000L,"센서",false).matches(req))
        assertEquals(false,Reading(100,2_000_000L,"센서",true).matches(req))
        assertEquals(false,Reading(640,2_000_000L).matches(req))
        assertEquals(false,Reading(100,16_666_666L).matches(req))
    }
    @Test fun exactToleranceEndpointsMatchOnBothSides() {
        val request = Shutter(100, 1_000_000L)
        for (iso in listOf(85, 115)) {
            for (ns in listOf(880_000L, 1_120_000L)) {
                assertEquals(true, Reading(iso, ns).matches(request))
            }
        }
    }
    @Test fun valuesJustOutsideEitherToleranceDoNotMatch() {
        val request = Shutter(100, 1_000_000L)
        for (iso in listOf(84, 116)) {
            assertEquals(false, Reading(iso, request.ns).matches(request))
        }
        for (ns in listOf(879_999L, 1_120_001L)) {
            assertEquals(false, Reading(request.iso, ns).matches(request))
        }
    }
    @Test fun invalidSensorValuesCannotMatchEvenIfEqual() {
        for (request in listOf(Shutter(0, 1_000_000), Shutter(-1, 1_000_000),
            Shutter(100, 0), Shutter(100, -1))) {
            assertEquals(false, Reading(request.iso, request.ns).matches(request))
        }
    }
    @Test fun meteringPointRotationIsTheInverseOfTheJpegRotation() {
        val b=LedBox(.1f,.6f,.3f,.8f,.75f,0)
        for((degrees,xy) in listOf(0 to (.2f to .7f),90 to (.7f to .8f),
            180 to (.8f to .3f),270 to (.3f to .2f))) {
            val (x,y)=b.sensorCenter(degrees)
            assertEquals(xy.first,x,.001f)
            assertEquals(xy.second,y,.001f)
        }
    }
    @Test fun exposureLabelHasSecondsAndIso() {
        assertEquals("ISO 100 · 1/60초",Shutter(100,16_666_666).label)
        assertEquals("ISO 100 · 1/1000초",Shutter(100,1_000_000).label)
    }
}
