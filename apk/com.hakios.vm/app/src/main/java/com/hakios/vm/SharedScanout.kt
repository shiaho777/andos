package com.hakios.vm

import android.graphics.Bitmap
import android.os.SystemClock
import android.os.Trace
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import android.util.Log

internal class SharedRam(directory: File, private val ramBytes: Long, val mode: RenderMode) : AutoCloseable {
    private val path = File.createTempFile("qemu-", ".ram", directory)
    private val ram = try {
        RandomAccessFile(path, "rw").also { file ->
            try {
                file.setLength(ramBytes)
            } catch (error: Exception) {
                file.close()
                throw error
            }
        }
    } catch (error: Exception) {
        path.delete()
        throw error
    }

    val filename get() = path.name
    val gpuSocket = File(directory, "gpu-notify.sock")

    fun unlink() {
        check(path.delete()) { "Unable to remove the temporary RAM backing path" }
    }

    fun map(description: String): SharedScanout? {
        val match = DESCRIPTOR.find(description) ?: return null
        val (address, columns, rows, rowBytes, drawAddress) = match.destructured
        val offset = address.toLong(16) - 0x40000000L
        val width = columns.toInt()
        val height = rows.toInt()
        val stride = rowBytes.toInt()
        require(width in 1..4096 && height in 1..4096)
        require(stride in (width * 4 + 8)..(width * 4 + 256) && stride % 4 == 0)
        val size = stride.toLong() * height
        require(offset >= 0 && offset % 4 == 0L && offset <= ramBytes - size)
        val pixels = ram.channel.map(FileChannel.MapMode.READ_ONLY, offset, size)
        val drawOffset = drawAddress.toLongOrNull(16)?.minus(0x40000000L)
        val drawBytes = DRAW_SPAN.find(description)?.groupValues?.get(1)?.toLongOrNull(16) ?: DRAW_BYTES
        val drawRing = if (drawOffset != null && drawOffset >= offset + size &&
            drawBytes in DRAW_BYTES..0x800000L && drawBytes % 16384 == 0L &&
            drawOffset % 16384 == 0L && drawOffset <= ramBytes - drawBytes) {
            ram.channel.map(FileChannel.MapMode.READ_WRITE, drawOffset, drawBytes)
        } else null
        return SharedScanout(pixels, width, height, stride, drawRing, gpuSocket).also {
            Log.i("HakiOS", "Mapped iOS scanout ${width}x${height}, sequence ${it.sequence()}")
        }
    }

    override fun close() {
        try {
            ram.close()
        } finally {
            path.delete()
        }
    }

    private companion object {
        const val DRAW_BYTES = 0x110000L
        val DRAW_SPAN = Regex("HakiOS draw span: ([0-9a-fA-F]{1,8})[\\r\\n]")
        val DESCRIPTOR = Regex("HakiOS scanout: ([0-9a-fA-F]{1,16}) ([0-9]{1,4}) ([0-9]{1,4}) ([0-9]{1,5})(?: ([0-9a-fA-F]{1,16}))?[\\r\\n]")
    }
}

internal class SharedScanout(val pixels: ByteBuffer, val width: Int, val height: Int, val stride: Int,
                             val drawRing: ByteBuffer?, val gpuSocket: File) {
    private var clockSequence = 0
    private var clockSent = 0L
    private var nextClockSample = 0L
    private var inputSocket: LocalSocket? = null
    private var inputFd: ParcelFileDescriptor? = null

    @Synchronized
    fun connectInput(socket: LocalSocket) {
        val fd = ParcelFileDescriptor.dup(socket.fileDescriptor)
        runCatching { inputFd?.close() }
        inputFd = fd
        inputSocket = socket
        drawRing?.let {
            setNotificationSocket(it, fd.fd)
            signalCompletion(it, fd.fd)
        }
    }

    @Synchronized
    fun disconnectInput(socket: LocalSocket) {
        if (inputSocket !== socket) return
        drawRing?.let { setNotificationSocket(it, -1) }
        inputSocket = null
        runCatching { inputFd?.close() }
        inputFd = null
    }

    @Synchronized
    fun signalCompletion() {
        val fd = inputFd ?: return
        drawRing?.let { signalCompletion(it, fd.fd) }
    }

    private external fun signalCompletion(buffer: ByteBuffer, fd: Int)
    private external fun setNotificationSocket(buffer: ByteBuffer, fd: Int)

    @Synchronized
    fun updateRefreshRate(refreshRate: Float) {
        val ring = drawRing ?: return
        guestRefreshHz(refreshRate)?.let { writeRefreshRate(ring, inputFd?.fd ?: -1, it) }
    }

    private external fun writeRefreshRate(buffer: ByteBuffer, fd: Int, hz: Int)

    fun publishWifi(state: Int) { drawRing?.let { writeWifiState(it, state) } }
    fun takeWifiRequest() = drawRing?.let(::takeWifiPanelRequest) == true

    private external fun writeWifiState(buffer: ByteBuffer, state: Int)
    private external fun takeWifiPanelRequest(buffer: ByteBuffer): Boolean

    private external fun copyPanel(pixels: ByteBuffer, stride: Int, bitmap: Bitmap, expected: Int): Boolean
    fun copyPanel(bitmap: Bitmap, expected: Int): Boolean =
        bitmap.width == width && bitmap.height == height && copyPanel(pixels, stride, bitmap, expected)

    fun sequence() = readSequence(pixels, width * 4)
    fun hasSharedTouch() = drawRing?.let(::touchAvailable) == true
    fun sendTouches(active: Int, positions: IntArray, eventTime: Long = SystemClock.uptimeMillis(),
                    arrived: Long = 0L, action: Int = -1): Boolean {
        val ring = drawRing ?: return false
        val queued = if (arrived != 0L) System.nanoTime() else 0L
        val ticket = synchronized(this) {
            writeTouches(ring, inputFd?.fd ?: -1, active, positions, eventTime, SystemClock.uptimeMillis())
        }
        if (arrived != 0L) {
            ApkLatency.record("touch $ticket $action ${eventTime * 1_000_000L} $arrived $queued")
            if (ticket != 0L) Trace.setCounter("HakiOS touch ticket", ticket)
        }
        return ticket != 0L
    }

    fun sampleClock(now: Long): Long {
        val ring = drawRing ?: return 750L
        if (clockSent != 0L) {
            val guest = readClock(ring, clockSequence)
            if (guest >= 0) {
                ApkLatency.record("clock $clockSent $guest ${System.nanoTime()}")
            } else {
                val elapsed = now - clockSent
                if (elapsed < 20_000_000L) return 1L
                if (elapsed < 250_000_000L) return minOf(16L, (250_000_000L - elapsed + 999_999L) / 1_000_000L)
            }
            clockSent = 0
            nextClockSample = now + if (clockSequence < 8) 24_000_000L else 750_000_000L
        } else if (now >= nextClockSample) {
            val sequence = clockSequence + 1
            if (synchronized(this) { requestClock(ring, inputFd?.fd ?: -1, sequence) }) {
                clockSequence = sequence
                clockSent = now
                return 1L
            }
            nextClockSample = now + 24_000_000L
        }
        return (nextClockSample - now + 999_999L) / 1_000_000L
    }

    private external fun readSequence(pixels: ByteBuffer, offset: Int): Int
    private external fun touchAvailable(buffer: ByteBuffer): Boolean
    private external fun writeTouches(buffer: ByteBuffer, socket: Int, active: Int, positions: IntArray,
                                     eventTime: Long, queuedTime: Long): Long
    private external fun requestClock(buffer: ByteBuffer, socket: Int, request: Int): Boolean
    private external fun readClock(buffer: ByteBuffer, request: Int): Long

    private companion object {
        init {
            System.loadLibrary("hakios_scanout")
        }
    }
}

internal class GuestGpu(val ring: ByteBuffer) {
    @Volatile var socketChecksRing = false
    fun hasWork() = hasWork(ring)
    fun create(width: Int, height: Int) = create(ring, width, height, BuildConfig.APK_LATENCY)
    fun probeFrame(handle: Long) = probeFrame(handle, ring)
    private external fun probeFrame(handle: Long, buffer: ByteBuffer): Long
    fun drain(handle: Long) = drain(handle, ring, null, 0, null)
    fun drain(handle: Long, frame: SharedScanout?, split: IntArray? = null) = drain(handle, ring, frame?.pixels, frame?.stride ?: 0, split)
    fun release(handle: Long, deleteGl: Boolean) = release(handle, ring, deleteGl)

    private external fun hasWork(buffer: ByteBuffer): Boolean
    private external fun create(buffer: ByteBuffer, width: Int, height: Int, trace: Boolean): Long
    external fun importOutput(handle: Long, slot: Int, buffer: android.hardware.HardwareBuffer): Boolean
    external fun setOutputPoolEnabled(handle: Long, composed: Boolean, enabled: Boolean)
    external fun flattenSplit(handle: Long): Int
    external fun isComposedFrame(handle: Long): Boolean
    external fun directSize(handle: Long): Long
    external fun outputSlot(handle: Long, texture: Int): Int
    external fun outputDamage(handle: Long, slot: Int, previous: Int, previousFrame: Long, rectangles: IntArray): Int
    external fun setOutputSubmitted(handle: Long, slot: Int, submitted: Boolean)
    external fun readbackPending(handle: Long): Boolean
    external fun uploadPanel(handle: Long, pixels: ByteBuffer, stride: Int): Boolean
    private external fun drain(handle: Long, buffer: ByteBuffer, pixels: ByteBuffer?, stride: Int, split: IntArray?): Long
    private external fun release(handle: Long, buffer: ByteBuffer, deleteGl: Boolean)
}
