package com.hakios.vm

import java.io.Closeable
import java.io.File
import java.io.InputStream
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
            SaveEditor.aligned(prefix + (item.file?.size ?: 0L)) - if (old == null) 0 else SaveEditor.aligned(prefix + old.size)
        }
        check(head.size + growth <= LIMIT) { "导入后将超出 iOS 存档容量。" }
    }

    fun save(disk: File, request: InstallRequest, checkImage: () -> Unit = {}) {
        SaveEditor.update(disk, app, head, request, checkImage) { currentRoot ->
            check(currentRoot == root) { "应用数据目录已变化，请重新选择应用。" }
            for (item in items.values.filter { it.old != null && it.file != null }.sortedBy { it.old!!.start }) {
                val file = checkNotNull(item.file)
                replace(checkNotNull(item.old), file.size) { copyEntry(file, request, it) }
            }
            val container = checkNotNull(owner)
            for (item in items.values) {
                if (item.old == null) append(item.path, container, item.file?.size) { write ->
                    item.file?.let { copyEntry(it, request, write) }
                }
            }
        }
    }

    companion object {
        private const val LIMIT = SavedApps.SLOT - SavedApps.BLOCK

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
