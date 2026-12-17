package com.hakios.vm

import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class WindowStream(file: File, private val app: WindowApp) : AutoCloseable {
    private val header = ByteBuffer.allocateDirect(32).order(ByteOrder.LITTLE_ENDIAN)
    private val pixels = ByteBuffer.allocateDirect(app.width * app.height * 4)
    private val offset = header.capacity() + pixels.capacity().toLong()
    private val length = offset + WindowEdit.MAX_BYTES
    var field: WindowField? = null
        private set
    private val source = RandomAccessFile(file, "rw")
    var sequence = 0
        private set
    var exitRequested = false
        private set
    var revision = 0
        private set

    init {
        try {
            source.setLength(0)
            source.setLength(length)
        } catch (error: Throwable) {
            source.close()
            throw error
        }
    }

    private fun read(buffer: ByteBuffer, offset: Long) {
        buffer.clear()
        while (buffer.hasRemaining()) {
            if (source.channel.read(buffer, offset + buffer.position()) <= 0) throw EOFException("UIKit 帧缓冲不完整。")
        }
        buffer.flip()
    }

    fun poll(): Boolean? {
        read(header, 0)
        if (header.getInt(0) == sequence) return null
        read(header, 0)
        val next = header.int
        check(next == sequence + 1 && header.int == 0x484b5731 && header.int == app.width &&
            header.int == app.height && header.int == app.width * 4 && source.length() == length) {
            "UIKit 帧缓冲格式、尺寸或序号有误。"
        }
        val version = header.int
        check(version > 0 && (version == revision || version == revision + 1)) { "UIKit 画面版本无效。" }
        val session = header.int
        val status = header.int
        exitRequested = status < 0
        val metadata = status and Int.MAX_VALUE
        val size = metadata and 0xffff
        val multiline = metadata and 0x10000 != 0
        val keyboard = (metadata ushr 17) and 15
        val action = (metadata ushr 21) and 15
        check(session >= 0 && (metadata ushr 25) == 0 && size <= WindowEdit.MAX_BYTES &&
            (session != 0 || metadata == 0)) {
            "UIKit 输入框数据无效。"
        }
        field = if (session == 0) null else {
            val bytes = ByteBuffer.allocate(size)
            read(bytes, offset)
            val value = bytes.array().decodeToString(throwOnInvalidSequence = true)
            check(WindowEdit.valid(value, multiline)) { "UIKit 输入框内容无效。" }
            WindowField(session, value, multiline, keyboard, action)
        }
        val changed = revision != version
        if (changed) read(pixels, header.capacity().toLong())
        sequence = next
        revision = version
        return changed
    }

    fun frame(): ByteBuffer {
        check(revision > 0)
        return pixels.asReadOnlyBuffer()
    }

    override fun close() = source.close()
}

internal class WindowPacer(start: Long) {
    private var lastInput = start
    private var nextFrame = start + 33
    private var unchanged = 0

    fun frameDelay(now: Long) = (nextFrame - now).coerceAtLeast(0)

    fun delay(now: Long): Long? {
        val remaining = 120_000 - (now - lastInput)
        if (remaining <= 0) return null
        return (nextFrame - now).coerceIn(0, remaining)
    }

    fun requested(at: Long, input: Boolean, changed: Boolean) {
        if (input) lastInput = at
        unchanged = if (input || changed) 0 else unchanged + 1
        nextFrame = at + when {
            unchanged < 6 -> 33L
            unchanged < 20 -> 100L
            else -> 250L
        }
    }
}
