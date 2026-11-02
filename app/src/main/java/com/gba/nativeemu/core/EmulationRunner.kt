package com.gba.nativeemu.core

import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.locks.LockSupport

class EmulationRunner(
    private val keys: () -> Int,
    private val statistics: (String) -> Unit,
    private val failure: (String) -> Unit,
    private val requestFrame: () -> Unit = {}
) : AutoCloseable {
    companion object {
        @Volatile private var current: EmulationRunner? = null
        fun stopCurrent() {
            val runner = current ?: return
            runner.close()
            runner.worker.join(5000)
            check(!runner.worker.isAlive) { "Luồng giả lập cũ chưa dừng" }
            if (current === runner) current = null
        }
    }
    @Volatile private var active = false
    @Volatile private var closed = false
    private val frameGate = Any()
    @Volatile private var timingRevision = 0L
    @Volatile var speed = 1f
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Thread({ run() }, "GameBoy-emulation")
    init { current = this; worker.start() }

    fun resume() { synchronized(frameGate) { if (!closed) active = true }; LockSupport.unpark(worker) }
    // Wait for an in-flight batch before allowing a save/load operation.
    fun pause() { synchronized(frameGate) { active = false; timingRevision++ }; LockSupport.unpark(worker) }

    private fun run() {
        val framePeriod = GbaBridge.nativeFramePeriodNs()
        val clock = FrameClock(framePeriod)
        var lastSpeed = -1f
        var lastRevision = -1L
        var frames = 0L
        var measuredAt = System.nanoTime()
        var lastRenderRequest = 0L
        try {
            while (!closed) {
                if (!active) {
                    clock.reset(); frames = 0; measuredAt = System.nanoTime()
                    LockSupport.park()
                    continue
                }
                val target = speed
                val revision = timingRevision
                if (revision != lastRevision) {
                    clock.reset(); frames = 0; measuredAt = System.nanoTime(); lastRevision = revision
                }
                if (target != lastSpeed) {
                    GbaBridge.nativeSetFastForward(target)
                    lastSpeed = target; clock.reset(); frames = 0; measuredAt = System.nanoTime()
                }
                val now = System.nanoTime()
                val due = clock.due(now, target)
                if (due > 0) {
                    val done = synchronized(frameGate) {
                        if (active && !closed) GbaBridge.nativeRunFrames(keys(), due, 4_000_000) else 0
                    }
                    clock.completed(done); frames += done
                    if (done > 0 && now - lastRenderRequest >= 16_000_000L) {
                        requestFrame(); lastRenderRequest = now
                    }
                }
                if (closed) break
                val measuredNow = System.nanoTime()
                if (measuredNow - measuredAt >= 1_000_000_000L) {
                    val actual = frames * framePeriod / (measuredNow - measuredAt)
                    val label = if (target == 0f) "MAX" else String.format(Locale.US, "%.1fx", target)
                    val message = String.format(Locale.US, "%s · thực tế %.2fx", label, actual)
                    handler.post { if (!closed) statistics(message) }
                    frames = 0; measuredAt = measuredNow
                }
                LockSupport.parkNanos((clock.sleepNs(target) - (System.nanoTime() - now)).coerceAtLeast(100_000))
            }
        } catch (e: Exception) {
            handler.post { if (!closed) failure(e.message ?: "Lỗi giả lập") }
        }
    }

    override fun close() {
        closed = true; active = false; LockSupport.unpark(worker)
        worker.join(250)
    }
}
