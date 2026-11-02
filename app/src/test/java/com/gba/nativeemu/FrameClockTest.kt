package com.gba.nativeemu

import com.gba.nativeemu.core.FrameClock
import org.junit.Assert.*
import org.junit.Test

class FrameClockTest {
    private val period = 1e9 * 280896 / 16777216

    @Test fun timingDoesNotDependOnDisplayRate() {
        for (speed in listOf(1f, 1.5f, 2f, 4f, 8f)) {
            for (hz in listOf(30, 60, 90, 120, 144)) {
                val clock = FrameClock(period)
                var frames = 0
                for (tick in 0..hz * 60) {
                    val due = clock.due(1 + (tick * 1e9 / hz).toLong(), speed)
                    clock.completed(due)
                    frames += due
                }
                val expected = 60e9 * speed / period
                assertTrue("$speed at $hz Hz: $frames versus $expected", kotlin.math.abs(frames - expected) < 2)
            }
        }
    }

    @Test fun resumeAndSpeedSwitchDoNotCatchUpPausedTime() {
        val clock = FrameClock(period)
        clock.due(1, 8f)
        clock.due(100_000_001, 8f)
        clock.reset()
        assertEquals(0, clock.due(60_000_000_001, 8f))
        assertEquals(0, clock.due(61_000_000_001, 1f))
    }

    @Test fun maximumModeIsBudgetedAndBacklogIsBounded() {
        val clock = FrameClock(period)
        assertEquals(64, clock.due(1, 0f))
        assertEquals(64, clock.due(2, 0f))
        assertEquals(0, clock.due(3, 8f))
        assertTrue(clock.due(900_000_000_000, 8f) <= 64)
    }
}
