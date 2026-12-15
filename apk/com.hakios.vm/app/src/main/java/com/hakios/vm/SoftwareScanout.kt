package com.hakios.vm

import android.graphics.Bitmap
import android.view.Choreographer
import android.widget.ImageView

internal class SoftwareScanout(
    private val frame: SharedScanout,
    private val display: ImageView,
    private val onReady: (String?) -> Unit
) : Choreographer.FrameCallback {
    private val clock = Choreographer.getInstance()
    private val buffers = arrayOfNulls<Bitmap>(2)
    private var destination = 0
    private var sequence = 0
    private var active = false
    private var nextCopy = 0L

    fun resume() {
        if (active) return
        active = true
        clock.postFrameCallback(this)
    }

    fun pause() {
        active = false
        clock.removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!active) return
        if (frameTimeNanos >= nextCopy) {
            nextCopy = maxOf(nextCopy, frameTimeNanos - PERIOD_NS / 2) + PERIOD_NS
            try {
                present()
            } catch (error: Throwable) {
                if (error !is RuntimeException && error !is OutOfMemoryError && error !is LinkageError) throw error
                pause()
                onReady(error.message ?: error.javaClass.simpleName)
            }
        }
        if (active) clock.postFrameCallback(this)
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

    private companion object {
        const val PERIOD_NS = 1_000_000_000L / 30
    }
}
