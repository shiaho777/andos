package com.hakios.vm

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal data class IpaInfo(val id: String, val name: String, val release: String?, val minimumOS: String?,
                           val build: String? = null, val requiresMetal: Boolean = false,
                           val unsupportedPlatform: String? = null, val libraryCount: Int = 0,
                           val libraryIssue: String? = null, val minimumLibrary: String? = null,
                           val prefersMetal: Boolean = false, val encrypted: Boolean = false) {
    val metalLabel get() = when {
        requiresMetal -> "需要 Metal"
        prefersMetal -> "建议 Metal"
        else -> null
    }

    val version get() = release ?: build
    val versionText get() = listOfNotNull(release?.let { "版本 $it" }, build?.let { "构建 $it" })
        .joinToString(" · ").ifEmpty { "版本未知" }

    val compatibilityNote: String? get() {
        if (unsupportedPlatform != null) return "主程序面向 $unsupportedPlatform，无法安装到 iOS。仅可传入临时目录。"
        val version = if ((compareVersions(minimumOS, "16.5") ?: 0) > 0) {
            val source = minimumLibrary?.let { "依赖库「$it」" } ?: "应用"
            "${source}至少需要 iOS $minimumOS，在 iOS 16.5 上可能无法安装或打开。"
        } else null
        val protection = if (encrypted) "程序或依赖库标记为加密，当前环境无法提供商店授权。请使用开发者提供的可直接运行版本。" else null
        return listOfNotNull(protection, libraryIssue, version).joinToString("\n").ifEmpty { null }
    }

    fun checkPlatform() {
        check(unsupportedPlatform == null) { checkNotNull(compatibilityNote) }
    }

    companion object {
        fun parse(fields: Map<String, String>): IpaInfo {
            require(fields["CFBundlePackageType"] == "APPL") { "请选择 iOS 应用包。" }
            val id = fields["CFBundleIdentifier"].orEmpty()
            require(id.length in 1..200 && id.split('.').all { it.matches(Regex("[A-Za-z0-9-]+")) }) {
                "应用标识符无效。"
            }
            fun label(key: String) = fields[key]?.trim()?.takeIf { text ->
                text.length in 1..128 && text.none { it.isISOControl() || it.category == CharCategory.FORMAT }
            }
            return IpaInfo(id, label("CFBundleDisplayName") ?: label("CFBundleName") ?: id,
                label("CFBundleShortVersionString"), label("MinimumOSVersion"), label("CFBundleVersion"),
                fields[IpaPlist.CAPABILITIES] == "metal")
        }
    }
}

private class IpaWriteBudget(private val destination: File, private val available: (File) -> Long) {
    private var remaining = 0L

    fun checkSpace(bytes: Long) {
        val free = available(destination)
        val usable = free - (8L shl 20)
        check(usable >= bytes) {
            "存储空间不足。写入 IPA 还需至少 ${(bytes - usable + 1048575) shr 20} MiB，请释放空间后重试。"
        }
        remaining = minOf(usable, 1L shl 20)
    }

    fun consume(count: Int) {
        if (count > remaining) checkSpace(count.toLong())
        remaining -= count
    }
}

internal class IpaLibrary(private val folder: File, private val available: (File) -> Long = { it.usableSpace }) {
    internal data class Item(val file: File, val info: IpaInfo?, val bytes: Long, val key: Any?, val modified: Long,
                             val expanded: Long? = null, val payload: Long? = null)
    internal data class Bundle(val info: IpaInfo, val directory: String, val executable: String,
                               val expanded: Long, val payload: Long)

    inner class Pending internal constructor(private val temp: File, private val bundle: Bundle,
                                            val sha256: String, val previous: Item?) : AutoCloseable {
        val info = bundle.info
        val bytes = temp.length()

        private fun checkStaged(expectedId: String, expectedDigest: String, request: InstallRequest) {
            require(info.id == expectedId && sha256 == expectedDigest) { "用户空间应用包与构建记录不匹配。" }
            check(temp.length() == bytes && temp.inputStream().use { IpaTransfer.hash(it) { request.cancelled }.hex() } == sha256) {
                "用户空间应用包已变化。"
            }
        }

        fun unpackImported(root: File, store: IpaLibrary, selected: IpaSelection, trustedDigest: String,
                           request: InstallRequest = InstallRequest()): String {
            checkStaged(selected.id, trustedDigest, request)
            return stageSelected(store, selected, request).use { candidate ->
                require(matchesContents(candidate) { request.cancelled }) { "该 IPA 的文件与已验证的示例版本不同，无法在无 KVM 模式下运行。" }
                candidate.unpackForUserspace(root, info.id, selected.sha256, request)
            }
        }

        internal fun matchesContents(candidate: Pending, cancelled: () -> Boolean = { false }) =
            matchesContents(candidate.temp, cancelled)

        internal fun matchesContents(candidate: File, cancelled: () -> Boolean): Boolean {
            fun ZipFile.hash(entry: ZipEntry) = getInputStream(entry).use { IpaTransfer.hash(it, cancelled) }

            ZipFile(temp).use { trusted ->
                ZipFile(candidate).use { imported ->
                    return trusted.size() == imported.size() && trusted.entries().asSequence().all { entry ->
                        val other = imported.getEntry(entry.name) ?: return@all false
                        other.name == entry.name && other.size == entry.size &&
                            trusted.hash(entry).contentEquals(imported.hash(other))
                    }
                }
            }
        }

        fun unpackForUserspace(root: File, expectedId: String, expectedDigest: String,
                               request: InstallRequest = InstallRequest()): String {
            info.checkPlatform()
            checkStaged(expectedId, expectedDigest, request)
            val prefix = "Payload/${bundle.directory}/"
            val path = "Applications/${bundle.directory}"
            val output = root.resolve(path)
            check(output.mkdirs()) { "无法创建临时应用目录。" }
            try {
                val budget = IpaWriteBudget(output, available)
                budget.checkSpace(bundle.payload)
                val buffer = ByteArray(128 * 1024)
                ZipFile(temp).use { zip ->
                    for (entry in zip.entries()) {
                        request.checkActive()
                        if (!entry.name.startsWith(prefix)) continue
                        val name = entry.name.removePrefix(prefix)
                        if (name.isEmpty()) continue
                        val target = output.resolve(name).normalize()
                        require(target.startsWith(output) && target != output) { "用户空间应用包路径无效。" }
                        if (entry.isDirectory) {
                            check(target.isDirectory || target.mkdirs())
                        } else {
                            val parent = checkNotNull(target.parentFile)
                            check(parent.isDirectory || parent.mkdirs())
                            zip.getInputStream(entry).use { input ->
                                Files.newOutputStream(target.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { out ->
                                    var bytes = 0L
                                    while (true) {
                                        request.checkActive()
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        bytes += count
                                        check(bytes <= entry.size)
                                        budget.consume(count)
                                        out.write(buffer, 0, count)
                                    }
                                    check(bytes == entry.size)
                                }
                            }
                        }
                    }
                }
                return "/$path/${bundle.executable}"
            } catch (error: Throwable) {
                output.deleteRecursively()
                throw error
            }
        }

        internal fun validate(): File {
            val target = target(info.id)
            check(temp in active && temp.length() == bytes) { "临时文件已失效，请重新选择。" }
            check(if (previous == null) !target.exists() else unchanged(previous)) { "应用包已变更，请重新导入。" }
            return target
        }

        internal fun publish() {
            val target = target(info.id)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            active.remove(temp)
        }

        fun save(): Unit = locked {
            validate()
            publish()
        }

        override fun close() {
            synchronized(lock) { if (active.remove(temp)) temp.delete() }
        }
    }

    private val journal = IpaImportJournal(folder)

    private inline fun <T> locked(action: () -> T): T = synchronized(lock) {
        journal.recover()
        action()
    }

    inner class Import internal constructor(val entries: List<Pending>) : AutoCloseable {
        fun save() {
            if (entries.size == 1) return entries.single().save()
            locked {
                journal.publish(entries.map { it.validate() }) { i -> entries[i].publish() }
            }
        }

        override fun close() = entries.forEach { it.close() }
    }

    fun prepareImport(count: Int, request: InstallRequest, open: (Int) -> InputStream,
                      fileName: (Int) -> String? = { null },
                      progress: (Int, Long) -> Unit = { _, _ -> }): Import {
        require(count in 1..InstallBatch.LIMIT) { "一次最多导入 ${InstallBatch.LIMIT} 个 IPA。" }
        val entries = mutableListOf<Pending>()
        val ids = mutableSetOf<String>()
        try {
            for (index in 0 until count) {
                request.checkActive()
                try {
                    progress(index, 0)
                    open(index).use { input ->
                        entries.add(prepare(input, request) { bytes -> progress(index, bytes) })
                    }
                    val id = entries.last().info.id
                    require(ids.add(id.lowercase())) { "同一批中有多个 $id，请只选一个版本。" }
                } catch (error: Exception) {
                    if (count == 1 || error is InterruptedIOException) throw error
                    val reason = when (error) {
                        is SecurityException -> "没有文件读取权限。"
                        is java.util.zip.ZipException -> "文件损坏或压缩格式不受支持。"
                        is IOException -> "无法读写文件，请检查文件和可用空间。"
                        is IllegalArgumentException, is IllegalStateException -> error.message
                        else -> null
                    }
                    val name = runCatching { fileName(index) }.getOrNull()?.trim()?.takeIf { text ->
                        text.length in 1..128 && text.none { it.isISOControl() || it.category == CharCategory.FORMAT }
                    }?.let { "「$it」" }.orEmpty()
                    throw IllegalStateException("第 ${index + 1}/$count 项${name}检查失败。${reason ?: "无法读取 IPA。"}未导入任何应用包。", error)
                }
            }
            request.checkActive()
            return Import(entries.toList())
        } catch (error: Throwable) {
            entries.forEach { it.close() }
            throw error
        }
    }

    private fun target(id: String) = File(folder, "${id.lowercase()}.ipa")

    private fun item(file: File, icons: IpaArtwork? = null): Item {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        val bundle = runCatching { inspect(file, null, icons) }.getOrNull()?.takeIf { target(it.info.id) == file }
        return Item(file, bundle?.info, attrs.size(), attrs.fileKey(), attrs.lastModifiedTime().toMillis(),
            bundle?.expanded, bundle?.payload)
    }

    private fun unchanged(item: Item): Boolean {
        if (item.file.parentFile != folder || !item.file.isFile) return false
        val attrs = Files.readAttributes(item.file.toPath(), BasicFileAttributes::class.java)
        return attrs.fileKey() == item.key && attrs.size() == item.bytes && attrs.lastModifiedTime().toMillis() == item.modified
    }

    fun items(icons: IpaArtwork? = null): List<Item> = locked {
        if (!folder.exists()) return emptyList()
        val files = checkNotNull(folder.listFiles()) { "无法读取应用包目录。" }
        files.filter { it.name.endsWith(".part") && it !in active }.forEach { it.delete() }
        files.filter { it.isFile && it.extension == "ipa" }.map { item(it, icons) }.sortedBy { it.info?.name }
    }

    fun remove(item: Item) = locked {
        check(unchanged(item) && item.file.delete()) { "应用包已变更或无法删除，请刷新后重试。" }
    }

    fun select(item: Item, install: Boolean = false, cancelled: () -> Boolean): IpaSelection {
        val info = checkNotNull(item.info)
        if (install) info.checkPlatform()
        require(!install || !info.id.startsWith("com.apple.", ignoreCase = true)) { "不能覆盖系统应用。" }
        val source = locked {
            check(unchanged(item)) { "应用包已变更，请刷新后重试。" }
            item.file.inputStream()
        }
        return source.use {
            val bytes = if (install) checkNotNull(item.expanded) { "应用包展开大小未知，请重新导入。" } else null
            IpaSelection(info.id, IpaTransfer.hash(it, cancelled).hex(), bytes, requiresMetal = info.requiresMetal,
                prefersMetal = info.prefersMetal)
        }
    }

    private fun checkedFile(selection: IpaSelection, cancelled: () -> Boolean): File {
        val file = locked {
            target(selection.id).also {
                check(it.parentFile == folder && it.isFile) { "所选 IPA 已删除，请重新选择。" }
            }
        }
        if (selection.install) {
            val info = inspect(file, null) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
            }.info
            check(info.id == selection.id) { "所选 IPA 已变更，请重新选择。" }
            info.checkPlatform()
        }
        return file
    }

    fun serve(selection: IpaSelection, disk: File, cancelled: () -> Boolean): IpaTransfer =
        IpaTransfer.open(disk, checkedFile(selection, cancelled), selection.sha256, selection.takeIf { it.install }, cancelled)

    fun serveBatch(batch: InstallBatch, state: QemuState, cancelled: () -> Boolean): IpaTransfer {
        val image = state.image.sha256
        val inventory = AppInventory(image, SavedApps.read(state.disk, image, cancelled))
        val files = batch.items.map { selection ->
            try {
                checkNotNull(selection.plan).verify(inventory, selection.id)
                checkedFile(selection, cancelled)
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                throw IllegalStateException("${selection.id} · 无法读取 IPA，请重新导入。", e)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("${selection.id} · ${e.message}", e)
            } catch (e: IllegalStateException) {
                throw IllegalStateException("${selection.id} · ${e.message}", e)
            }
        }
        state.image.checkUnchanged()
        return IpaTransfer.openBatch(state.disk, files, batch, cancelled)
    }

    private fun stageSelected(store: IpaLibrary, selected: IpaSelection, request: InstallRequest): Pending {
        require(!selected.install)
        val source = store.locked {
            val saved = store.target(selected.id)
            check(saved.parentFile == store.folder && saved.isFile) { "所选 IPA 已删除，请重新选择。" }
            saved.inputStream()
        }
        val staged = source.use { prepare(it, request) }
        if (staged.sha256 != selected.sha256 || staged.info.id != selected.id) {
            staged.close()
            throw IllegalArgumentException("所选 IPA 已变更，请重新选择。")
        }
        return staged
    }

    fun unpackDeveloper(root: File, store: IpaLibrary, selected: IpaSelection, app: WindowApp,
                        request: InstallRequest = InstallRequest()): String {
        val digest = app.verifyDeveloper(selected)
        return stageSelected(store, selected, request).use { it.unpackForUserspace(root, app.bundle, digest, request) }
    }

    fun prepare(input: InputStream, request: InstallRequest, progress: (Long) -> Unit = {}): Pending {
        val temp = locked {
            check(folder.isDirectory || folder.mkdirs()) { "无法创建应用包目录。" }
            File.createTempFile("ipa-", ".part", folder).also { active.add(it) }
        }
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            request.checkActive()
            val source = input.buffered()
            source.mark(4)
            require(source.read() == 0x50 && source.read() == 0x4b && source.read() == 3 && source.read() == 4) {
                "请选择 IPA 文件。系统镜像请从主页面安装。"
            }
            source.reset()
            temp.outputStream().use { output ->
                val budget = IpaWriteBudget(folder, available)
                val buffer = ByteArray(128 * 1024)
                var size = 0L
                while (true) {
                    request.checkActive()
                    val n = source.read(buffer)
                    if (n == -1) break
                    size += n
                    require(size <= MAX_BYTES) { "单个 IPA 不能超过 2 GiB。" }
                    budget.consume(n)
                    output.write(buffer, 0, n)
                    hash.update(buffer, 0, n)
                    progress(size)
                }
                output.fd.sync()
            }
            request.checkActive()
            val bundle = inspect(temp, request)
            request.checkActive()
            val old = locked { target(bundle.info.id).takeIf { it.exists() }?.let { item(it) } }
            return Pending(temp, bundle, hash.digest().hex(), old)
        } catch (error: Throwable) {
            synchronized(lock) { active.remove(temp) }
            temp.delete()
            throw error
        }
    }

    private fun inspect(file: File, request: InstallRequest?, icons: IpaArtwork? = null, checkActive: () -> Unit = { request?.checkActive() }): Bundle {
        val error = "请选择包含一个 Payload/*.app 的有效 IPA 文件。"
        checkZipDirectory(file, 50000)
        ZipFile(file).use { zip ->
            val apps = mutableSetOf<String>()
            val names = mutableSetOf<String>()
            var total = 0L
            var payload = 0L
            for (entry in zip.entries()) {
                checkActive()
                val path = entry.name.removeSuffix("/")
                require(path.length <= 1024 && '\\' !in path && '\u0000' !in path &&
                    path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                    names.add(path)) { "应用包里有重复或不安全的路径。" }
                require(entry.size in 0..MAX_BYTES - total) { "应用包展开后不能超过 2 GiB。" }
                if (path.startsWith("Payload/")) {
                    val app = path.removePrefix("Payload/").substringBefore('/')
                    if (app.endsWith(".app")) {
                        apps.add(app)
                        if (!entry.isDirectory) payload += entry.size
                    }
                }
                total += entry.size
            }
            val bundle = apps.singleOrNull()
            require(bundle != null && bundle.length > 4) { error }
            val app = "Payload/$bundle/"
            val plist = requireNotNull(zip.getEntry(app + "Info.plist")) { error }
            require(plist.size in 1..1048576) { "Info.plist 大小无效。" }
            val bytes = ByteArray(plist.size.toInt())
            DataInputStream(zip.getInputStream(plist)).use { it.readFully(bytes) }
            val fields = IpaPlist.read(bytes)
            val parsed = IpaInfo.parse(fields)
            val hasShaders = !parsed.requiresMetal && names.asSequence()
                .filter { it.startsWith(app) && MetalUsage.library(it.substring(app.length)) }
                .take(64).any { name ->
                    checkActive()
                    val shader = zip.getEntry(name)
                    shader != null && shader.size >= 4 && zip.getInputStream(shader).use {
                        MetalUsage.signature(name, DataInputStream(it).readInt(), shader.size)
                    }
                }
            val info = parsed.copy(prefersMetal = hasShaders)
            val exe = fields["CFBundleExecutable"].orEmpty()
            val binary = zip.getEntry(app + exe)
            require(exe.isNotBlank() && '/' !in exe && '\\' !in exe && binary != null &&
                !binary.isDirectory && binary.size >= 32) { "找不到有效的应用主程序。" }
            val checked = IpaDependencies(zip, app, checkActive).inspect(info, binary)
            if (request != null) {
                val buffer = ByteArray(64 * 1024)
                for (entry in zip.entries()) verify(zip, entry, buffer, request)
            }
            if (icons != null) runCatching { icons.collect(file, zip, app, names, bytes) }
            return Bundle(checked, bundle, exe, total, payload)
        }
    }

    private fun verify(zip: ZipFile, entry: ZipEntry, buffer: ByteArray, request: InstallRequest) {
        val crc = CRC32()
        var length = 0L
        zip.getInputStream(entry).use { source ->
            while (true) {
                request.checkActive()
                val n = source.read(buffer)
                if (n < 0) break
                length += n
                require(length <= entry.size) { "文件大小超出应用包声明的长度。" }
                crc.update(buffer, 0, n)
            }
        }
        require(length == entry.size && crc.value == entry.crc) { "应用包校验失败，请重新获取文件。" }
    }

    private companion object {
        const val MAX_BYTES = 2L * 1024 * 1024 * 1024
        val lock = Any()
        val active = mutableSetOf<File>()
    }
}

internal fun checkZipDirectory(file: File, limit: Int) {
    val tail = ByteArray(minOf(file.length(), 65557).toInt())
    RandomAccessFile(file, "r").use { it.seek(file.length() - tail.size); it.readFully(tail) }
    val data = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
    val pos = (tail.size - 22 downTo 0).firstOrNull {
        data.getInt(it) == 0x06054b50 && (data.getShort(it + 20).toInt() and 65535) == tail.size - it - 22
    } ?: throw IllegalArgumentException("文件不是完整的 ZIP 压缩包。")
    require((data.getShort(pos + 10).toInt() and 65535) in 1..limit &&
        data.getInt(pos + 12) in 1..16 * 1024 * 1024) { "压缩包目录太大或使用了不支持的 ZIP 格式。" }
}
