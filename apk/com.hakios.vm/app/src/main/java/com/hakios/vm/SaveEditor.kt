package com.hakios.vm

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.CRC32

internal class SaveEditor private constructor(
    private val input: RandomAccessFile, private val output: RandomAccessFile,
    private val head: SavedApps.Header, private val request: InstallRequest
) {
    private val target = if (head.offset == 2 * SavedApps.BLOCK) 1 else 0
    private val start = SavedApps.BLOCK + target * SavedApps.SLOT
    private val now = System.currentTimeMillis() / 1000
    private val crc = CRC32()
    private val buffer = ByteArray(65536)
    private val header = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
    private var records = head.entries

    private fun write(data: ByteArray, n: Int) {
        check(output.filePointer + n <= start + SavedApps.SLOT) { "超出 iOS 存档容量。" }
        output.write(data, 0, n)
        crc.update(data, 0, n)
    }

    private fun copy(n: Long, checksum: Boolean) {
        check(n >= 0)
        var left = n
        while (left > 0) {
            request.checkActive()
            val chunk = minOf(left, buffer.size.toLong()).toInt()
            input.readFully(buffer, 0, chunk)
            if (checksum) write(buffer, chunk) else output.write(buffer, 0, chunk)
            left -= chunk
        }
    }

    private fun begin() {
        output.setLength(input.length())
        copy(SavedApps.BLOCK, false)
        input.seek(head.offset - SavedApps.BLOCK)
        output.seek(input.filePointer)
        copy(SavedApps.BLOCK + head.size, false)
        input.seek(head.offset)
        output.seek(start + SavedApps.BLOCK)
    }

    private fun keepUntil(offset: Long) = copy(head.offset + offset - input.filePointer, true)

    fun insert(before: Long, previous: SavedApps.Header, record: SavedApps.Record) {
        keepUntil(before)
        val cursor = input.filePointer
        input.seek(previous.offset + record.start)
        copy(aligned(record.data + record.size) - record.start, true)
        input.seek(cursor)
        records++
    }

    fun remove(old: SavedApps.Record) {
        check(old.kind in 1..5)
        keepUntil(old.start)
        input.seek(head.offset + aligned(old.data + old.size))
        records--
    }

    private fun contents(size: Long, emit: ((ByteArray, Int) -> Unit) -> Unit) {
        val start = output.filePointer
        emit(::write)
        check(output.filePointer - start == size) { "文档长度不符。" }
        val end = output.filePointer
        write(ByteArray(8), (aligned(end) - end).toInt())
    }

    fun replace(old: SavedApps.Record, size: Long, emit: ((ByteArray, Int) -> Unit) -> Unit) {
        check(old.kind == 2)
        keepUntil(old.start)
        input.readFully(header.array())
        header.putInt(28, 0).putLong(32, now).putLong(40, size)
        write(header.array(), 48)
        copy(old.data - old.start - 48, true)
        input.seek(head.offset + aligned(old.data + old.size))
        contents(size, emit)
    }

    fun append(name: String, owner: SavedApps.Record, size: Long?, emit: ((ByteArray, Int) -> Unit) -> Unit) {
        request.checkActive()
        keepUntil(head.size)
        val path = name.toByteArray()
        val dir = size == null
        header.clear()
        header.putInt(if (dir) 1 else 2).putInt(if (dir) 448 else 384).putInt(owner.uid).putInt(owner.gid)
            .putInt(0).putInt(path.size).putInt(0).putInt(0).putLong(now).putLong(size ?: 0L)
        write(header.array(), 48)
        write(path, path.size)
        contents(size ?: 0L, emit)
        ++records
    }

    private fun finish() {
        keepUntil(head.size)
        val size = output.filePointer - start - SavedApps.BLOCK
        val slot = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
        slot.put("RDWVAR\u0000\u0000".toByteArray()).putInt(1).putInt(target).putLong(head.generation + 1)
            .putLong(size).putLong(records).putLong(now).putInt(crc.value.toInt())
        slot.putInt(CRC32().apply { update(slot.array()) }.value.toInt())
        output.seek(start)
        output.write(slot.array())
        output.fd.sync()
    }

    companion object {
        fun aligned(n: Long) = (n + 7) and -8L

        fun update(disk: File, app: SavedApp, head: SavedApps.Header, request: InstallRequest,
                   checkImage: () -> Unit, verify: (File, SavedApps.Header, String) -> Unit = { _, _, _ -> },
                   edit: SaveEditor.(String) -> Unit) {
            check(head.generation in 1 until Long.MAX_VALUE) { "存档代数无效。" }
            fun attributes() = Files.readAttributes(disk.toPath(), BasicFileAttributes::class.java)
            val original = attributes()
            val (current, root) = SavedApps.documentTarget(disk, app, request)
            check(current == head) { "存档已变化，请重新选择应用。" }
            val stage = disk.resolveSibling(disk.name + ".documents.part")
            Files.deleteIfExists(stage.toPath())
            try {
                RandomAccessFile(disk, "r").use { input ->
                    RandomAccessFile(stage, "rw").use { output ->
                        SaveEditor(input, output, head, request).apply {
                            begin()
                            edit(root)
                            finish()
                        }
                    }
                }
                val next = app.copy(generation = app.generation + 1)
                val (written, directory) = SavedApps.documentTarget(stage, next, request)
                check(directory == root) { "新存档校验失败。" }
                verify(stage, written, root)
                checkImage()
                val latest = attributes()
                check(latest.fileKey() == original.fileKey() && latest.size() == original.size() &&
                    latest.lastModifiedTime() == original.lastModifiedTime()) { "iOS 数据盘已变化，请重新选择应用。" }
                request.commit()
                Files.move(stage.toPath(), disk.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                stage.delete()
            }
        }
    }
}
