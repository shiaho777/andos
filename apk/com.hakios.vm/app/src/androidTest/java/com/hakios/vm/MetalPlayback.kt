package com.hakios.vm

import android.app.Instrumentation
import android.graphics.Bitmap
import android.util.Log
import kotlin.math.abs

private class Playback {
    private val frames = intArrayOf(0, 1, 1, 2, 2, 3, 4, 5)
    private var step = 0
    private val panel = Bitmap.createBitmap(563, 1218, Bitmap.Config.ARGB_8888)
    private val row = IntArray(panel.width)

    private fun pixel(frame: Int, x: Int, y: Int): Int {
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
        return videoRgb((code(x, y, 0) - 16) / 219.0, chroma(1), chroma(2), 0.2126, 0.0722)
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
        val pixels = Array(96) { y -> IntArray(176) { x -> pixel(frame, x, y) } }
        var peak = 0
        for (y in 0 until panel.height) {
            panel.getPixels(row, 0, row.size, 0, y, row.size, 1)
            val source = pixels[y * 96 / panel.height]
            for (x in row.indices) {
                val color = overlay(source[x * 176 / panel.width], x, y)
                val actual = row[x]
                for (shift in 0..16 step 8) {
                    peak = maxOf(peak, abs((color shr shift and 255) - (actual shr shift and 255)))
                }
                check(peak <= 1 && actual ushr 24 == 255) {
                    "视频提交 $sequence ($x,$y) 预期 ${color.toString(16)}，实际 ${actual.toUInt().toString(16)}。"
                }
            }
        }
        Log.i("HakiOSMetal", "Verified playback sequence=$sequence frame=$frame pixels=${panel.width * panel.height} maxError=$peak")
        ++step
    }

    fun finish(scanout: SharedScanout): Bitmap {
        check(step == frames.size && scanout.sequence() == 20) { "视频播放只验证了 $step 次提交。" }
        return panel
    }
}

internal fun Instrumentation.verifyMetalPlayback() {
    verifyVideoAssets()
    val playback = Playback()
    context.assets.open("video-play.bin").use { image ->
        val test = QemuLauncher.MetalGuestTest(image, capture = playback::finish, sample = playback::sample)
        QemuLauncher(targetContext).verifyMetalGuest(test) { bitmap ->
            targetContext.cacheDir.resolve("video-play.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }
}
