package com.hakios.vm

import android.annotation.TargetApi
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.opengl.EGL14
import android.opengl.EGL15
import android.opengl.EGLExt
import android.opengl.GLES30
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.SurfaceControl

@TargetApi(33)
internal class DirectScanout private constructor(
    private var parent: SurfaceControl,
    private val layer: SurfaceControl,
    private val gpu: GuestGpu,
    private val handle: Long
) : AutoCloseable {
    private val buffers = arrayOfNulls<HardwareBuffer>(2 * POOL_SIZE)
    private val releases = arrayOfNulls<SyncFence>(buffers.size)
    private val submitted = BooleanArray(buffers.size)
    private val transaction = SurfaceControl.Transaction()
    private val fenceAttributes = longArrayOf(EGL14.EGL_NONE.toLong())
    private val onRelease = Array(buffers.size) { slot -> java.util.function.Consumer<SyncFence> { released(slot, it) } }
    private var closed = false
    private var overlay: SurfaceControl? = null
    private var overlaySlot = -1
    private val crop = Rect()
    private val placement = Rect()
    private var visible = -1
    private var submittedFrame = -1L
    private val source = Rect()
    private val destination = Rect()
    private val damage = Region()
    private val rectangles = IntArray(44 * 4)

    @Synchronized
    private fun released(slot: Int, fence: SyncFence) {
        if (closed) fence.close() else releases[slot] = fence
    }

    @Synchronized
    fun recycle() {
        for (i in releases.indices) {
            if (i == visible || i == overlaySlot) continue
            val fence = releases[i] ?: continue
            if (fence.signalTime == SyncFence.SIGNAL_TIME_PENDING) continue
            fence.close()
            releases[i] = null
            submitted[i] = false
            gpu.setOutputSubmitted(handle, i, false)
        }
    }

    private fun removeOverlay(t: SurfaceControl.Transaction) {
        if (overlaySlot >= 0) overlay?.let { t.setVisibility(it, false).setBuffer(it, null) }
    }

    fun hide() {
        if (visible < 0) return
        SurfaceControl.Transaction().use {
            removeOverlay(it)
            it.setVisibility(layer, false).setBuffer(layer, null).apply()
        }
        visible = -1
        overlaySlot = -1
    }

    fun reparent(parent: SurfaceControl) {
        check(parent.isValid)
        SurfaceControl.Transaction().use { t ->
            overlay?.let { t.reparent(it, parent) }
            t.reparent(layer, parent).apply()
        }
        this.parent = parent
    }

    private fun acquireFence(): SyncFence {
        val display = EGL14.eglGetCurrentDisplay()
        val sync = EGL15.eglCreateSync(display, EGLExt.EGL_SYNC_NATIVE_FENCE_ANDROID,
            fenceAttributes, 0)
        check(sync != null && sync != EGL15.EGL_NO_SYNC) { "Unable to create the scanout fence" }
        return try {
            GLES30.glFlush()
            EGLExt.eglDupNativeFenceFDANDROID(display, sync)
        } finally {
            EGL15.eglDestroySync(display, sync)
        }
    }

    fun presentSplit(plan: IntArray, bounds: Rect, frame: Long): Boolean {
        val base = plan[0]
        val top = plan[1]
        val background = buffers[base] ?: return false
        val foreground = buffers[top] ?: return false
        if (background.width != bounds.width() || background.height != bounds.height() ||
            (visible != base && submitted[base]) || (overlaySlot != top && submitted[top])) return false
        val window = overlay ?: buildLayer(parent, foreground.width, foreground.height,
            "HakiOS GPU window")?.also { overlay = it } ?: return false
        val sx = plan[2]
        val sy = plan[3]
        val w = plan[4]
        val h = plan[5]
        val x = bounds.left + plan[6]
        val y = bounds.top + plan[7]
        val baseChanged = visible != base
        val topChanged = overlaySlot != top
        val moved = placement.left != x || placement.top != y || placement.width() != w || placement.height() != h
        val cropped = crop.left != sx || crop.top != sy || crop.width() != w || crop.height() != h
        if (baseChanged || topChanged || destination != bounds || moved || cropped) {
            val began = if (BuildConfig.APK_LATENCY) System.nanoTime() else 0L
            val fence = if (baseChanged || topChanged) acquireFence() else null
            fence.use {
                if (it != null && !it.isValid) return false
                if (baseChanged) {
                    transaction.setBuffer(layer, background, it, onRelease[base]).setDamageRegion(layer, null)
                }
                if (topChanged) {
                    transaction.setBuffer(window, foreground, it, onRelease[top]).setDamageRegion(window, null)
                }
                if (baseChanged || destination != bounds) {
                    source.set(0, 0, background.width, background.height)
                    transaction.setGeometry(layer, source, bounds, android.view.Surface.ROTATION_0)
                }
                if (visible < 0) transaction.setLayer(layer, 1).setVisibility(layer, true)
                if (overlaySlot < 0) transaction.setLayer(window, 2).setVisibility(window, true)
                if (topChanged || moved || cropped) {
                    crop.set(sx, sy, sx + w, sy + h)
                    placement.set(x, y, x + w, y + h)
                    transaction.setGeometry(window, crop, placement, android.view.Surface.ROTATION_0)
                }
                if (BuildConfig.APK_LATENCY && Build.VERSION.SDK_INT >= 35) DirectFrameTrace.track(transaction, frame, began)
                transaction.apply()
            }
            if (baseChanged) {
                submitted[base] = true
                gpu.setOutputSubmitted(handle, base, true)
            }
            if (topChanged) {
                submitted[top] = true
                gpu.setOutputSubmitted(handle, top, true)
            }
            destination.set(bounds)
            visible = base
            overlaySlot = top
            if (BuildConfig.APK_LATENCY) ApkLatency.record("split_frame $frame ${if (baseChanged || topChanged) 1 else 0}")
        }
        submittedFrame = frame
        return true
    }

    fun present(texture: Int, bounds: Rect, frame: Long): Boolean {
        val began = if (BuildConfig.APK_LATENCY) System.nanoTime() else 0L
        val slot = gpu.outputSlot(handle, texture)
        if (slot < 0) return false
        val buffer = buffers[slot] ?: return false
        val width = buffer.width
        val height = buffer.height
        val geometryChanged = visible < 0 || source.width() != width || source.height() != height || destination != bounds
        if (visible == slot) {
            if (geometryChanged || overlaySlot >= 0) SurfaceControl.Transaction().use {
                removeOverlay(it)
                it.setGeometry(layer, source, bounds, android.view.Surface.ROTATION_0).apply()
                destination.set(bounds)
                overlaySlot = -1
            }
            if (BuildConfig.APK_LATENCY && frame != submittedFrame) ApkLatency.record("direct_repeat $frame $submittedFrame")
            return true
        }
        if (submitted[slot]) return false
        val count = if (!geometryChanged && slot >= POOL_SIZE && visible >= POOL_SIZE)
            gpu.outputDamage(handle, slot, visible, submittedFrame, rectangles) else -1
        if (count == 0) {
            if (BuildConfig.APK_LATENCY) ApkLatency.record("direct_repeat $frame $submittedFrame")
            return true
        }
        var pixels = width * height
        if (count > 0) {
            damage.setEmpty()
            pixels = 0
            for (i in 0 until count) {
                val k = i * 4
                damage.op(rectangles[k], rectangles[k + 1], rectangles[k + 2], rectangles[k + 3], Region.Op.UNION)
                if (BuildConfig.APK_LATENCY) pixels += (rectangles[k + 2] - rectangles[k]) * (rectangles[k + 3] - rectangles[k + 1])
            }
        }
        acquireFence().use {
            check(it.isValid) { "Unable to export the scanout fence" }
            val exported = if (BuildConfig.APK_LATENCY) System.nanoTime() else 0L
            val traceFence = BuildConfig.APK_LATENCY && Build.VERSION.SDK_INT >= 35
            val alreadySignaled = traceFence && it.await(java.time.Duration.ZERO)
            val polled = if (traceFence) System.nanoTime() else 0L
            submitted[slot] = true
            gpu.setOutputSubmitted(handle, slot, true)
            if (geometryChanged) {
                source.set(0, 0, width, height)
                transaction.setGeometry(layer, source, bounds, android.view.Surface.ROTATION_0)
            }
            if (visible < 0) transaction.setLayer(layer, 1).setVisibility(layer, true)
            removeOverlay(transaction)
            transaction.setBuffer(layer, buffer, it, onRelease[slot])
            transaction.setDamageRegion(layer, if (count > 0) damage else null)
            if (BuildConfig.APK_LATENCY && Build.VERSION.SDK_INT >= 35) DirectFrameTrace.track(transaction, frame, began)
            val applying = if (BuildConfig.APK_LATENCY) System.nanoTime() else 0L
            transaction.apply()
            if (BuildConfig.APK_LATENCY) {
                ApkLatency.record("direct_frame $frame $began ${System.nanoTime()}")
                ApkLatency.record("surface_damage $frame $began $pixels ${width * height}")
                if (Build.VERSION.SDK_INT >= 35) {
                    ApkLatency.record("direct_fence_poll $frame $began $polled ${if (alreadySignaled) 1 else 0}")
                    DirectFrameTrace.acquire(it, frame, began, exported, applying)
                }
            }
        }
        destination.set(bounds)
        visible = slot
        overlaySlot = -1
        submittedFrame = frame
        return true
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            releases.forEach { it?.close() }
        }
        gpu.setOutputPoolEnabled(handle, false, false)
        gpu.setOutputPoolEnabled(handle, true, false)
        try {
            SurfaceControl.Transaction().use { t ->
                overlay?.let { t.setBuffer(it, null).reparent(it, null) }
                t.setBuffer(layer, null).reparent(layer, null).apply()
            }
        } catch (failure: RuntimeException) {
            Log.w("HakiOS", "Direct scanout layer already detached", failure)
        } finally {
            transaction.close()
            overlay?.release()
            layer.release()
            buffers.forEach { it?.close() }
        }
    }

    fun allocate(composed: Boolean, width: Int, height: Int): Boolean {
        val first = if (composed) POOL_SIZE else 0
        val existing = buffers[first]
        if (existing != null) return existing.width == width && existing.height == height
        val usage = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
            HardwareBuffer.USAGE_COMPOSER_OVERLAY
        try {
            if (!HardwareBuffer.isSupported(width, height, HardwareBuffer.RGBA_8888, 1, usage)) return false
            for (slot in first until first + POOL_SIZE) {
                val buffer = HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888, 1, usage)
                buffers[slot] = buffer
                check(gpu.importOutput(handle, slot, buffer)) { "Hardware buffer import failed" }
            }
            gpu.setOutputPoolEnabled(handle, composed, true)
            return true
        } catch (failure: RuntimeException) {
            gpu.setOutputPoolEnabled(handle, composed, false)
            for (slot in first until first + POOL_SIZE) {
                buffers[slot]?.close()
                buffers[slot] = null
            }
            Log.w("HakiOS", "Scanout buffers unavailable", failure)
            return false
        }
    }

    companion object {
        private const val POOL_SIZE = 3

        private fun buildLayer(parent: SurfaceControl, width: Int, height: Int, name: String): SurfaceControl? =
            try {
                SurfaceControl.Builder().setName(name).setParent(parent).setHidden(true)
                    .setBufferSize(width, height).setFormat(PixelFormat.RGBA_8888).setOpaque(true).build()
            } catch (failure: RuntimeException) {
                Log.w("HakiOS", "Direct scanout layer unavailable", failure)
                null
            }

        @JvmOverloads
        fun create(parent: SurfaceControl, width: Int, height: Int, gpu: GuestGpu, handle: Long,
                   composed: Boolean = false): DirectScanout? {
            val extensions = EGL14.eglQueryString(EGL14.eglGetCurrentDisplay(), EGL14.EGL_EXTENSIONS).orEmpty().split(' ')
            if ("EGL_ANDROID_native_fence_sync" !in extensions || !parent.isValid) return null
            val layer = buildLayer(parent, width, height, "HakiOS GPU") ?: return null
            val output = DirectScanout(parent, layer, gpu, handle)
            if (output.allocate(composed, width, height)) return output
            output.close()
            return null
        }
    }
}

@TargetApi(35)
private object DirectFrameTrace {
    private val handler = Handler(Looper.getMainLooper())
    private val presentHandler = Handler(HandlerThread("HakiOS-frame-trace").apply { start() }.looper)
    private val executor = java.util.concurrent.Executor { presentHandler.post(it) }

    fun track(transaction: SurfaceControl.Transaction, frame: Long, began: Long) {
        transaction.addTransactionCompletedListener(executor) { stats ->
            val latched = stats.latchTimeNanos
            readFence(stats.presentFence, began, presentHandler) { ApkLatency.record("direct_present $frame $began $latched $it") }
        }
    }

    fun acquire(fence: SyncFence, frame: Long, began: Long, exported: Long, applying: Long) {
        val copy = SyncFence(fence)
        val posted = handler.post {
            readFence(copy, began, handler) { ApkLatency.record("direct_acquire $frame $began $exported $applying $it") }
        }
        if (!posted) copy.close()
    }

    private fun readFence(fence: SyncFence, began: Long, handler: Handler, complete: (Long) -> Unit) {
        val signal = fence.signalTime
        if (signal == SyncFence.SIGNAL_TIME_PENDING && System.nanoTime() - began < 1_000_000_000L) {
            if (handler.postDelayed({ readFence(fence, began, handler, complete) }, 16)) return
        }
        fence.close()
        val shown = if (signal > 0 && signal != SyncFence.SIGNAL_TIME_PENDING) signal else -1L
        complete(shown)
    }
}
