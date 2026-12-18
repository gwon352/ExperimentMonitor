package com.example.experimentmonitor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CaptureFlowTest {
    @Test fun intervalIsMeasuredFromTheEndOfAutoCapture() {
        for (min in listOf(1, 30, 60)) {
            val interval = min * 60_000L
            assertEquals(4532L + interval, CaptureReason.AUTO.deadlineAfter(0L, true, 4532L, interval))
        }
    }

    @Test fun liveAndLocalComparisonDoNotResetTheRegularTimer() {
        for (reason in listOf(CaptureReason.LIVE, CaptureReason.MANUAL, CaptureReason.COMPARE, CaptureReason.SETUP)) {
            assertEquals(67000L, reason.deadlineAfter(67000L, true, 52000L, 60000L))
        }
    }

    @Test fun stopDuringExposureDoesNotRestartTheSchedule() {
        assertEquals(0L, CaptureReason.AUTO.deadlineAfter(0L, false, 22000L, 60000L))
        assertEquals(0L, CaptureReason.LIVE.deadlineAfter(0L, false, 25000L, 60000L))
    }

    @Test fun exposureRestoresAnInitiallyNonzeroSetting() = runBlocking {
        val log = mutableListOf<Int>()
        val photos = mutableListOf<Int>()
        val seq = ExposureSequence()
        assertTrue(seq.run(2, listOf(-1, -4), { true }, { log += it; true }) { photos += it })
        assertEquals(listOf(-1, -4, 2), log)
        assertEquals(listOf(-1, -4), photos)
        seq.recover { fail("Nothing to restore"); false }
    }

    @Test fun noCompensationMeansNoExtraShutterOrReset() = runBlocking {
        val seq = ExposureSequence()
        assertTrue(seq.run(0, emptyList(), { true }, { fail(); false }) { fail() })
    }

    @Test fun failureOfFirstOptionalJpegDoesNotLoseTheSecond() = runBlocking {
        val seq = ExposureSequence()
        val photos = mutableListOf<Int>()
        val evs = mutableListOf<Int>()
        assertTrue(seq.run(0, listOf(-2, -4), { true }, { evs += it; true }) {
            if (it == -2) throw IOException("Simulated JPEG error")
            photos += it
        })
        assertEquals(listOf(-4), photos)
        assertEquals(listOf(-2, -4, 0), evs)
    }

    @Test fun failedExposureAdjustmentSkipsThatShutter() = runBlocking {
        val seq = ExposureSequence()
        val taken = mutableListOf<Int>()
        assertTrue(seq.run(0, listOf(-1,-2), { true }, { it != -1 }) { taken += it })
        assertEquals(listOf(-2), taken)
    }

    @Test fun rotationStopsExposureSequenceAndRestoresEv() = runBlocking {
        val seq = ExposureSequence()
        val evs = mutableListOf<Int>()
        var fixed = true
        assertTrue(seq.run(0, listOf(-3, -6), { fixed }, { evs += it; true }) { fixed = false })
        assertEquals(listOf(-3,0), evs)
    }

    @Test fun cancellationStillRestoresCamera() = runBlocking {
        val evs = mutableListOf<Int>()
        val start = CompletableDeferred<Unit>()
        val job = launch {
            ExposureSequence().run(0, listOf(-3,-6), { true }, {
                check(currentCoroutineContext().isActive)
                evs += it
                true
            }) {
                start.complete(Unit)
                awaitCancellation()
            }
        }
        start.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(listOf(-3,0), evs)
    }

    @Test fun secondResetIsTriedIfFirstResetFails() = runBlocking {
        val seq = ExposureSequence()
        var resets = 0
        assertTrue(seq.run(0, listOf(-1), { true }, { it != 0 || ++resets == 2 }) {})
        assertEquals(2, resets)
    }

    @Test fun failureToRestoreIsCarriedOverToTheNextShot() = runBlocking {
        val seq = ExposureSequence()
        assertFalse(seq.run(1, listOf(-1), { true }, { it != 1 }) {})
        try {
            seq.recover { false }
            fail("Must not use a new baseline after failed restore")
        } catch (_: IOException) {}
        var reset: Int? = null
        seq.recover { reset = it; true }
        assertEquals(1, reset)
        seq.recover { fail(); false }
    }
}
