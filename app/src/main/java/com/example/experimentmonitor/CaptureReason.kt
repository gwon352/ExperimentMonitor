package com.example.experimentmonitor

internal enum class CaptureReason {
    MANUAL, AUTO, LIVE, SETUP, COMPARE;

    /** Only completion of a scheduled shot advances a running timer, even after a capture error. */
    fun deadlineAfter(current: Long, running: Boolean, now: Long, interval: Long): Long =
        if (this == AUTO && running) now + interval else current
}
