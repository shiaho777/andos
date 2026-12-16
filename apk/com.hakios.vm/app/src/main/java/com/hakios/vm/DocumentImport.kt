package com.hakios.vm

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal class DocumentImport private constructor(
    val app: SavedApp, private val zip: ZipFile, private val head: SavedApps.Header, private val root: String
) : Closeable {
    private class Item(val path: String, val file: ZipEntry?) {
        var old: SavedApps.Record? = null
    }

    private val items = linkedMapOf<String, Item>()
    private val buffer = ByteArray(65536)
    private var owner: SavedApps.Record? = null
    val count get() = items.values.count { it.file != null }
    val replaced get() = items.values.count { it.file != null && it.old != null }
    var bytes = 0L
        private set

    override fun close() = zip.close()

    private fun key(path: String) = Normalizer.normalize(path, Normalizer.Form.NFD).uppercase(Locale.ROOT)

    private fun readZip(request: InstallRequest) {
        val seen = mutableSetOf<String>()
        var pathBytes = 0
        for (entry in zip.entries()) {
            request.checkActive()
            val path = entry.name.removeSuffix("/")
            val parts = path.split('/')
            require(parts.first() == "Documents" && (entry.isDirectory || parts.size > 1) &&
                parts.size <= 26 && path.none { it == '\\' || it == ':' || it.isISOControl() || it == '\uFFFD' } &&
                parts.all { it.isNotEmpty() && it != "." && it != ".." && it.toByteArray().size <= 255 } &&
                "$root/$path".toByteArray().size <= 1009 && seen.add(path)) {
                "请选择只包含 Documents 目录且路径有效的 ZIP。"
            }
            require(entry.size in 0..LIMIT - bytes && (!entry.isDirectory || entry.size == 0L)) {
                "文档展开后过大或目录格式异常。"
            }
            var full = root
            for ((i, part) in parts.withIndex()) {
                full += "/$part"
                val file = if (i == parts.lastIndex && !entry.isDirectory) entry else null
                val item = items.getOrPut(key(full)) {
                    pathBytes += full.toByteArray().size
                    require(items.size < 65535 && pathBytes <= 16 * 1024 * 1024) { "文档数量或路径总长度超出限制。" }
                    Item(full, file)
                }
                require(item.path == full && item.file === file) { "ZIP 中的文件或目录名称冲突。" }
            }
            bytes += entry.size
            copyEntry(entry, request) { _, _ -> }
        }
        require(count > 0) { "ZIP 中没有可导入的文档。" }
    }

    private fun copyEntry(entry: ZipEntry, request: InstallRequest, write: (ByteArray, Int) -> Unit) {
        val crc = CRC32()
        var length = 0L
        zip.getInputStream(entry).use { input ->
            while (true) {
                request.checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                length += n
                require(length <= entry.size) { "文档长度超出 ZIP 声明值。" }
                crc.update(buffer, 0, n)
                write(buffer, n)
            }
        }
        check(length == entry.size && crc.value == entry.crc) { "文档校验失败，请检查 ZIP。" }
    }

    private fun inspect(disk: File, request: InstallRequest) {
        val ancestors = generateSequence(root) { it.substringBeforeLast('/', "").ifEmpty { null } }.associateBy(::key)
        val found = mutableSetOf<String>()
        SavedApps.visit(disk, head, request) { record ->
            val name = key(record.name)
            val parent = ancestors[name]
            val item = items[name]
            if (record.link != null) {
                check(key(record.link) !in items) { "目标文档存在硬链接，无法安全覆盖。" }
            }
            if (parent == null && item == null) return@visit
            val directory = item?.file == null
            check(record.name == (parent ?: item?.path) && (record.kind == (if (directory) 1 else 2) ||
                (directory && record.kind == 5))) { "文档与现有目录、链接或同名文件冲突。" }
            if (record.kind == 5) return@visit
            check(found.add(name)) { "存档中出现重复路径。" }
            if (record.name == root) owner = record
            if (item != null) {
                check(record.flags and 6 == 0) { "目标文档或目录受写入保护。" }
                item.old = record
            }
        }
        check(found.containsAll(ancestors.keys)) { "应用数据目录不完整。" }
        check(head.generation in 1 until Long.MAX_VALUE) { "存档代数无效。" }
        val growth = items.values.sumOf { item ->
            val old = item.old
            val prefix = if (old == null) 48L + item.path.toByteArray().size else old.data - old.start
            aligned(prefix + (item.file?.size ?: 0L)) - if (old == null) 0 else aligned(prefix + old.size)
        }
        check(head.size + growth <= LIMIT) { "导入后将超出 iOS 存档容量。" }
    }

    fun save(disk: File, request: InstallRequest, checkImage: () -> Unit = {}) {
        check(SavedApps.documentTarget(disk, app, request) == (head to root)) { "存档已变化，请重新选择应用。" }
        val stage = disk.resolveSibling(disk.name + ".documents.part")
        Files.deleteIfExists(stage.toPath())
        try {
            RandomAccessFile(disk, "r").use { input ->
                RandomAccessFile(stage, "rw").use { output ->
                    output.setLength(input.length())
                    build(input, output, request)
                    output.fd.sync()
                }
            }
            val next = app.copy(generation = app.generation + 1)
            check(SavedApps.documentTarget(stage, next, request).second == root) { "新存档校验失败。" }
            checkImage()
            request.commit()
            Files.move(stage.toPath(), disk.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            stage.delete()
        }
    }

    private fun build(input: RandomAccessFile, output: RandomAccessFile, request: InstallRequest) {
        val block = SavedApps.BLOCK
        val target = if (head.offset == 2 * block) 1 else 0
        val start = block + target * SavedApps.SLOT
        val now = System.currentTimeMillis() / 1000
        val crc = CRC32()
        fun write(data: ByteArray, n: Int) {
            check(output.filePointer + n <= start + SavedApps.SLOT) { "导入后将超出 iOS 存档容量。" }
            output.write(data, 0, n)
            crc.update(data, 0, n)
        }
        fun copy(n: Long, checksum: Boolean) {
            var left = n
            while (left > 0) {
                request.checkActive()
                val chunk = minOf(left, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, chunk)
                if (checksum) write(buffer, chunk) else output.write(buffer, 0, chunk)
                left -= chunk
            }
        }
        fun contents(item: Item) {
            item.file?.let { copyEntry(it, request, ::write) }
            val end = output.filePointer
            write(ByteArray(8), (aligned(end) - end).toInt())
        }
        copy(block, false)
        input.seek(head.offset - block)
        output.seek(head.offset - block)
        copy(block + head.size, false)
        input.seek(head.offset)
        output.seek(start + block)
        val header = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
        for (item in items.values.filter { it.old != null && it.file != null }.sortedBy { it.old!!.start }) {
            val old = checkNotNull(item.old)
            copy(head.offset + old.start - input.filePointer, true)
            input.readFully(header.array())
            header.putInt(28, 0).putLong(32, now).putLong(40, checkNotNull(item.file).size)
            write(header.array(), 48)
            copy(old.data - old.start - 48, true)
            input.seek(head.offset + aligned(old.data + old.size))
            contents(item)
        }
        copy(head.offset + head.size - input.filePointer, true)
        val container = checkNotNull(owner)
        var records = head.entries
        for (item in items.values) {
            if (item.old != null) continue
            request.checkActive()
            val path = item.path.toByteArray()
            val dir = item.file == null
            header.clear()
            header.putInt(if (dir) 1 else 2).putInt(if (dir) 448 else 384).putInt(container.uid).putInt(container.gid)
                .putInt(0).putInt(path.size).putInt(0).putInt(0).putLong(now).putLong(item.file?.size ?: 0L)
            write(header.array(), 48)
            write(path, path.size)
            contents(item)
            ++records
        }
        val size = output.filePointer - start - block
        val slot = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
        slot.put("RDWVAR\u0000\u0000".toByteArray()).putInt(1).putInt(target).putLong(head.generation + 1)
            .putLong(size).putLong(records).putLong(now).putInt(crc.value.toInt())
        slot.putInt(CRC32().apply { update(slot.array()) }.value.toInt())
        output.seek(start)
        output.write(slot.array())
    }

    companion object {
        private const val LIMIT = SavedApps.SLOT - SavedApps.BLOCK

        private fun aligned(n: Long) = (n + 7) and -8L

        fun prepare(disk: File, app: SavedApp, cache: File, input: InputStream, request: InstallRequest): DocumentImport {
            val (head, root) = SavedApps.documentTarget(disk, app, request)
            val file = File.createTempFile("documents-import-", ".zip", cache)
            try {
                file.outputStream().use { output ->
                    var length = 0L
                    val buffer = ByteArray(65536)
                    while (true) {
                        request.checkActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        length += n
                        require(length <= SavedApps.SLOT) { "ZIP 不能超过 2 GiB。" }
                        output.write(buffer, 0, n)
                    }
                }
                checkZipDirectory(file, 65534)
                val zip = ZipFile(file)
                try {
                    check(file.delete()) { "无法创建临时文档副本。" }
                    return DocumentImport(app, zip, head, root).apply {
                        readZip(request)
                        inspect(disk, request)
                    }
                } catch (error: Throwable) {
                    zip.close()
                    throw error
                }
            } finally {
                file.delete()
            }
        }
    }
}
