package com.hakios.vm

import java.io.Closeable
import java.io.File
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Inflater
import kotlin.math.min

internal class UserspaceCache(
    private val source: RandomAccessFile, private val cancelled: () -> Boolean = { false }
) : Closeable {
    private val compressed = ByteArray(65537)
    private val block = ByteArray(65536)
    private val inflater = Inflater()

    override fun close() = inflater.end()

    private fun active() {
        if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }

    fun unpack(output: File, offset: Long, length: Long, size: Int, sha256: String, reads: IntArray) {
        require(size > 0 && offset >= 0 && length >= 16 && offset <= source.length() - length)
        source.seek(offset)
        val base = source.readInt().toLong() + 4
        val count = (size - 1) / block.size + 1
        require(base >= 4 && base + 4 + count * 8 <= length)
        source.seek(offset + base)
        require(Integer.reverseBytes(source.readInt()) == count)
        val table = ByteBuffer.allocate(count * 8).order(ByteOrder.LITTLE_ENDIAN)
        source.readFully(table.array())
        val hash = MessageDigest.getInstance("SHA-256")
        val code = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        var next = 0
        output.outputStream().buffered().use { stream ->
            for (index in 0 until count) {
                active()
                val start = table.int
                val bytes = table.int
                val position = index * block.size
                val wanted = min(block.size, size - position)
                require(start >= 4 + count * 8 && bytes in 1..compressed.size && base + start + bytes <= length)
                source.seek(offset + base + start)
                source.readFully(compressed, 0, bytes)
                if (compressed[0] == (-1).toByte()) {
                    require(bytes == wanted + 1)
                    compressed.copyInto(block, 0, 1, bytes)
                } else {
                    inflater.reset()
                    inflater.setInput(compressed, 0, bytes)
                    require(inflater.inflate(block) == wanted && inflater.finished())
                }
                hash.update(block, 0, wanted)
                while (next < reads.size && reads[next] < position + wanted) {
                    val at = reads[next++] - position
                    require(at >= 0 && at % 4 == 0 && at <= wanted - 4)
                    val insn = code.getInt(at)
                    require(insn ushr 5 == 0xd53bd060.toInt() ushr 5)
                    code.putInt(at, 0xaa1203e0.toInt() or (insn and 31))
                }
                stream.write(block, 0, wanted)
            }
        }
        check(next == reads.size && hash.digest().hex() == sha256) { "系统库校验失败 · ${output.name}" }
    }

    fun rebase(file: RandomAccessFile, offset: Long, table: Long, pages: Int) {
        require(pages > 0 && offset >= 0 && table >= 0 && offset + pages * 4096L <= file.length() &&
            table + pages * 2L <= file.length())
        val starts = ByteBuffer.allocate(pages * 2).order(ByteOrder.LITTLE_ENDIAN)
        file.seek(table)
        file.readFully(starts.array())
        val data = ByteBuffer.allocate(min(pages, 1024) * 4096).order(ByteOrder.LITTLE_ENDIAN)
        var done = 0
        while (done < pages) {
            active()
            val batch = min(pages - done, data.capacity() / 4096)
            val at = offset + done * 4096L
            file.seek(at)
            file.readFully(data.array(), 0, batch * 4096)
            for (page in 0 until batch) {
                val first = starts.short.toInt() and 0xffff
                if (first == 0x4000) continue
                var pointer = first * 4
                while (true) {
                    require(pointer <= 4096 - 8)
                    val pos = page * 4096 + pointer
                    val value = data.getLong(pos)
                    val delta = value and 0xffff0000000000L
                    if (delta == 0L) break
                    data.putLong(pos, value xor delta)
                    pointer += (delta ushr 38).toInt()
                }
            }
            file.seek(at)
            file.write(data.array(), 0, batch * 4096)
            done += batch
        }
    }
}
