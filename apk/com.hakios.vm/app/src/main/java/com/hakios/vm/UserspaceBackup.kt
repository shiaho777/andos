package com.hakios.vm

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.security.GeneralSecurityException

internal class UserspaceBackup private constructor(
    val bundle: String, val created: Long, private val contents: RandomAccessFile,
    private val incoming: Tree, private val original: Tree
) : Closeable {
    val count get() = incoming.files
    val bytes get() = incoming.bytes
    val replaced get() = original.files
    val replacedBytes get() = original.bytes

    override fun close() = contents.close()

    fun restore(storage: UserspaceStorage, request: InstallRequest) {
        val home = storage.home(bundle)
        contents.seek(0)
        storage.replaceHome(bundle, request) { stage ->
            check(stage.toFile().usableSpace >= bytes + (16L shl 20)) { "恢复应用数据的可用空间不足。" }
            val buffer = ByteArray(BackupCipher.BLOCK)
            for (entry in incoming.entries) {
                request.checkActive()
                val target = stage.resolve(entry.name)
                if (entry.size < 0) {
                    Files.createDirectory(target)
                } else {
                    Files.newOutputStream(target, CREATE_NEW).use { output ->
                        var left = entry.size
                        while (left > 0) {
                            request.checkActive()
                            val n = minOf(left, buffer.size.toLong()).toInt()
                            contents.readFully(buffer, 0, n)
                            output.write(buffer, 0, n)
                            left -= n
                        }
                    }
                }
            }
            check(snapshot(home, request).unchanged(original)) { "应用数据已更改，请重新核对后再恢复。" }
        }
    }

    private data class Entry(val name: String, val size: Long, val key: Any? = null, val modified: Long = 0)

    private class Tree {
        val entries = mutableListOf<Entry>()
        private val names = mutableSetOf<String>()
        private val folders = mutableSetOf("")
        private var pathBytes = 0
        var files = 0
        var bytes = 0L
        var homeKey: Any? = null

        fun unchanged(other: Tree) = homeKey == other.homeKey &&
            entries.sortedBy { it.name } == other.entries.sortedBy { it.name }

        fun add(entry: Entry) {
            val name = entry.name
            val parts = name.split('/')
            val encoded = name.toByteArray()
            pathBytes += encoded.size
            require(entries.size < 65534 && pathBytes <= (16 shl 20) && encoded.size <= 1000 &&
                parts.size <= 32 && parts.all { it.isNotEmpty() && it != "." && it != ".." && it.toByteArray().size <= 255 } &&
                name.none { it.isISOControl() || it == '\\' || it == '\uFFFD' } &&
                encoded.decodeToString() == name && !excluded(name) &&
                name.substringBeforeLast('/', "") in folders && names.add(name) &&
                (name !in reserved || entry.size == -1L)) { "无 KVM 备份路径无效、重复或超出限制。" }
            if (entry.size == -1L) folders.add(name) else {
                require(entry.size in 0..(LIMIT - bytes)) { "应用备份过大或文件大小异常。" }
                bytes += entry.size
                files++
            }
            entries.add(entry)
        }
    }

    companion object {
        private const val FORMAT = "HakiOS.Userspace.1"
        private const val LIMIT = 8L shl 30
        private val reserved = setOf("Documents", "Library", "Library/Preferences", "Library/Application Support")

        private fun excluded(name: String) = name == "Library/Caches" || name.startsWith("Library/Caches/") ||
            name == "tmp" || name.startsWith("tmp/")

        private fun snapshot(home: Path, request: InstallRequest): Tree {
            val tree = Tree()
            if (Files.notExists(home, NOFOLLOW_LINKS)) return tree
            Files.walkFileTree(home, object : SimpleFileVisitor<Path>() {
                private fun visit(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                    request.checkActive()
                    val name = home.relativize(path).toString()
                    if (excluded(name)) return FileVisitResult.SKIP_SUBTREE
                    require(attrs.isDirectory || attrs.isRegularFile) { "应用数据包含链接或特殊文件，无法安全处理。" }
                    tree.add(Entry(name, if (attrs.isDirectory) -1L else attrs.size(), attrs.fileKey(),
                        attrs.lastModifiedTime().toMillis()))
                    return FileVisitResult.CONTINUE
                }

                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != home) return visit(dir, attrs)
                    tree.homeKey = attrs.fileKey()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes) = visit(file, attrs)
            })
            return tree
        }

        private fun encode(write: DataOutputStream.() -> Unit): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use(write)
            return bytes.toByteArray()
        }

        fun export(storage: UserspaceStorage, bundle: String, title: String, cache: File,
                   password: CharArray, request: InstallRequest): PreparedExport {
            val home = storage.home(bundle)
            val tree = snapshot(home, request)
            check(tree.files > 0) { "此应用没有可备份的数据。" }
            val temp = File.createTempFile("userspace-", ".backup", cache)
            try {
                val input = temp.inputStream()
                try {
                    DataOutputStream(temp.outputStream().buffered()).use { output ->
                        check(temp.delete())
                        val cipher = BackupCipher.create(output, password)
                        cipher.write(output, encode {
                            writeUTF(FORMAT)
                            writeUTF(bundle)
                            writeLong(System.currentTimeMillis())
                        })
                        val buffer = ByteArray(BackupCipher.BLOCK)
                        for (entry in tree.entries) {
                            request.checkActive()
                            cipher.write(output, encode {
                                writeUTF(entry.name)
                                writeLong(entry.size)
                            })
                            if (entry.size < 0) continue
                            DataInputStream(Files.newInputStream(home.resolve(entry.name), NOFOLLOW_LINKS)).use { file ->
                                var left = entry.size
                                while (left > 0) {
                                    request.checkActive()
                                    val n = minOf(left, buffer.size.toLong()).toInt()
                                    file.readFully(buffer, 0, n)
                                    cipher.write(output, buffer, n)
                                    left -= n
                                }
                                check(file.read() == -1) { "应用文件在备份时发生变化。" }
                            }
                        }
                        cipher.write(output, byteArrayOf())
                    }
                    check(snapshot(home, request).unchanged(tree)) { "应用数据在备份时发生变化。" }
                    return PreparedExport(title, tree.files, tree.bytes, input)
                } catch (failure: Throwable) {
                    input.close()
                    throw failure
                }
            } finally {
                temp.delete()
            }
        }

        fun inspect(storage: UserspaceStorage, bundle: String, cache: File, source: InputStream,
                    password: CharArray, request: InstallRequest): UserspaceBackup {
            val temp = File.createTempFile("userspace-", ".restore", cache)
            try {
                val contents = RandomAccessFile(temp, "rw")
                try {
                    check(temp.delete())
                    val input = DataInputStream(source.buffered())
                    val cipher = BackupCipher.open(input, password)
                    val metadata = DataInputStream(cipher.read(input, 4096).inputStream())
                    require(metadata.readUTF() == FORMAT && metadata.readUTF() == bundle) {
                        "请使用同一应用标识的无 KVM 备份。"
                    }
                    val created = metadata.readLong()
                    require(created > 0 && metadata.read() == -1) { "备份信息异常。" }
                    val tree = Tree()
                    while (true) {
                        request.checkActive()
                        val raw = cipher.read(input, 4096)
                        if (raw.isEmpty()) break
                        val header = DataInputStream(raw.inputStream())
                        val entry = Entry(header.readUTF(), header.readLong())
                        require(header.read() == -1) { "备份目录记录异常。" }
                        tree.add(entry)
                        var left = entry.size
                        while (left > 0) {
                            request.checkActive()
                            val n = minOf(left, BackupCipher.BLOCK.toLong()).toInt()
                            val block = cipher.read(input, n)
                            require(block.size == n) { "备份文件长度异常。" }
                            contents.write(block)
                            left -= n
                        }
                    }
                    require(tree.files > 0 && input.read() == -1) { "备份为空或包含额外数据。" }
                    return UserspaceBackup(bundle, created, contents, tree, snapshot(storage.home(bundle), request))
                } catch (failure: Throwable) {
                    contents.close()
                    if (failure is GeneralSecurityException) throw IllegalArgumentException("备份密码错误或文件已损坏。", failure)
                    throw failure
                }
            } finally {
                temp.delete()
            }
        }
    }
}
