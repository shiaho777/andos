package com.hakios.vm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Inflater
import kotlin.math.abs

internal object AppIcon {
    const val MAX_BYTES = 1024 * 1024
    private const val CGBI = 0x43674249
    private const val IHDR = 0x49484452
    private const val IDAT = 0x49444154
    private const val IEND = 0x49454e44

    fun side(data: ByteArray): Int {
        if (data.size !in 40..MAX_BYTES) return 0
        val input = ByteBuffer.wrap(data)
        if (input.long != 0x89504e470d0a1a0aUL.toLong()) return 0
        val header = if (input.getInt(12) == CGBI && input.getInt(8) == 4) 24 else 8
        if (input.getInt(header) != 13 || input.getInt(header + 4) != IHDR) return 0
        val width = input.getInt(header + 8)
        return if (width in 16..512 && width == input.getInt(header + 12)) width else 0
    }

    fun decode(data: ByteArray): Bitmap? = try {
        val size = side(data)
        require(size > 0)
        val argb = pixels(data)
        val image = if (argb != null) Bitmap.createBitmap(argb, size, size, Bitmap.Config.ARGB_8888)
            else BitmapFactory.decodeByteArray(data, 0, data.size)
        image?.takeIf { it.width == size && it.height == size }?.let {
            if (size <= 180) it else Bitmap.createScaledBitmap(it, 180, 180, true)
        }
    } catch (_: Exception) {
        null
    }

    internal fun pixels(data: ByteArray): IntArray? {
        val size = side(data)
        require(size > 0)
        val input = ByteBuffer.wrap(data)
        input.position(8)
        val apple = input.getInt(12) == CGBI
        val compressed = if (apple) ByteArrayOutputStream() else null
        var hasData = false
        val crc = CRC32()
        while (input.remaining() >= 12) {
            val count = input.int
            val kind = input.int
            val start = input.position()
            require(count in 0..input.remaining() - 4)
            crc.reset()
            crc.update(data, start - 4, count + 4)
            input.position(start + count)
            require(input.int == crc.value.toInt())
            when (kind) {
                CGBI -> require(start == 16 && count == 4)
                IHDR -> {
                    require(start == if (apple) 32 else 16)
                    if (apple) require(input.getInt(start + 8) == 0x08060000 && data[start + 12] == 0.toByte())
                }
                IDAT -> {
                    compressed?.write(data, start, count)
                    hasData = true
                }
                IEND -> {
                    require(count == 0 && hasData && !input.hasRemaining())
                    return compressed?.let { unfilter(it.toByteArray(), size) }
                }
            }
        }
        throw IllegalArgumentException()
    }

    private fun unfilter(compressed: ByteArray, size: Int): IntArray {
        val stride = 1 + size * 4
        val raw = ByteArray(size * stride + 1)
        val inflater = Inflater(true)
        try {
            inflater.setInput(compressed)
            var written = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(raw, written, raw.size - written)
                require(n > 0 || inflater.finished())
                written += n
                require(written < raw.size)
            }
            require(written == raw.size - 1 && inflater.remaining == 0)
        } finally {
            inflater.end()
        }
        fun byte(index: Int) = raw[index].toInt() and 255
        for (y in 0 until size) {
            val row = y * stride
            val filter = byte(row)
            for (x in 1 until stride) {
                val i = row + x
                val left = if (x > 4) byte(i - 4) else 0
                val up = if (y > 0) byte(i - stride) else 0
                val base = when (filter) {
                    0 -> 0
                    1 -> left
                    2 -> up
                    3 -> (left + up) / 2
                    4 -> {
                        val corner = if (x > 4 && y > 0) byte(i - stride - 4) else 0
                        val predict = left + up - corner
                        val a = abs(predict - left)
                        val b = abs(predict - up)
                        val c = abs(predict - corner)
                        if (a <= b && a <= c) left else if (b <= c) up else corner
                    }
                    else -> throw IllegalArgumentException()
                }
                raw[i] = (byte(i) + base).toByte()
            }
        }
        return IntArray(size * size) { pixel ->
            val i = pixel * 4 + pixel / size + 1
            val alpha = byte(i + 3)
            fun channel(pos: Int) = ((byte(pos) * 255 + alpha / 2) / alpha).coerceAtMost(255)
            if (alpha == 0) 0 else (alpha shl 24) or (channel(i + 2) shl 16) or (channel(i + 1) shl 8) or channel(i)
        }
    }
}
