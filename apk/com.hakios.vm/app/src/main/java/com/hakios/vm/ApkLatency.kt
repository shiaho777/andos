package com.hakios.vm

import android.os.Trace
import android.util.Log

internal object ApkLatency {
    fun record(event: String) = Log.i("HakiOSLatency", "lat: $event")
}

internal class ApkFrameTrace {
    private data class Pending(val number: Long, val eglFrame: Long, val submitted: Long)

    private val pending = ArrayDeque<Pending>()
    private val timestamps = LongArray(2)
    private var capabilities = -1
    private var frameNumber = 0L

    @Volatile
    var needsPoll = false
        private set

    fun resetSurface() {
        pending.clear()
        needsPoll = false
        capabilities = -1
    }

    fun drawn(guestFrame: Long, began: Long, ended: Long) {
        if (capabilities < 0) {
            capabilities = enableTimestamps()
            ApkLatency.record("egl $capabilities")
        }
        val number = ++frameNumber
        ApkLatency.record("frame $number $guestFrame $began $ended")
        Trace.setCounter("HakiOS guest frame", guestFrame)
        if (capabilities == 0) return
        val eglFrame = nextFrameId()
        if (eglFrame < 0) return
        if (pending.size >= 120) pending.removeFirst()
        pending.addLast(Pending(number, eglFrame, ended))
        needsPoll = true
    }

    fun poll() {
        val now = System.nanoTime()
        while (pending.isNotEmpty()) {
            val frame = pending.first()
            if (readTimestamps(frame.eglFrame, capabilities, timestamps) && -2L !in timestamps) {
                ApkLatency.record("present ${frame.number} ${timestamps[0]} ${timestamps[1]}")
            } else if (now - frame.submitted < 1_000_000_000L) {
                break
            }
            pending.removeFirst()
        }
        needsPoll = pending.isNotEmpty()
    }

    private external fun enableTimestamps(): Int
    private external fun nextFrameId(): Long
    private external fun readTimestamps(frame: Long, capabilities: Int, timestamps: LongArray): Boolean
}
