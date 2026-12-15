package com.hakios.vm

import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue

internal class RfbDisplay : AutoCloseable {
    @Volatile private var sharedScanout = false
    private val socket = LocalSocket()
    private var width = 0
    private var height = 0
    private var stride = 0
    private var pixels = ByteArray(0)
    private var pixelBuffer = ByteBuffer.wrap(pixels)
    @Volatile private var pointerOutput: DataOutputStream? = null
    @Volatile private var absolutePointer = false
    private var pointerDown = false
    private var pointerWidth = 0
    private var pointerHeight = 0

    fun connect(path: File) {
        socket.connect(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
    }

    fun receive(onConnected: () -> Unit, onFrame: (Bitmap) -> Unit) {
        Playback().use { playback -> receive(playback, onConnected, onFrame) }
    }

    fun setSharedScanout(active: Boolean) {
        val wasActive = sharedScanout
        sharedScanout = active
        val output = pointerOutput ?: return
        if (!active && wasActive) synchronized(output) {
            if (pointerWidth != 0 && pointerHeight != 0) {
                runCatching { requestUpdate(output, pointerWidth, pointerHeight, false) }
            }
        }
    }

    fun sendPointer(x: Int, y: Int, down: Boolean?): Boolean {
        val output = pointerOutput ?: return false
        return synchronized(output) {
            if (sharedScanout || !absolutePointer || pointerWidth == 0 || pointerHeight == 0) return false
            if (down != null) pointerDown = down
            runCatching {
                output.writeByte(5)
                output.writeByte(if (pointerDown) 1 else 0)
                output.writeShort(x * (pointerWidth - 1) / 32767)
                output.writeShort(y * (pointerHeight - 1) / 32767)
                output.flush()
            }.isSuccess
        }
    }

    private fun receive(playback: Playback, onConnected: () -> Unit, onFrame: (Bitmap) -> Unit) {
        val input = DataInputStream(socket.inputStream.buffered(64 * 1024))
        val output = DataOutputStream(socket.outputStream.buffered())
        val version = ByteArray(12).also(input::readFully).toString(Charsets.US_ASCII)
        check(version == "RFB 003.008\n") { "RFB 版本不受支持" }
        output.writeBytes(version)
        output.flush()
        val security = ByteArray(input.readUnsignedByte()).also(input::readFully)
        check(1.toByte() in security) { "RFB 套接字拒绝连接" }
        output.writeByte(1)
        output.flush()
        check(input.readInt() == 0) { "RFB 握手失败" }
        output.writeByte(1)
        output.flush()
        resize(input.readUnsignedShort(), input.readUnsignedShort())
        check(input.skipBytes(16) == 16)
        val nameLength = input.readInt()
        check(nameLength in 0..4096) { "RFB 显示名称无效" }
        check(input.skipBytes(nameLength) == nameLength)

        output.writeInt(0)
        output.write(byteArrayOf(16, 16, 0, 1))
        output.writeShort(31)
        output.writeShort(63)
        output.writeShort(31)
        output.write(byteArrayOf(11, 5, 0, 0, 0, 0))
        output.writeByte(2)
        output.writeByte(0)
        output.writeShort(4)
        output.writeInt(0)
        output.writeInt(-223)
        output.writeInt(-259)
        output.writeInt(-257)
        pointerOutput = output
        onConnected()

        var audioEnabled = false
        var incremental = false
        var previousSmall = false
        while (true) {
            val small = sharedScanout
            synchronized(output) {
                pointerWidth = width
                pointerHeight = height
                requestUpdate(output, if (small) 1 else width, if (small) 1 else height,
                    incremental && small == previousSmall)
            }

            var message = input.readUnsignedByte()
            while (message != 0) {
                when (message) {
                    2 -> Unit
                    255 -> playback.receive(input)
                    else -> error("RFB 消息类型不受支持 ($message)")
                }
                message = input.readUnsignedByte()
            }
            input.readByte()
            var changed = false
            var resized = false
            repeat(input.readUnsignedShort()) {
                val x = input.readUnsignedShort()
                val y = input.readUnsignedShort()
                val columns = input.readUnsignedShort()
                val rows = input.readUnsignedShort()
                when (val encoding = input.readInt()) {
                    0 -> {
                        readPixels(input, x, y, columns, rows)
                        changed = true
                    }
                    -223 -> {
                        resize(columns, rows)
                        resized = true
                    }
                    -257 -> {
                        absolutePointer = x == 1
                        if (absolutePointer) Log.i("HakiOS", "RFB absolute input active")
                    }
                    -259 -> if (!audioEnabled) synchronized(output) {
                        output.writeByte(255)
                        output.writeByte(1)
                        output.writeShort(2)
                        output.writeByte(3)
                        output.writeByte(2)
                        output.writeInt(Playback.SAMPLE_RATE)
                        output.writeByte(255)
                        output.writeByte(1)
                        output.writeShort(0)
                        output.flush()
                        audioEnabled = true
                    }
                    else -> error("RFB 编码不受支持 ($encoding)")
                }
            }
            if (changed && !resized && !small && !sharedScanout) {
                val frame = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
                pixelBuffer.rewind()
                frame.copyPixelsFromBuffer(pixelBuffer)
                onFrame(frame)
            }
            incremental = !resized
            previousSmall = small
        }
    }

    private fun requestUpdate(output: DataOutputStream, width: Int, height: Int, incremental: Boolean) {
        output.writeByte(3)
        output.writeBoolean(incremental)
        output.writeInt(0)
        output.writeShort(width)
        output.writeShort(height)
        output.flush()
    }

    private fun resize(newWidth: Int, newHeight: Int) {
        check(newWidth in 1..2048 && newHeight in 1 until QEMU_VNC_HEIGHT_LIMIT) { "RFB 显示尺寸无效" }
        width = newWidth
        height = newHeight
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        stride = frame.rowBytes
        frame.recycle()
        pixels = ByteArray(stride * height)
        pixelBuffer = ByteBuffer.wrap(pixels)
    }

    private fun readPixels(input: DataInputStream, x: Int, y: Int, columns: Int, rows: Int) {
        if (x + columns > width || y + rows > height) throw IOException("RFB 区域超出显示范围")
        for (line in y until y + rows) {
            input.readFully(pixels, line * stride + x * 2, columns * 2)
        }
    }

    override fun close() {
        pointerOutput = null
        socket.close()
    }

    private companion object {
        const val QEMU_VNC_HEIGHT_LIMIT = 2160
    }

    private class Playback : AutoCloseable {
        private val packets = ArrayBlockingQueue<ByteArray>(8)
        private var track: AudioTrack? = null
        private var retryAt = 0L
        private var reported = false
        private val worker = Thread(::writeAudio, "HakiOS-audio").apply {
            isDaemon = true
            start()
        }

        fun receive(input: DataInputStream) {
            check(input.readUnsignedByte() == 1) { "RFB 音频消息无效" }
            when (val event = input.readUnsignedShort()) {
                0 -> {
                    packets.clear()
                    packets.offer(ByteArray(0))
                }
                1 -> Unit
                2 -> {
                    val length = input.readInt()
                    check(length in 0..(256 * 1024) && length % 4 == 0) { "RFB 音频长度无效" }
                    val samples = ByteArray(length).also(input::readFully)
                    if (samples.isNotEmpty() && !packets.offer(samples)) {
                        packets.poll()
                        packets.offer(samples)
                    }
                }
                else -> error("RFB 音频事件不受支持 ($event)")
            }
        }

        private fun writeAudio() {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val samples = packets.take()
                    if (samples.isEmpty()) {
                        track?.pause()
                        track?.flush()
                    } else if (SystemClock.uptimeMillis() >= retryAt) {
                        play(samples)
                    }
                }
            } catch (_: InterruptedException) {
            } finally {
                track?.release()
                track = null
            }
        }

        private fun play(samples: ByteArray) {
            try {
                val output = track ?: open().also { track = it }
                if (output.playState != AudioTrack.PLAYSTATE_PLAYING) output.play()
                var offset = 0
                while (offset < samples.size && !Thread.currentThread().isInterrupted) {
                    val written = output.write(samples, offset, samples.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    check(written >= 0)
                    if (written == 0) Thread.sleep(4)
                    offset += written
                }
                if (!reported && offset > 0 && samples.any { it != 0.toByte() }) {
                    reported = true
                    Log.i("HakiOS", "Guest PCM reached Android AudioTrack")
                }
            } catch (interrupt: InterruptedException) {
                throw interrupt
            } catch (error: Exception) {
                Log.w("HakiOS", "Audio playback unavailable", error)
                track?.release()
                track = null
                retryAt = SystemClock.uptimeMillis() + 1000
            }
        }

        private fun open(): AudioTrack {
            val channel = AudioFormat.CHANNEL_OUT_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minimum = AudioTrack.getMinBufferSize(SAMPLE_RATE, channel, encoding)
            check(minimum > 0)
            return AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                    .setChannelMask(channel).setEncoding(encoding).build())
                .setBufferSizeInBytes(maxOf(minimum, SAMPLE_RATE * 4 / 10))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }

        override fun close() {
            worker.interrupt()
        }

        companion object {
            const val SAMPLE_RATE = 48000
        }
    }
}
