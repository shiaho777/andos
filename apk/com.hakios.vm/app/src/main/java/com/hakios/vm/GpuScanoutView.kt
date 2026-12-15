package com.hakios.vm

import android.content.Context
import android.hardware.display.DisplayManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.opengl.EGL14
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.Trace
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import android.view.Choreographer
import android.view.View
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

internal fun scanoutPollTimeoutMs(periodNs: Long, sinceVsyncNs: Long, recovering: Boolean): Int {
    val interval = if (recovering) periodNs / 2 else periodNs
    val remaining = if (sinceVsyncNs < 0L) interval
        else interval - (sinceVsyncNs % interval + periodNs / 2) % interval
    return ((remaining + 999_999L) / 1_000_000L).toInt()
}

internal class GpuScanoutView(context: Context, private val splitScanout: Boolean) : GLSurfaceView(context) {
    constructor(context: Context) : this(context, true)

    @Volatile private var scanout: SharedScanout? = null
    @Volatile private var presentedSequence = 0
    @Volatile private var guestPresenting = false
    private var callback: ((Boolean) -> Unit)? = null
    private val vsync = Choreographer.FrameCallback {
        watchdogVsyncNs = it
        tick()
    }
    private val display = ScanoutRenderer()
    private val ringHandler = Handler(Looper.getMainLooper())
    @Volatile private var guestDraw: GuestGpu? = null
    @Volatile private var renderingPaused = false
    private var wakeSocket: LocalSocket? = null
    private var resumeSignal: ParcelFileDescriptor? = null
    private val socketLock = Any()
    private val retryGpuEvents = Runnable {
        val frame = scanout ?: return@Runnable
        guestDraw?.let { receiveGpuEvents(frame, it) }
    }
    private var retryDelayMs = INITIAL_RETRY_MS
    @Volatile private var watchdogPeriodNs = 16_666_667L
    @Volatile private var watchdogVsyncNs = 0L
    private var watchdogModeId = -1
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (getDisplay()?.displayId == id) updateWatchdogInterval()
        }
    }
    private val queuedDrain = AtomicBoolean(false)
    private val pendingDrain = AtomicBoolean(false)
    private val presentationPending = AtomicBoolean(false)
    private val retryReadback = Runnable { guestDraw?.let { requestDrain(it, 3) } }
    private val sampleClock = object : Runnable {
        override fun run() {
            val frame = scanout ?: return
            if (renderingPaused) return
            ringHandler.postDelayed(this, frame.sampleClock(System.nanoTime()))
        }
    }

    private fun requestDrain(guest: GuestGpu, reason: Int) {
        if (guestDraw !== guest || renderingPaused) return
        if (BuildConfig.APK_LATENCY && reason != 0) ApkLatency.record("gpu_wake $reason ${System.nanoTime()}")
        pendingDrain.set(true)
        queueDrain()
    }

    private fun queueDrain() {
        if (renderingPaused || presentationPending.get()) return
        if (!queuedDrain.compareAndSet(false, true)) return
        queueEvent {
            try {
                if (renderingPaused || presentationPending.get()) return@queueEvent
                pendingDrain.set(false)
                val guest = guestDraw
                if (guest != null && EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT) {
                    display.pollTimestamps()
                    if (guest.hasWork() && display.drainGuest(guest) && !display.presentDirect()) {
                        presentationPending.set(true)
                        requestRender()
                    }
                    scheduleReadback(guest)
                }
            } finally {
                queuedDrain.set(false)
                if (pendingDrain.get()) queueDrain()
            }
        }
    }

    private fun scheduleReadback(guest: GuestGpu) {
        ringHandler.removeCallbacks(retryReadback)
        if (display.hasPendingReadback(guest)) ringHandler.postDelayed(retryReadback, 1)
    }

    private fun wakePausedReader() {
        resumeSignal?.close()
        resumeSignal = null
    }

    private fun waitForResumeOrSocket(socket: LocalSocket, event: StructPollfd): Boolean {
        val pipe = synchronized(socketLock) {
            if (wakeSocket !== socket || !renderingPaused) return false
            ParcelFileDescriptor.createPipe().also { resumeSignal = it[1] }
        }
        try {
            val resume = StructPollfd().apply { fd = pipe[0].fileDescriptor; events = OsConstants.POLLIN.toShort() }
            Os.poll(arrayOf(event, resume), -1)
            return event.revents.toInt() != 0
        } finally {
            synchronized(socketLock) {
                if (resumeSignal === pipe[1]) wakePausedReader()
            }
            pipe[0].close()
        }
    }

    private fun receiveGpuEvents(frame: SharedScanout, guest: GuestGpu) {
        if (renderingPaused) return
        val socket = synchronized(socketLock) {
            if (wakeSocket != null) return
            LocalSocket().also { wakeSocket = it }
        }
        val delay = retryDelayMs
        val started = SystemClock.uptimeMillis()
        Thread({
            var received = false
            var connected = false
            try {
                socket.connect(LocalSocketAddress(frame.gpuSocket.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                synchronized(socketLock) {
                    if (wakeSocket !== socket) return@Thread
                    frame.connectInput(socket)
                    connected = true
                }
                Log.i("HakiOS", "GPU notification socket connected")
                if (guest.hasWork()) requestDrain(guest, 0)
                val bytes = ByteArray(256)
                val input = socket.inputStream
                val poll = arrayOf(StructPollfd().apply {
                    fd = socket.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                })
                var recoveryPolls = 0
                while (guestDraw === guest) {
                    val watch = !renderingPaused
                    guest.socketChecksRing = watch
                    val ready = try {
                        if (watch) {
                            val anchor = watchdogVsyncNs
                            val sinceVsync = if (anchor == 0L) -1L else System.nanoTime() - anchor
                            val timeout = scanoutPollTimeoutMs(watchdogPeriodNs, sinceVsync, recoveryPolls > 0)
                            Os.poll(poll, timeout)
                        } else if (waitForResumeOrSocket(socket, poll[0])) 1 else continue
                    } catch (error: ErrnoException) {
                        if (error.errno == OsConstants.EINTR) continue
                        throw IOException("GPU notification poll failed", error)
                    }
                    if (ready == 0) {
                        if (pollScanout(frame, guest, 4)) recoveryPolls = 2
                        else if (recoveryPolls > 0) recoveryPolls--
                        continue
                    }
                    val count = input.read(bytes)
                    if (count <= 0) break
                    var notifications = 0
                    for (index in 0 until count) if (bytes[index] == 0x1e.toByte()) notifications++
                    if (notifications > 0) {
                        received = true
                        recoveryPolls = 0
                        if (BuildConfig.APK_LATENCY) ApkLatency.record("gpu_notify $notifications ${System.nanoTime()}")
                        requestDrain(guest, 1)
                        if (!renderingPaused && !guestPresenting && scanout === frame) pollFramebuffer(frame)
                    } else if (received) {
                        pollScanout(frame, guest, 4)
                    }
                }
            } catch (error: IOException) {
                if (guestDraw === guest && !renderingPaused && (received || delay == INITIAL_RETRY_MS))
                    Log.w("HakiOS", "GPU notification socket unavailable", error)
            } finally {
                guest.socketChecksRing = false
                synchronized(socketLock) { frame.disconnectInput(socket) }
                runCatching { socket.close() }
                ringHandler.post {
                    synchronized(socketLock) {
                        if (wakeSocket !== socket) return@post
                        wakeSocket = null
                    }
                    if (guestDraw === guest && !renderingPaused) {
                        if (connected) restartWatchdog()
                        val interval = if (received) INITIAL_RETRY_MS else delay
                        val wait = (started + interval - SystemClock.uptimeMillis()).coerceAtLeast(0L)
                        retryDelayMs = if (wait == 0L) INITIAL_RETRY_MS else minOf(interval * 2, 1000L)
                        ringHandler.postDelayed(retryGpuEvents, wait)
                    }
                }
            }
        }, "HakiOS-GPU-notify").apply {
            isDaemon = true
            start()
        }
    }

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(display)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private fun updateWatchdogInterval() {
        val screen = getDisplay() ?: return
        val hz = screen.refreshRate
        if (!hz.isFinite() || hz <= 0) return
        scanout?.updateRefreshRate(hz)
        val period = (1e9 / hz).toLong().coerceIn(2L, Int.MAX_VALUE * 1_000_000L)
        val modeId = screen.mode.modeId
        if (period == watchdogPeriodNs && modeId == watchdogModeId && watchdogVsyncNs != 0L) return
        watchdogModeId = modeId
        watchdogVsyncNs = 0L
        watchdogPeriodNs = period
        if (scanout != null && !renderingPaused) restartWatchdog()
    }

    private fun restartWatchdog() {
        if (!isAttachedToWindow) return
        val choreographer = Choreographer.getInstance()
        choreographer.removeFrameCallback(vsync)
        choreographer.postFrameCallback(vsync)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        displayManager.registerDisplayListener(displayListener, ringHandler)
        updateWatchdogInterval()
    }

    override fun onDetachedFromWindow() {
        displayManager.unregisterDisplayListener(displayListener)
        Choreographer.getInstance().removeFrameCallback(vsync)
        watchdogVsyncNs = 0L
        super.onDetachedFromWindow()
    }

    fun attach(frame: SharedScanout?, onReady: ((Boolean) -> Unit)? = null) {
        Choreographer.getInstance().removeFrameCallback(vsync)
        watchdogVsyncNs = 0L
        guestDraw = null
        ringHandler.removeCallbacks(retryGpuEvents)
        retryDelayMs = INITIAL_RETRY_MS
        synchronized(socketLock) {
            wakePausedReader()
            wakeSocket?.let { socket ->
                scanout?.disconnectInput(socket)
                wakeSocket = null
                runCatching { socket.shutdownInput() }
                runCatching { socket.close() }
            }
        }
        ringHandler.removeCallbacks(retryReadback)
        ringHandler.removeCallbacks(sampleClock)
        scanout = frame
        if (frame != null) updateWatchdogInterval()
        callback = onReady
        presentedSequence = 0
        guestPresenting = false
        val guest = frame?.drawRing?.let(::GuestGpu)
        guestDraw = guest
        if (frame != null && guest != null) {
            visibility = View.VISIBLE
            receiveGpuEvents(frame, guest)
            requestRender()
            if (BuildConfig.APK_LATENCY && !renderingPaused) ringHandler.post(sampleClock)
        } else {
            queueEvent { display.resetGuest(true) }
        }
        if (frame == null) visibility = View.INVISIBLE
        else if (!renderingPaused) restartWatchdog()
    }

    override fun onPause() {
        renderingPaused = true
        ringHandler.removeCallbacks(retryGpuEvents)
        Choreographer.getInstance().removeFrameCallback(vsync)
        watchdogVsyncNs = 0L
        ringHandler.removeCallbacks(retryReadback)
        ringHandler.removeCallbacks(sampleClock)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        guestDraw?.socketChecksRing = false
        renderingPaused = false
        updateWatchdogInterval()
        synchronized(socketLock) { wakePausedReader() }
        if (scanout != null) {
            restartWatchdog()
            requestRender()
        }
        guestDraw?.let {
            ringHandler.removeCallbacks(retryGpuEvents)
            retryDelayMs = INITIAL_RETRY_MS
            retryGpuEvents.run()
            requestDrain(it, 0)
            if (BuildConfig.APK_LATENCY) {
                ringHandler.removeCallbacks(sampleClock)
                ringHandler.post(sampleClock)
            }
        }
    }

    private fun pollFramebuffer(frame: SharedScanout) {
        val next = frame.sequence()
        if (next != 0 && next and 1 == 0 && next != presentedSequence) requestRender()
    }

    private fun pollScanout(frame: SharedScanout, guest: GuestGpu?, reason: Int): Boolean {
        if (renderingPaused || scanout !== frame) return false
        if (!guestPresenting) pollFramebuffer(frame)
        if (guest == null) return false
        if (guest.hasWork()) {
            requestDrain(guest, reason)
            return true
        }
        if (display.hasPendingTimestamps()) requestDrain(guest, 0)
        return false
    }

    private fun tick() {
        if (renderingPaused) return
        val frame = scanout ?: return
        val guest = guestDraw
        if (guest?.socketChecksRing == true) return
        pollScanout(frame, guest, 2)
        Choreographer.getInstance().postFrameCallback(vsync)
    }

    private fun report(frame: SharedScanout, success: Boolean) {
        post {
            if (scanout === frame) {
                callback?.invoke(success)
                if (!success) attach(null)
            }
        }
    }

    @android.annotation.SuppressLint("NewApi")
    private inner class ScanoutRenderer : Renderer {
        private var program = 0
        private var textures = IntArray(2)
        private var vertexArray = 0
        private var viewportWidth = 0
        private var viewportHeight = 0
        private var previous: SharedScanout? = null
        private var visibleTexture = -1
        private var windowStart = 0L
        private var changedFrames = 0
        private var guest: GuestGpu? = null
        private var guestHandle = 0L
        private var output: DirectScanout? = null
        private var triedDirect = false
        private var triedComposed = false
        private val bounds = android.graphics.Rect()
        private val splitPlan = IntArray(8)
        private var splitFrame = false
        private var guestTexture = 0
        private var guestFrameNumber = 0L
        private var swapRedBlue = -1
        private val frameTrace = if (BuildConfig.APK_LATENCY) ApkFrameTrace() else null

        fun hasPendingTimestamps() = frameTrace?.needsPoll == true
        fun pollTimestamps() = frameTrace?.poll()
        fun hasPendingReadback(source: GuestGpu) = guest === source && source.readbackPending(guestHandle)

        fun resetGuest(deleteGl: Boolean) {
            output?.close()
            output = null
            triedDirect = false
            triedComposed = false
            guest?.release(guestHandle, deleteGl)
            guest = null
            guestHandle = 0L
            splitFrame = false
            guestTexture = 0
            guestFrameNumber = 0
            guestPresenting = false
        }

        fun drainGuest(source: GuestGpu): Boolean {
            if (guest !== source || guestHandle == 0L) return false
            val began = if (BuildConfig.APK_LATENCY) System.nanoTime() else 0L
            if (BuildConfig.APK_LATENCY) Trace.beginSection("HakiOS drain GPU")
            withOutput { it.recycle() }
            val frame = previous
            val allowSplit = splitScanout && android.os.Build.VERSION.SDK_INT >= 33 && (output != null || !triedDirect) &&
                frame != null && viewportWidth > 0 && viewportHeight > 0 && run {
                updateBounds(frame)
                bounds.width() == frame.width && bounds.height() == frame.height
            }
            val result = try {
                source.drain(guestHandle, frame, if (allowSplit) splitPlan else null).also { previous?.signalCompletion() }
            } finally {
                if (BuildConfig.APK_LATENCY) Trace.endSection()
            }
            if (result == 0L) return false
            if (guestDraw === source && source.hasWork()) pendingDrain.set(true)
            splitFrame = allowSplit && splitPlan[0] >= 0
            guestTexture = result.toInt()
            guestFrameNumber = result ushr 32
            if (guestTexture == 0) guestPresenting = false
            if (android.os.Build.VERSION.SDK_INT >= 33 && (!triedDirect || !triedComposed) && holder.surface.isValid)
                prepareOutput(source, allowSplit && splitPlan[0] == SPLIT_NEEDS_POOL)
            if (BuildConfig.APK_LATENCY) ApkLatency.record("drain $guestFrameNumber $began ${System.nanoTime()}")
            return true
        }

        private fun prepareOutput(source: GuestGpu, splitPool: Boolean) {
            val composed = source.isComposedFrame(guestHandle)
            val frame = previous ?: return
            val width: Int
            val height: Int
            if (splitPool && !triedDirect) {
                triedDirect = true
                val current = output
                if (current == null) output = DirectScanout.create(surfaceControl, frame.width, frame.height, source, guestHandle)
                else current.allocate(false, frame.width, frame.height)
            }
            if (composed) {
                if (triedComposed) return
                triedComposed = true
                width = frame.width
                height = frame.height
            } else {
                if (triedDirect) return
                val size = source.directSize(guestHandle)
                if (size == 0L) return
                triedDirect = true
                width = (size ushr 32).toInt()
                height = size.toInt()
            }
            val current = output
            if (current == null) output = DirectScanout.create(surfaceControl, width, height, source, guestHandle, composed)
            else current.allocate(composed, width, height)
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val tid = Process.myTid()
            if (Process.getThreadPriority(tid) > Process.THREAD_PRIORITY_DISPLAY) {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                } catch (denied: SecurityException) {
                    Log.i("HakiOS", "System retained the GL thread priority")
                }
            }
            if (BuildConfig.APK_LATENCY) ApkLatency.record("render_nice ${Process.getThreadPriority(tid)}")
            resetGuest(false)
            previous = null
            presentedSequence = 0
            visibleTexture = -1
            windowStart = 0L
            changedFrames = 0
            program = runCatching {
                val renderer = glGetString(GL_RENDERER).orEmpty()
                check(renderer.isNotEmpty() && listOf("SwiftShader", "llvmpipe", "softpipe").none {
                    renderer.contains(it, ignoreCase = true)
                }) { "Hardware OpenGL ES required: $renderer" }
                val vertex = compile(GL_VERTEX_SHADER, VERTEX)
                val fragment = compile(GL_FRAGMENT_SHADER, FRAGMENT)
                val link = glCreateProgram()
                glAttachShader(link, vertex)
                glAttachShader(link, fragment)
                glLinkProgram(link)
                glDeleteShader(vertex)
                glDeleteShader(fragment)
                val status = IntArray(1)
                glGetProgramiv(link, GL_LINK_STATUS, status, 0)
                check(status[0] == GL_TRUE) { glGetProgramInfoLog(link) }
                link
            }.onFailure { Log.w("HakiOS", "OpenGL ES scanout unavailable", it) }.getOrDefault(0)
            if (program != 0) swapRedBlue = glGetUniformLocation(program, "swapRedBlue")
            val array = IntArray(1)
            glGenVertexArrays(1, array, 0)
            vertexArray = array[0]
            textures = IntArray(2)
            glGenTextures(2, textures, 0)
            glClearColor(0f, 0f, 0f, 1f)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewportWidth = width
            viewportHeight = height
            withOutput { it.reparent(surfaceControl) }
            frameTrace?.resetSurface()
        }

        override fun onDrawFrame(gl: GL10?) {
            try {
                presentFrame()
            } finally {
                presentationPending.set(false)
                if (pendingDrain.get()) queueDrain()
            }
        }

        private inline fun <T> withOutput(action: (DirectScanout) -> T): T? {
            val current = output ?: return null
            return try {
                action(current)
            } catch (failure: RuntimeException) {
                Log.w("HakiOS", "Switching scanout to EGL", failure)
                current.close()
                triedDirect = true
                triedComposed = true
                output = null
                null
            }
        }

        private fun updateBounds(frame: SharedScanout) {
            val scale = minOf(viewportWidth.toFloat() / frame.width, viewportHeight.toFloat() / frame.height)
            val width = (frame.width * scale).toInt()
            val height = (frame.height * scale).toInt()
            val left = (viewportWidth - width) / 2
            val top = (viewportHeight - height) / 2
            bounds.set(left, top, left + width, top + height)
        }

        fun presentDirect(): Boolean {
            val frame = previous ?: return false
            if (frame !== scanout || (!splitFrame && output == null) || guestTexture == 0 || viewportWidth <= 0 || viewportHeight <= 0) return false
            updateBounds(frame)
            val splitShown = splitFrame && withOutput { it.presentSplit(splitPlan, bounds, guestFrameNumber) } == true
            if (!splitShown) {
                if (splitFrame) {
                    val texture = guest?.flattenSplit(guestHandle) ?: 0
                    if (texture == 0) return false
                    guestTexture = texture
                    splitFrame = false
                }
                if (withOutput { it.present(guestTexture, bounds, guestFrameNumber) } != true) return false
            }
            if (!guestPresenting) {
                guestPresenting = true
                report(frame, true)
            }
            return true
        }

        private fun presentFrame() {
            val frame = scanout ?: return
            if (program == 0) {
                report(frame, false)
                return
            }
            if (previous !== frame) {
                previous = frame
                visibleTexture = -1
                resetGuest(true)
                guest = guestDraw
                guestHandle = guest?.create(frame.width, frame.height) ?: 0L
                if (guestHandle == 0L) {
                    report(frame, false)
                    return
                }
                for (texture in textures) {
                    glBindTexture(GL_TEXTURE_2D, texture)
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, frame.width, frame.height, 0,
                        GL_RGBA, GL_UNSIGNED_BYTE, null)
                }
                guest?.let {
                    if (it.hasWork()) drainGuest(it)
                    scheduleReadback(it)
                }
            }
            val sequence = if (guestTexture == 0) frame.sequence() else 0
            if (guestTexture == 0 && sequence != 0 && sequence and 1 == 0 && sequence != presentedSequence) {
                val destination = if (visibleTexture == 0) 1 else 0
                glBindTexture(GL_TEXTURE_2D, textures[destination])
                if (guest?.uploadPanel(guestHandle, frame.pixels, frame.stride) != true) {
                    report(frame, false)
                    return
                }
                if (sequence == frame.sequence()) {
                    if (visibleTexture == -1) {
                        Log.i("HakiOS", "OpenGL ES scanout ${frame.width}x${frame.height} via ${glGetString(GL_RENDERER)}")
                    }
                    visibleTexture = destination
                    presentedSequence = sequence
                    changedFrames++
                }
            }
            val drawBegan = if (BuildConfig.APK_LATENCY && guestTexture != 0) System.nanoTime() else 0L
            glViewport(0, 0, viewportWidth, viewportHeight)
            glClearColor(0f, 0f, 0f, 1f)
            glClear(GL_COLOR_BUFFER_BIT)
            if (presentDirect() || splitFrame) return
            withOutput { it.hide() }
            if (visibleTexture == -1 && guestTexture == 0) return
            updateBounds(frame)
            glViewport(bounds.left, viewportHeight - bounds.bottom, bounds.width(), bounds.height())
            glUseProgram(program)
            glUniform1i(swapRedBlue, if (guestTexture == 0) 1 else 0)
            glBindTexture(GL_TEXTURE_2D, if (guestTexture == 0) textures[visibleTexture] else guestTexture)
            glBindVertexArray(vertexArray)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
            if (guestTexture != 0 && !guestPresenting) {
                if (glGetError() != GL_NO_ERROR) {
                    report(frame, false)
                    return
                }
                guestPresenting = true
                Log.i("HakiOS", "Presented first translated GPU frame via ${glGetString(GL_RENDERER)}")
                report(frame, true)
            }
            if (drawBegan != 0L) frameTrace?.drawn(guestFrameNumber, drawBegan, System.nanoTime())
            val now = System.nanoTime()
            if (windowStart == 0L) windowStart = now
            if (guestTexture == 0 && now - windowStart >= 5_000_000_000L) {
                Log.i("HakiOS", "iOS framebuffer: $changedFrames updates in ${(now - windowStart) / 1_000_000} ms")
                windowStart = now
                changedFrames = 0
            }
        }

        private fun compile(type: Int, source: String): Int {
            val shader = glCreateShader(type)
            glShaderSource(shader, source)
            glCompileShader(shader)
            val status = IntArray(1)
            glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
            check(status[0] == GL_TRUE) { glGetShaderInfoLog(shader) }
            return shader
        }
    }

    private companion object {
        const val SPLIT_NEEDS_POOL = -2
        const val INITIAL_RETRY_MS = 32L
        val VERTEX = """#version 300 es
            out vec2 samplePosition;
            void main() {
                vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
                samplePosition = vec2(p.x, 1.0 - p.y);
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
        """.trimIndent()
        val FRAGMENT = """#version 300 es
            precision mediump float;
            in vec2 samplePosition;
            uniform sampler2D scanout;
            uniform bool swapRedBlue;
            out vec4 color;
            void main() {
                vec4 pixel = texture(scanout, samplePosition);
                color = vec4(swapRedBlue ? pixel.bgr : pixel.rgb, 1.0);
            }
        """.trimIndent()
    }
}
