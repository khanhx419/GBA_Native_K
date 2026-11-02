package com.gba.nativeemu.core

/** Emulation time is independent of the number of display callbacks. */
class FrameClock(private val periodNs: Double) {
    private var previous = 0L
    private var pending = 0.0
    private var lastSpeed = -1f

    fun reset() { previous = 0; pending = 0.0; lastSpeed = -1f }

    fun due(now: Long, speed: Float): Int {
        require(speed.isFinite() && speed >= 0)
        if (previous == 0L || speed != lastSpeed) {
            previous = now; pending = 0.0; lastSpeed = speed
            return if (speed == 0f) 64 else 0
        }
        val elapsed = (now - previous).coerceIn(0, 100_000_000)
        previous = now
        if (speed == 0f) return 64
        pending = (pending + elapsed * speed).coerceAtMost(periodNs * 64)
        return (pending / periodNs).toInt().coerceIn(0, 64)
    }

    fun sleepNs(speed: Float): Long = if (speed == 0f) 250_000 else
        ((periodNs - pending).coerceAtLeast(0.0) / speed).toLong().coerceIn(100_000, 10_000_000)

    fun completed(frames: Int) { pending = (pending - frames * periodNs).coerceAtLeast(0.0) }
}
