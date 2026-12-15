package com.hakios.vm

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

internal class OrbitCheck(private val launcher: QemuLauncher, private val cache: File, scheduled: Boolean) {
    enum class Step { HOME, ICON, OPEN, TOUCH, DONE }
    private val prefix = if (scheduled) "scheduled" else "orbit"
    var step = if (scheduled) Step.OPEN else Step.HOME
        private set
    private val handler = Handler(Looper.getMainLooper())
    private val pixels = IntArray(563 * 1218)
    private var waiting = false

    init {
        for (name in listOf("home", "icon", "open", "touch")) cache.resolve("$prefix-$name.png").delete()
    }

    fun stop() = handler.removeCallbacksAndMessages(null)

    private fun pointer(x: Int, y: Int, down: Boolean?, delay: Long) {
        handler.postDelayed({ launcher.touch(x * 32767 / 563, y * 32767 / 1218, down) }, delay)
    }

    private fun tap(x: Int, y: Int) {
        pointer(x, y, true, 1500)
        pointer(x, y, false, 1620)
    }

    private fun save(bitmap: Bitmap, next: Step) {
        cache.resolve("$prefix-${step.name.lowercase()}.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        Log.i("HakiOSMetal", "Orbit $step verified")
        step = next
    }

    private inline fun count(x: Int, y: Int, width: Int, height: Int, match: (Int) -> Boolean): Int {
        var hits = 0
        for (row in y until y + height step 2)
            for (column in x until x + width step 2)
                if (match(pixels[row * 563 + column])) hits++
        return hits
    }

    private fun white(c: Int) = Color.red(c) > 230 && Color.green(c) > 230 && Color.blue(c) > 230

    private fun indigo(c: Int) = Color.red(c) in 65..125 && Color.green(c) in 65..125 && Color.blue(c) > 180

    private fun teal(c: Int) = Color.red(c) < 45 && Color.green(c) in 95..140 && Color.blue(c) in 85..130

    fun inspect(bitmap: Bitmap): Boolean {
        check(bitmap.width == 563 && bitmap.height == 1218)
        if (!waiting) {
            waiting = true
            handler.postDelayed({ if (step != Step.DONE) launcher.stop() }, 180_000)
        }
        bitmap.getPixels(pixels, 0, 563, 0, 0, 563, 1218)
        when (step) {
            Step.HOME -> {
                if (count(65, 425, 48, 30, ::white) < 190 ||
                    count(439, 398, 76, 76) { Color.blue(it) > 180 && Color.red(it) < 90 } < 450) return false
                save(bitmap, Step.ICON)
                pointer(485, 790, true, 2000)
                for (i in 1..12) pointer(485 - 34 * i, 790, null, 2000L + 28 * i)
                pointer(77, 790, false, 2360)
            }
            Step.ICON -> {
                if (count(435, 537, 86, 86, ::indigo) < 900 || count(470, 571, 16, 16, ::white) < 45) return false
                save(bitmap, Step.OPEN)
                tap(478, 579)
            }
            Step.OPEN, Step.TOUCH -> {
                val background = if (step == Step.OPEN) ::indigo else ::teal
                if (count(40, 140, 480, 150, background) < 16000 ||
                    count(40, 810, 480, 150, background) < 16000 ||
                    count(90, 505, 380, 85, ::white) < 350 ||
                    count(145, 636, 270, 53, ::white) < 2200) return false
                if (step == Step.OPEN) {
                    save(bitmap, Step.TOUCH)
                    tap(281, 663)
                } else save(bitmap, Step.DONE)
            }
            Step.DONE -> Unit
        }
        return step == Step.DONE
    }
}
