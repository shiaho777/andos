package com.hakios.vm

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import kotlin.math.abs

private class Playback(private val dual: Boolean, private val linear: Boolean) {
    private val frames = if (dual) intArrayOf(0, 0, 1, 1, 2, 2, 3, 3, 3, 4, 5) else intArrayOf(0, 1, 1, 2, 2, 3, 4, 5)
    private val secondary = intArrayOf(0, 1, 1, 1, 1, 2, 2, 2)
    private var preview: Bitmap? = null
    private var step = 0
    private val panel = Bitmap.createBitmap(563, 1218, Bitmap.Config.ARGB_8888)
    private val row = IntArray(panel.width)

    private fun pixel(frame: Int, x: Int, y: Int, bt709: Boolean): Int {
        fun code(u: Int, v: Int, plane: Int): Int {
            val block = (v / 16) * 11 + u / 16
            var update = frame
            while (update > 0 && (update * 13 + 3) % 66 != block) update--
            return 24 + (block * (17 + plane * 6) + plane * 63 + update * 110) % 195
        }
        fun chroma(plane: Int): Double {
            val u = (x + if (x % 2 == 0) -2 else 2).coerceIn(0, 175)
            val v = (y + if (y % 2 == 0) -2 else 2).coerceIn(0, 95)
            val sample = (9 * code(x, y, plane) + 3 * code(u, y, plane) +
                3 * code(x, v, plane) + code(u, v, plane) + 8) / 16
            return (sample - 128) / 224.0
        }
        return videoRgb((code(x, y, 0) - 16) / 219.0, chroma(1), chroma(2),
            if (bt709) 0.2126 else 0.299, if (bt709) 0.0722 else 0.114)
    }

    private fun image(frame: Int, width: Int, height: Int, bt709: Boolean): VideoImage {
        val pixels = Array(96) { y -> IntArray(176) { x -> pixel(frame, x, y, bt709) } }
        return VideoImage(pixels, width, height, linear)
    }

    private fun inset(): Rect = when (step) {
        in 0..2 -> Rect(140, 304, 422, 913)
        in 3..4 -> Rect(-140, 913, 140, 1522)
        in 5..6 -> Rect(0, 0, panel.width, panel.height)
        7 -> Rect(281, 0, panel.width, 406)
        else -> Rect()
    }

    private fun overlay(base: Int, x: Int, y: Int): Int {
        val band = when {
            step < 2 && x in 140 until 422 && y in 304 until 913 -> 4 * (y - 304) / 609
            step in 2..3 && y >= 913 -> 4 * (y - 913) / 305
            step >= 6 && y < 304 -> 4 * y / 304
            else -> return base
        }
        if (band == 1) return base
        if (band == 2) {
            fun mix(shift: Int) = ((((base shr shift) and 255) * 127 + 127) / 255) shl shift
            return (mix(16) or mix(8) or mix(0)) + 128
        }
        return if (x < (if (step < 2) 281 else 282)) 0xff0000 else 0x00ff00
    }

    fun sample(scanout: SharedScanout) {
        val sequence = scanout.sequence()
        val expected = 6 + step * 2
        if (sequence < expected || sequence % 2 != 0) return
        check(step < frames.size && sequence == expected) { "视频提交序号应为 $expected，实际为 $sequence。" }
        check(scanout.copyPanel(panel, expected)) { "读取视频画面时提交序号发生变化。" }
        val frame = frames[step]
        val base = image(frame, panel.width, panel.height, !dual)
        val rect = inset()
        val peer = if (dual && step < secondary.size) image(secondary[step], rect.width(), rect.height(), true) else null
        var peak = 0
        for (y in 0 until panel.height) {
            panel.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                val color = when {
                    !dual -> overlay(base.expected(x, y), x, y)
                    peer != null && rect.contains(x, y) -> peer.expected(x - rect.left, y - rect.top)
                    else -> base.expected(x, y)
                }
                val actual = row[x]
                for (shift in 0..16 step 8) {
                    peak = maxOf(peak, abs((color shr shift and 255) - (actual shr shift and 255)))
                }
                check(peak <= (if (linear) 2 else 1) && actual ushr 24 == 255) {
                    "视频提交 $sequence ($x,$y) 预期 ${color.toString(16)}，实际 ${actual.toUInt().toString(16)}。"
                }
            }
        }
        Log.i("HakiOSMetal", "Verified playback sequence=$sequence frame=$frame pixels=${panel.width * panel.height} maxError=$peak")
        if (dual && step == 1) preview = panel.copy(Bitmap.Config.ARGB_8888, false)
        ++step
    }

    fun finish(scanout: SharedScanout): Bitmap {
        check(step == frames.size && scanout.sequence() == 4 + 2 * frames.size) { "视频播放只验证了 $step 次提交。" }
        return if (dual) checkNotNull(preview) else panel
    }
}

internal fun Instrumentation.verifyMetalPlayback(dual: Boolean = false) {
    verifyVideoAssets()
    if (dual) {
        for (filter in 0..1) checkPlayback("video-dual-$filter", true, filter == 1)
    } else {
        checkPlayback("video-play", false, false)
    }
}

private fun Instrumentation.checkPlayback(name: String, dual: Boolean, linear: Boolean) {
    val playback = Playback(dual, linear)
    context.assets.open("$name.bin").use { image ->
        val test = QemuLauncher.MetalGuestTest(image, capture = playback::finish, sample = playback::sample, dualPlayback = dual)
        QemuLauncher(targetContext).verifyMetalGuest(test) { bitmap ->
            targetContext.cacheDir.resolve("$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }
}
