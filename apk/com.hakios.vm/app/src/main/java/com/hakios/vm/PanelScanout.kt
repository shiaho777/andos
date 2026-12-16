package com.hakios.vm

import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.view.Choreographer
import android.widget.ImageView

internal class PanelScanout(
    mode: RenderMode,
    private val frame: SharedScanout,
    private val display: ImageView,
    private val onReady: (String?) -> Unit
) : Choreographer.FrameCallback, DisplayManager.DisplayListener {
    private val cadence = PanelCadence(mode)
    private val screens = if (mode == RenderMode.METAL && frame.drawRing != null)
        display.context.getSystemService(DisplayManager::class.java) else null
    private val clock = Choreographer.getInstance()
    private val buffers = arrayOfNulls<Bitmap>(2)
    private var destination = 0
    private var sequence = 0
    private var active = false

    fun resume() {
        if (active) return
        active = true
        cadence.reset()
        screens?.let {
            it.registerDisplayListener(this, null)
            display.display?.let { screen -> frame.updateRefreshRate(screen.refreshRate) }
        }
        clock.postFrameCallback(this)
    }

    fun pause() {
        if (!active) return
        active = false
        screens?.unregisterDisplayListener(this)
        clock.removeFrameCallback(this)
    }

    override fun onDisplayAdded(displayId: Int) {}
    override fun onDisplayRemoved(displayId: Int) {}

    override fun onDisplayChanged(displayId: Int) {
        if (!active) return
        val screen = display.display ?: return
        if (screen.displayId == displayId) frame.updateRefreshRate(screen.refreshRate)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!active) return
        clock.postFrameCallback(this)
        if (!cadence.due(frameTimeNanos)) return
        try {
            present()
        } catch (error: Throwable) {
            if (error !is RuntimeException && error !is OutOfMemoryError && error !is LinkageError) throw error
            pause()
            onReady(error.message ?: error.javaClass.simpleName)
        }
    }

    private fun present() {
        val next = frame.sequence()
        if (next == 0 || next and 1 != 0 || next == sequence) return
        val bitmap = buffers[destination] ?: Bitmap.createBitmap(frame.width, frame.height,
            Bitmap.Config.ARGB_8888).also { buffers[destination] = it }
        if (!frame.copyPanel(bitmap, next)) {
            check(next != frame.sequence()) { "无法读取共享帧缓冲" }
            return
        }
        display.setImageBitmap(bitmap)
        destination = 1 - destination
        val first = sequence == 0
        sequence = next
        if (first) onReady(null)
    }
}

internal class PanelCadence(mode: RenderMode) {
    private val period = when (mode) {
        RenderMode.METAL -> 0L
        RenderMode.SOFTWARE -> 1_000_000_000L / RenderMode.SOFTWARE_HZ
        RenderMode.GPU -> error("GPU uses GpuScanoutView")
    }
    private var nextCopy = 0L

    fun reset() {
        nextCopy = 0L
    }

    fun due(now: Long): Boolean {
        if (period == 0L) return true
        if (now < nextCopy) return false
        nextCopy = if (nextCopy == 0L || now - nextCopy >= period) now + period else nextCopy + period
        return true
    }
}
