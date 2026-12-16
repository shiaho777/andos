package com.hakios.vm

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal class LumaCheck(private val launcher: QemuLauncher, private val cache: File, private val pause: Boolean) {
    private val handler = Handler(Looper.getMainLooper())
    private val frames = arrayOfNulls<Bitmap>(LumaEvidence.frames)
    private val serial = cache.resolve("qemu/guest.log")
    @Volatile private var count = 0
    private var scanout: SharedScanout? = null
    private val frozen = mutableListOf<Int>()

    init {
        for (index in frames.indices) cache.resolve("luma-$index.png").delete()
        for (name in listOf("host", "bridge")) cache.resolve("qemu/luma-$name.log").delete()
    }

    fun stop() = handler.removeCallbacksAndMessages(null)

    fun observe(bitmap: Bitmap, frame: SharedScanout): Boolean {
        if (bitmap.width != LumaEvidence.width || bitmap.height != LumaEvidence.height || count == frames.size) return false
        val x = LumaEvidence.center(count)
        if (!LumaEvidence.visible(count, bitmap::getPixel)) return false
        frames[count] = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        Log.i("HakiOSMetal", "Luma presented frame $count at x=$x")
        count++
        if (count == frames.size) return true
        if (pause && (count == 1 || count == 3)) {
            scanout = frame
            if (count == 1) launcher.setPaused(true) else launcher.checkpointAndPause()
        } else tapNext()
        return false
    }

    fun pauseChanged(paused: Boolean) {
        handler.post {
            if (paused) {
                val frame = checkNotNull(scanout)
                val sequence = frame.sequence()
                val start = SystemClock.elapsedRealtime()
                handler.postDelayed({
                    val ms = SystemClock.elapsedRealtime() - start
                    if (ms >= 4000 && frame.sequence() == sequence) frozen.add(count)
                    Log.i("HakiOSMetal", "Luma paused after $count frames for $ms ms, scanout $sequence -> ${frame.sequence()}")
                    launcher.setPaused(false)
                }, 4000)
            } else {
                scanout = null
                tapNext()
            }
        }
    }

    private fun tapNext() {
        val button = LumaEvidence.button(count)
        fun touch(down: Boolean) = launcher.touch(button * 32767 / LumaEvidence.width, 945 * 32767 / LumaEvidence.height, down)
        handler.postDelayed({ touch(true) }, 1500)
        handler.postDelayed({ touch(false) }, 1800)
    }

    fun waitForResult(ready: AtomicBoolean) {
        val deadline = SystemClock.elapsedRealtime() + 1_200_000
        while (SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(1000)
            if (!ready.get()) continue
            val result = serial.useLines { lines ->
                lines.firstOrNull { "reims: luma rendered" in it || "reims: luma failed" in it ||
                    "userabort: Luma[" in it || "userabort: luma-service[" in it }
            } ?: continue
            if ("reims: luma rendered" in result && count == frames.size) launcher.closeAfterSave()
            else launcher.stop()
            return
        }
        launcher.stop()
    }

    fun verify() {
        for ((index, frame) in frames.withIndex()) {
            if (frame != null) cache.resolve("luma-$index.png").outputStream().use {
                check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        check(count == frames.size) { "Luma 只显示了 $count 帧，请检查 guest.log。" }
        val guest = serial.readText()
        val bridge = cache.resolve("qemu/luma-bridge.log").readLines()
        LumaEvidence.verifyGuest(guest)
        LumaEvidence.verifySharing(bridge, cache.resolve("qemu/luma-host.log").readLines())
        if (pause) {
            check(frozen == listOf(1, 3)) { "暂停期间显示序号发生变化。" }
            LumaEvidence.verifyPauses(guest, bridge)
        }
        val pixels = IntArray(LumaEvidence.width * LumaEvidence.height)
        val previous = IntArray(pixels.size)
        fun read(index: Int, dest: IntArray) = checkNotNull(frames[index]).run {
            getPixels(dest, 0, width, 0, 0, width, height)
        }
        for (index in frames.indices) {
            read(index, pixels)
            if (index >= 3) read(index - 3, previous)
            LumaEvidence.verifyFrame(index, pixels, if (index < 3) null else previous)
        }
    }
}
