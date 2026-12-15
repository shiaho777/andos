package com.hakios.vm

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import android.widget.ImageView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

internal fun Instrumentation.verifyMetalBoard() {
    val intent = Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val activity = startActivitySync(intent) as MainActivity
    val launcher = QemuLauncher(targetContext)
    val capture = targetContext.cacheDir.resolve("springboard.png")
    capture.delete()
    val ready = AtomicBoolean()
    var output: SoftwareScanout? = null
    var snapshot: Bitmap? = null
    var frames = 0
    val timeout = thread {
        try {
            Thread.sleep(900_000)
            launcher.stop()
        } catch (_: InterruptedException) {
            return@thread
        }
    }
    try {
        val result = launcher.testMetalBoard({ status ->
            Log.i("HakiOSMetal", status.text)
            if (status.phase == SessionPhase.READY) ready.set(true)
        }) { frame ->
            runOnMainSync {
                output?.pause()
                if (frame == null) return@runOnMainSync
                val view = object : ImageView(activity) {
                    override fun setImageBitmap(bitmap: Bitmap?) {
                        super.setImageBitmap(bitmap)
                        if (bitmap == null || snapshot != null) return
                        frames++
                        if (!ready.get() || frames < 3 || !hasIcons(bitmap)) return
                        snapshot = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                        launcher.closeAfterSave()
                    }
                }
                activity.setContentView(view)
                output = SoftwareScanout(frame, view, launcher::setScanout).also { it.resume() }
            }
        }
        runOnMainSync { output?.pause() }
        val image = checkNotNull(snapshot) { result }
        capture.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        Log.i("HakiOSMetal", "SpringBoard ${image.width}x${image.height}, $frames frames, $result")
        check(result == "已保存 iOS 数据") { result }
    } finally {
        timeout.interrupt()
        runOnMainSync {
            output?.pause()
            activity.finish()
        }
    }
}

private fun hasIcons(bitmap: Bitmap): Boolean {
    val colors = mutableSetOf<Int>()
    var colored = 0
    for (y in 0 until bitmap.height step 6) {
        for (x in 0 until bitmap.width step 6) {
            val pixel = bitmap.getPixel(x, y)
            val green = Color.green(pixel)
            if (abs(Color.red(pixel) - green) + abs(green - Color.blue(pixel)) > 24) {
                colored++
                colors.add(pixel)
            }
        }
    }
    return colored * 36 > bitmap.width * bitmap.height / 30 && colors.size > 128
}
