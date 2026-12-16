package com.hakios.vm

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.widget.ImageView
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal fun Instrumentation.verifySoftwareScanout() {
    val width = 563
    val height = 1218
    val stride = (width + 8) * 4
    val size = (stride * height).toLong()
    val intent = Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val activity = startActivitySync(intent) as MainActivity
    var output: PanelScanout? = null
    try {
        SharedRam(activity.cacheDir, size, RenderMode.SOFTWARE).use { ram ->
            val memory = RandomAccessFile(activity.cacheDir.resolve(ram.filename), "rw").use {
                it.channel.map(FileChannel.MapMode.READ_WRITE, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            }
            val frame = checkNotNull(ram.map("HakiOS scanout: 40000000 $width $height $stride 0\n"))
            ram.unlink()
            val tag = width * 4
            memory.putInt(tag, 0x484b5343)
            fun draw(color: Int, sequence: Int) {
                memory.putInt(tag + 4, sequence - 1)
                val row = IntArray(width) { color and 0xffffff }
                val words = memory.asIntBuffer()
                for (y in 0 until height) {
                    words.position(y * stride / 4)
                    words.put(row)
                }
                memory.putInt(tag + 4, sequence)
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            check(!frame.copyPanel(bitmap, 0))
            draw(Color.RED, 2)
            check(frame.copyPanel(bitmap, 2))
            check(bitmap.getPixel(width - 1, height - 1) == Color.RED)
            memory.putInt(tag + 4, 3)
            check(!frame.copyPanel(bitmap, 3) && !frame.copyPanel(bitmap, 2))
            val first = CountDownLatch(1)
            val notifications = AtomicInteger()
            var failure: String? = null
            runOnMainSync {
                val view = ImageView(activity)
                activity.setContentView(view)
                output = PanelScanout(ram.mode, frame, view) {
                    failure = it
                    notifications.incrementAndGet()
                    first.countDown()
                }
                output?.resume()
            }
            check(!first.await(200, TimeUnit.MILLISECONDS))
            memory.putInt(tag + 4, 4)
            check(first.await(4, TimeUnit.SECONDS))
            check(failure == null) { failure.orEmpty() }
            fun expect(color: Int) {
                var actual = 0
                repeat(35) {
                    val shot = checkNotNull(uiAutomation.takeScreenshot())
                    actual = shot.getPixel(shot.width / 2, shot.height / 2)
                    shot.recycle()
                    if (actual == color) return
                    SystemClock.sleep(40)
                }
                error("Expected color ${color.toUInt().toString(16)}, got ${actual.toUInt().toString(16)}")
            }
            expect(Color.RED)
            draw(Color.BLUE, 6)
            expect(Color.BLUE)
            runOnMainSync { output?.pause() }
            draw(Color.GREEN, 8)
            SystemClock.sleep(150)
            expect(Color.BLUE)
            runOnMainSync { output?.resume() }
            expect(Color.GREEN)
            check(notifications.get() == 1)
            runOnMainSync { output?.pause() }
        }
        verifyPanelRefresh(activity, RenderMode.SOFTWARE)
        verifyPanelRefresh(activity, RenderMode.METAL)
    } finally {
        runOnMainSync {
            output?.pause()
            activity.finish()
        }
    }
}
