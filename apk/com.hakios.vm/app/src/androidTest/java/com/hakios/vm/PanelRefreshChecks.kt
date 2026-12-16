package com.hakios.vm

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import android.view.Choreographer
import android.widget.ImageView
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun Instrumentation.verifyPanelRefresh(activity: MainActivity, mode: RenderMode) {
    val width = 563
    val height = 1218
    val stride = (width + 8) * 4
    val draw = 0x300000
    val size = draw + 0x110000L
    val refresh = draw + 0x410
    val sequence = width * 4 + 4
    val frames = 120
    SharedRam(activity.cacheDir, size, mode).use { ram ->
        val memory = RandomAccessFile(activity.cacheDir.resolve(ram.filename), "rw").use {
            it.channel.map(FileChannel.MapMode.READ_WRITE, 0, size).order(ByteOrder.LITTLE_ENDIAN)
        }
        val frame = checkNotNull(ram.map("HakiOS scanout: 40000000 $width $height $stride 40300000\n"))
        ram.unlink()
        memory.putInt(sequence - 4, 0x484b5343)
        val done = CountDownLatch(1)
        var latest = 0
        var copies = 0
        var draws = 0
        var ready = 0
        var tick = 0
        var start = 0L
        var elapsed = 0L
        var failure: String? = null
        fun color(index: Int) = 0xff000000.toInt() or (index * 0x010101)
        lateinit var panel: PanelScanout
        lateinit var producer: Choreographer.FrameCallback
        try {
            runOnMainSync {
                val view = object : ImageView(activity) {
                    private var drawn = 0
                    override fun setImageBitmap(bitmap: Bitmap?) {
                        super.setImageBitmap(bitmap)
                        if (bitmap == null) return
                        val index = minOf(tick, frames)
                        check(index > latest && tick < frames + 5)
                        check(bitmap.getPixel(width - 1, height - 1) == color(index))
                        latest = index
                        copies++
                    }

                    override fun onDraw(canvas: Canvas) {
                        super.onDraw(canvas)
                        if (drawn != copies) {
                            drawn = copies
                            draws++
                        }
                    }
                }
                activity.setContentView(view)
                val clock = Choreographer.getInstance()
                panel = PanelScanout(ram.mode, frame, view) {
                    if (it != null) {
                        failure = it
                        done.countDown()
                    } else ready++
                }
                producer = Choreographer.FrameCallback { time ->
                    tick++
                    if (tick == 1) start = time
                    if (tick <= frames) {
                        memory.putInt(sequence, tick * 2 - 1)
                        memory.putInt((height - 1) * stride + (width - 1) * 4, color(tick))
                        memory.putInt(sequence, tick * 2)
                    }
                    if (tick == frames + 1) elapsed = time - start
                    if (tick == frames + 5) memory.putInt(sequence, frames * 2 + 1)
                    if (tick < frames + 10) clock.postFrameCallback(producer) else done.countDown()
                }
                val screen = checkNotNull(view.display)
                val hz = if (mode == RenderMode.METAL) guestRefreshHz(screen.refreshRate) else 0
                panel.resume()
                check(memory.getInt(refresh) == hz)
                panel.pause()
                memory.putInt(refresh, 0)
                panel.onDisplayChanged(screen.displayId)
                check(memory.getInt(refresh) == 0)
                clock.postFrameCallback(producer)
                panel.resume()
                panel.resume()
                check(memory.getInt(refresh) == hz)
                memory.putInt(refresh, 0)
                panel.onDisplayChanged(-1)
                check(memory.getInt(refresh) == 0)
                if (mode == RenderMode.METAL) {
                    panel.onDisplayChanged(screen.displayId)
                    check(memory.getInt(refresh) == hz)
                }
            }
            check(done.await(15, TimeUnit.SECONDS))
        } finally {
            runOnMainSync {
                panel.pause()
                Choreographer.getInstance().removeFrameCallback(producer)
            }
        }
        check(failure == null) { failure.orEmpty() }
        Log.i("HakiOSReplay", "Panel $mode ticks=$frames copies=$copies draws=$draws elapsedNs=$elapsed")
        check(ready == 1 && draws in 1..copies && elapsed > 0)
        if (mode == RenderMode.METAL) check(copies == frames)
        else check(copies in 1..(elapsed / (1_000_000_000L / 30) + 1))
    }
}

internal class MetalRefreshCheck(
    private val view: ImageView,
    private val frame: SharedScanout,
    private val panel: PanelScanout,
    private val launcher: QemuLauncher
) : Runnable {
    private val ring = checkNotNull(frame.drawRing).duplicate().order(ByteOrder.LITTLE_ENDIAN)
    private val display = checkNotNull(view.display)
    private val hz = checkNotNull(guestRefreshHz(display.refreshRate))
    private val steps = listOf(hz, if (hz == 90) 60 else 90, hz)
    private var step = 0
    private val deadline = android.os.SystemClock.uptimeMillis() + 15_000L

    override fun run() {
        if (android.os.SystemClock.uptimeMillis() >= deadline) {
            launcher.stop()
            return
        }
        val target = steps[step]
        if (ring.getInt(0x410) == target && ring.getInt(0x414) == target) {
            Log.i("HakiOSMetal", "XNU applied panel refresh $target Hz")
            when (++step) {
                1 -> frame.updateRefreshRate(steps[1].toFloat())
                2 -> panel.onDisplayChanged(display.displayId)
                else -> {
                    launcher.closeAfterSave()
                    return
                }
            }
        }
        view.postDelayed(this, 50)
    }

    fun stop() {
        view.removeCallbacks(this)
    }

    fun verify() {
        check(step == steps.size) {
            "Refresh step $step failed, requested ${ring.getInt(0x410)}, applied ${ring.getInt(0x414)}"
        }
    }
}
