package com.hakios.vm

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.MessageDigest

internal class AppBackup private constructor(
    val app: SavedApp, private val head: SavedApps.Header, private val root: String,
    private val source: RandomAccessFile, private val backup: Tree, current: Tree,
    val created: Long, val generation: Long,
    private val digest: ByteArray
) : Closeable {
    val count get() = backup.files
    val bytes get() = backup.bytes
    val replaced = current.files
    val replacedBytes = current.bytes

    override fun close() = source.close()

    fun restore(disk: File, request: InstallRequest, checkImage: () -> Unit = {}) {
        SaveEditor.update(disk, app, head, request, checkImage, verify = { stage, written, path ->
            val saved = inspect(stage, written, path, request)
            val check = MessageDigest.getInstance("SHA-256")
            saved.read(stage, written, request, { check.update(it) }) { data, n -> check.update(data, 0, n) }
            check(check.digest().contentEquals(digest)) { "恢复后的文件校验失败。" }
        }) { path ->
            check(path == root) { "应用数据目录已变更，请重新选择。" }
            val target = inspect(disk, head, path, request)
            val buffer = ByteArray(BackupCipher.BLOCK)
            target.remove.forEach(::remove)
            source.seek(0)
            for (entry in backup.entries) {
                val parent = checkNotNull(target.owners[entry.name.substringBefore('/')])
                append("$path/${entry.name}", parent, entry.size) { write ->
                    copy(source, entry.size ?: 0, buffer, request, write)
                }
            }
        }
    }

    private class Entry(val name: String, val size: Long?, val offset: Long) {
        fun header() = encode {
            writeUTF(name)
            writeLong(size ?: -1)
        }
    }

    private class Tree(private val root: String) {
        val owners = mutableMapOf<String, SavedApps.Record>()
        val remove = mutableListOf<SavedApps.Record>()
        val entries = mutableListOf<Entry>()
        private val names = mutableSetOf<String>()
        private val directories = mutableSetOf("Documents", "Library")
        private var pathBytes = 0L
        var bytes = 0L
        var files = 0
        var stored = 0L

        fun add(name: String, size: Long?, offset: Long = 0) {
            val parts = name.split('/')
            val length = "$root/$name".toByteArray().size
            pathBytes += length
            require(entries.size < 65534 && pathBytes <= (16L shl 20) && length <= 1009 &&
                parts.size in 2..26 && parts.all { it.isNotEmpty() && it != "." && it != ".." && it.toByteArray().size <= 255 } &&
                name.none { it.isISOControl() || it == ':' || it == '\\' || it == '\uFFFD' } &&
                name.toByteArray().decodeToString() == name &&
                included(name) && name.substringBeforeLast('/') in directories && names.add(SavedTree.key(name)) &&
                (SavedTree.key(name) != "LIBRARY/PREFERENCES" || name == "Library/Preferences" && size == null)) {
                "应用备份路径重复、无效或超出限制。"
            }
            if (size == null) directories.add(name) else {
                require(size in 0..LIMIT - bytes) { "应用备份过大。" }
                bytes += size
                files++
            }
            stored += SaveEditor.aligned(48L + length + (size ?: 0))
            entries.add(Entry(name, size, offset))
        }

        fun read(disk: File, head: SavedApps.Header, request: InstallRequest, header: (ByteArray) -> Unit,
                 data: (ByteArray, Int) -> Unit) {
            val buffer = ByteArray(BackupCipher.BLOCK)
            RandomAccessFile(disk, "r").use { input ->
                for (entry in entries) {
                    request.checkActive()
                    header(entry.header())
                    input.seek(head.offset + entry.offset)
                    copy(input, entry.size ?: 0, buffer, request, data)
                }
            }
        }
    }

    companion object {
        private const val LIMIT = SavedApps.SLOT - SavedApps.BLOCK

        private fun included(name: String) = name.startsWith("Documents/") ||
            name.startsWith("Library/") && SavedTree.key(name.substringAfter('/').substringBefore('/')) != "CACHES"

        private fun encode(body: DataOutputStream.() -> Unit): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use(body)
            return bytes.toByteArray()
        }

        private fun identity(app: SavedApp) = encode {
            writeUTF(app.info.id)
            writeUTF(app.info.release.orEmpty())
            writeUTF(app.info.build.orEmpty())
        }

        private fun copy(file: RandomAccessFile, size: Long, buffer: ByteArray, request: InstallRequest,
                         write: (ByteArray, Int) -> Unit) {
            var left = size
            while (left > 0) {
                request.checkActive()
                val n = minOf(left, buffer.size.toLong()).toInt()
                file.readFully(buffer, 0, n)
                write(buffer, n)
                left -= n
            }
        }

        private fun inspect(disk: File, head: SavedApps.Header, root: String, request: InstallRequest): Tree {
            val tree = Tree(root)
            SavedTree.privateData(disk, head, root, request) { record ->
                val name = record.name.substring(root.length + 1)
                if (name == "Documents" || name == "Library") {
                    if (record.kind == 1) tree.owners[name] = record
                } else if (included(name)) {
                    check(record.kind == 1 || record.kind == 2 || record.kind == 5) { "应用文档或设置包含链接，无法安全备份或替换。" }
                    if (record.kind != 5) tree.add(name, record.size.takeIf { record.kind == 2 }, record.data)
                    tree.remove.add(record)
                }
            }
            check(tree.owners.size == 2) { "应用的 Documents 或 Library 目录缺失。" }
            return tree
        }

        fun export(disk: File, app: SavedApp, cache: File, password: CharArray, request: InstallRequest,
                   checkImage: () -> Unit = {}): DocumentExport {
            val (head, root) = SavedApps.documentTarget(disk, app, request)
            val tree = inspect(disk, head, root, request)
            check(tree.files > 0) { "此应用没有可备份的文档或设置。" }
            val temp = File.createTempFile("backup-", ".part", cache)
            try {
                val input = temp.inputStream()
                try {
                    DataOutputStream(temp.outputStream().buffered()).use { out ->
                        check(temp.delete()) { "无法创建备份副本。" }
                        val cipher = BackupCipher.create(out, password)
                        cipher.write(out, encode {
                            write(identity(app))
                            writeLong(System.currentTimeMillis())
                            writeLong(app.generation)
                        })
                        tree.read(disk, head, request, { cipher.write(out, it) }) { data, n -> cipher.write(out, data, n) }
                        cipher.write(out, byteArrayOf())
                    }
                    check(SavedApps.documentTarget(disk, app, request) == (head to root)) { "备份期间存档已变更。" }
                    checkImage()
                    return DocumentExport(app, tree.files, tree.bytes, input)
                } catch (error: Throwable) {
                    input.close()
                    throw error
                }
            } finally {
                temp.delete()
            }
        }

        fun prepare(disk: File, app: SavedApp, cache: File, input: InputStream, password: CharArray,
                    request: InstallRequest): AppBackup {
            request.checkActive()
            val temp = File.createTempFile("restore-", ".part", cache)
            val file = try { RandomAccessFile(temp, "rw") } finally { temp.delete() }
            try {
                check(!temp.exists()) { "无法创建恢复副本。" }
                val stream = DataInputStream(input.buffered())
                val cipher = BackupCipher.open(stream, password)
                val metadata = cipher.read(stream, 4096)
                val expected = identity(app)
                require(metadata.size == expected.size + 16 && metadata.copyOf(expected.size).contentEquals(expected)) {
                    "备份的应用标识、版本或构建号与当前应用不一致。"
                }
                val info = DataInputStream(metadata.inputStream(expected.size, 16))
                val created = info.readLong()
                val generation = info.readLong()
                require(created > 0 && generation > 0 && info.read() == -1) { "备份信息无效。" }
                val (head, root) = SavedApps.documentTarget(disk, app, request)
                val tree = Tree(root)
                val digest = MessageDigest.getInstance("SHA-256")
                while (true) {
                    request.checkActive()
                    val header = cipher.read(stream, 4096)
                    if (header.isEmpty()) break
                    val meta = DataInputStream(header.inputStream())
                    val name = meta.readUTF()
                    val length = meta.readLong()
                    require(length >= -1 && meta.read() == -1) { "备份文件记录异常。" }
                    tree.add(name, length.takeIf { it >= 0 })
                    digest.update(header)
                    var left = length
                    while (left > 0) {
                        request.checkActive()
                        val n = minOf(left, BackupCipher.BLOCK.toLong()).toInt()
                        val data = cipher.read(stream, n)
                        require(data.size == n) { "备份文件长度异常。" }
                        file.write(data)
                        digest.update(data)
                        left -= n
                    }
                }
                require(tree.files > 0 && stream.read() == -1) { "备份为空或包含多余数据。" }
                val current = inspect(disk, head, root, request)
                val removed = current.remove.sumOf { SaveEditor.aligned(it.data + it.size) - it.start }
                check(head.size - removed + tree.stored <= LIMIT) { "恢复后将超出 iOS 存档容量。" }
                return AppBackup(app, head, root, file, tree, current, created, generation, digest.digest())
            } catch (error: Throwable) {
                file.close()
                when (error) {
                    is GeneralSecurityException -> throw IllegalArgumentException("备份密码错误或文件已损坏。", error)
                    is EOFException -> throw IllegalArgumentException("备份文件不完整。", error)
                    else -> throw error
                }
            }
        }
    }
}
