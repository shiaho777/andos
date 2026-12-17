package com.hakios.vm

import java.io.DataInputStream
import java.io.File
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream

internal sealed interface AppAction {
    val launchId: String? get() = when (this) {
        is IpaSelection -> id.takeIf { openAfterInstall }
        is SavedAppAction -> id.takeIf { operation == AppOperation.OPEN }
        is InstallBatch -> openTarget?.id
    }
    val metalAppId: String? get() = when (this) {
        is IpaSelection -> id.takeIf { openAfterInstall && (requiresMetal || prefersMetal) }
        is SavedAppAction -> id.takeIf { operation == AppOperation.OPEN && (requiresMetal || prefersMetal) }
        is InstallBatch -> openTarget?.takeIf { it.requiresMetal || it.prefersMetal }?.id
    }
    val metalSuggested: Boolean get() = when (this) {
        is IpaSelection -> prefersMetal && !requiresMetal
        is SavedAppAction -> prefersMetal && !requiresMetal
        is InstallBatch -> openTarget?.metalSuggested == true
    }
    val opensMetalApp get() = metalAppId != null
}

internal enum class AppOperation(val command: String, val label: String) {
    OPEN("HKOPEN01", "打开"), REMOVE("HKREMOVE", "卸载")
}

internal data class SavedAppAction(val id: String, val image: String, val generation: Long,
                                   val container: String, val operation: AppOperation,
                                   val requiresMetal: Boolean = false, val prefersMetal: Boolean = false) : AppAction

internal data class SavedApp(val info: IpaInfo, val image: String, val generation: Long, val container: String) {
    fun request(operation: AppOperation) = SavedAppAction(info.id, image, generation, container, operation, info.requiresMetal, info.prefersMetal)
}

internal object SavedApps {
    internal const val BLOCK = 4096L
    internal const val SLOT = 2L shl 30
    private const val UUID = "[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}"
    private val metadata = Regex("""(mobile/Containers/Data/Application/$UUID)/\.com\.apple\.mobile_container_manager\.metadata\.plist""")
    private val path = Regex("""containers/Bundle/Application/($UUID)/[^/]+\.app/Info\.plist""")
    internal data class Header(val offset: Long, val generation: Long, val size: Long, val entries: Long, val crc: Int)

    internal data class Record(val name: String, val kind: Int, val uid: Int, val gid: Int, val flags: Int,
                               val start: Long, val data: Long, val size: Long, val link: String?)

    private class Snapshot(val head: Header, val apps: List<SavedApp>, val owners: Map<String, String?>,
                           val storage: SaveStorage?, val icons: SavedIcons?)

    fun read(disk: File, image: String, cancelled: () -> Boolean): List<SavedApp> =
        snapshot(disk, image, false, cancelled = cancelled)?.apps.orEmpty()

    fun inventory(disk: File, image: String, icon: ((SavedApp, ByteArray) -> Boolean)? = null,
                  cancelled: () -> Boolean): AppInventory {
        val current = snapshot(disk, image, true, measure = true, icons = icon != null, cancelled = cancelled)
        if (icon != null && current != null) current.icons?.load(disk, current.apps, cancelled, icon)
        return AppInventory(image, current?.apps.orEmpty(), current?.storage)
    }

    fun documents(disk: File, app: SavedApp, cache: File, request: InstallRequest): DocumentExport {
        val (head, root) = documentTarget(disk, app, request)
        return AppDocuments.prepare(app, root, cache) { docs ->
            scan(disk, head, app.image, { request.cancelled }, false, docs)
        }
    }

    fun documentTarget(disk: File, app: SavedApp, request: InstallRequest): Pair<Header, String> {
        val current = checkNotNull(snapshot(disk, app.image, true) { request.cancelled }) { "没有可用的 iOS 存档。" }
        return current.head to current.root(app, "应用或存档已变化，请重新选择。")
    }

    private fun Snapshot.root(app: SavedApp, mismatch: String): String {
        check(AppInventory(app.image, apps).find(app.info.id) == app) { mismatch }
        check(apps.count { it.container.equals(app.container, true) } == 1) { "无法唯一确认应用安装目录。" }
        val roots = owners.filterValues { it.equals(app.info.id, ignoreCase = true) }
        val root = roots.keys.singleOrNull()
        check(root != null && roots[root] == app.info.id) { "无法唯一确认该应用的数据目录。" }
        return root
    }

    fun previousData(disk: File, app: SavedApp, current: Header, root: String, request: InstallRequest): Header {
        val reason = "没有可校验的上一代存档。"
        check(current.generation > 1 && current.generation == app.generation) { reason }
        val head = checkNotNull(headers(disk).singleOrNull {
            it.offset != current.offset && it.generation == current.generation - 1
        }) { reason }
        val prior = try {
            scan(disk, head, app.image, { request.cancelled }, true)
        } catch (_: IllegalArgumentException) {
            error(reason)
        }
        val directory = prior.root(app.copy(generation = head.generation), "上一代没有相同版本和安装目录的应用。")
        check(directory == root) { "应用数据目录已变更，无法恢复。" }
        return head
    }

    private fun snapshot(disk: File, image: String, owners: Boolean, measure: Boolean = false, icons: Boolean = false,
                         cancelled: () -> Boolean): Snapshot? {
        if (!disk.exists()) return null
        val headers = headers(disk)
        for (header in headers.sortedByDescending { it.generation }) {
            try {
                return scan(disk, header, image, cancelled, owners, counter = if (measure) StorageCounter() else null,
                    icons = if (icons) SavedIcons() else null)
            } catch (_: IllegalArgumentException) {
                continue
            }
        }
        check(headers.isEmpty()) { "没有可校验的 iOS 存档，请检查数据盘。" }
        return null
    }

    private fun headers(disk: File): List<Header> {
        check(disk.length() == BLOCK + 2 * SLOT) { "iOS 数据盘大小无效。" }
        var populated = false
        val headers = disk.inputStream().use { input ->
            (0..1).mapNotNull { index ->
                val offset = BLOCK + index * SLOT
                input.channel.position(offset)
                val bytes = ByteArray(56)
                DataInputStream(input).readFully(bytes)
                if (bytes.all { it == 0.toByte() }) return@mapNotNull null
                populated = true
                val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val expected = data.getInt(52)
                data.putInt(52, 0)
                if (String(bytes, 0, 8) != "RDWVAR\u0000\u0000" || data.getInt(8) != 1 || data.getInt(12) != index ||
                    CRC32().apply { update(bytes) }.value.toInt() != expected) return@mapNotNull null
                val size = data.getLong(24)
                val entries = data.getLong(32)
                if (size !in 0..SLOT - BLOCK || entries !in 0..size / 48) return@mapNotNull null
                Header(offset + BLOCK, data.getLong(16), size, entries, data.getInt(48))
            }
        }
        check(!populated || headers.isNotEmpty()) { "没有可校验的 iOS 存档，请检查数据盘。" }
        return headers
    }

    fun visit(disk: File, head: Header, request: InstallRequest, visitor: (Record) -> Unit) {
        scan(disk, head, "", { request.cancelled }, false, visitor = visitor)
    }

    private fun scan(disk: File, head: Header, image: String, cancelled: () -> Boolean,
                     identify: Boolean, docs: AppDocuments? = null, visitor: ((Record) -> Unit)? = null,
                     counter: StorageCounter? = null, icons: SavedIcons? = null): Snapshot =
        disk.inputStream().use { input ->
            input.channel.position(head.offset)
            val crc = CRC32()
            val stream = DataInputStream(CheckedInputStream(input.buffered(256 * 1024), crc))
            val scratch = ByteArray(64 * 1024)
            val entry = ByteBuffer.wrap(scratch).order(ByteOrder.LITTLE_ENDIAN)
            var remaining = head.size
            fun read(bytes: ByteArray, count: Int) {
                require(count >= 0 && count <= remaining)
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
                stream.readFully(bytes, 0, count)
                remaining -= count
            }
            fun consume(size: Long, output: OutputStream? = null) {
                require(size in 0..remaining)
                var left = size
                while (left > 0) {
                    val chunk = minOf(left, scratch.size.toLong()).toInt()
                    read(scratch, chunk)
                    output?.write(scratch, 0, chunk)
                    left -= chunk
                }
            }
            val metal = if (docs == null && visitor == null) MetalUsage(cancelled) else null
            val apps = mutableListOf<SavedApp>()
            val owners = mutableMapOf<String, String?>()
            val ambiguous = mutableSetOf<String>()
            val metadataPaths = mutableMapOf<String, String>()
            repeat(head.entries.toInt()) {
                val start = head.size - remaining
                read(scratch, 48)
                val kind = entry.getInt(0)
                val uid = entry.getInt(8)
                val gid = entry.getInt(12)
                val flags = entry.getInt(16)
                val length = entry.getInt(20)
                val attributes = entry.getInt(24)
                val size = entry.getLong(40)
                require(kind in 1..5 && length in 0..1023 && attributes in 0..4096)
                read(scratch, length)
                val name = if (visitor != null || identify || kind == 2)
                    String(scratch, 0, length, Charsets.UTF_8) else null
                if (name != null && kind == 2) counter?.count(name, size)
                val plist = name?.takeIf { kind == 2 && docs == null && visitor == null && size in 1..1048576 && it.endsWith(".plist") }
                val match = plist?.let(path::matchEntire)
                val root = if (identify && name != null) metadata.matchEntire(name)?.groupValues?.get(1) else null
                repeat(attributes) {
                    read(scratch, 8)
                    val key = entry.getInt(0)
                    val value = entry.getInt(4)
                    require(key >= 0 && value >= 0)
                    consume(key.toLong() + value)
                }
                if (icons != null && name != null) icons.record(name, kind, head.offset + head.size - remaining, size)
                if (visitor != null) {
                    val data = head.size - remaining
                    val link = if (kind == 4) {
                        require(size in 1..1023)
                        read(scratch, size.toInt())
                        String(scratch, 0, size.toInt(), Charsets.UTF_8)
                    } else {
                        consume(size)
                        null
                    }
                    visitor(Record(checkNotNull(name), kind, uid, gid, flags, start, data, size, link))
                } else if (root != null) {
                    val owner = if (plist == null) {
                        consume(size)
                        null
                    } else {
                        val bytes = ByteArray(size.toInt())
                        read(bytes, bytes.size)
                        try {
                            IpaPlist.read(bytes)["MCMMetadataIdentifier"]
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                    }
                    val first = metadataPaths.getOrPut(root.lowercase()) { root }
                    if (first in owners) {
                        owners[first]?.let { ambiguous.add(it.lowercase()) }
                        owner?.let { ambiguous.add(it.lowercase()) }
                        owners[first] = null
                    } else owners[first] = owner
                } else if (match == null) {
                    val prefix = if (name != null && kind == 2) metal?.prefix(name, size) ?: 0 else 0
                    if (prefix > 0) {
                        read(scratch, prefix)
                        metal?.observe(checkNotNull(name), scratch, prefix, size)
                    }
                    consume(size - prefix, if (name != null) docs?.begin(name, size) else null)
                } else {
                    val bytes = ByteArray(size.toInt())
                    read(bytes, bytes.size)
                    val fields = try {
                        IpaPlist.read(bytes)
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    val info = try {
                        fields?.let { IpaInfo.parse(it) }
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    if (info != null && !info.id.startsWith("com.apple.", true)) {
                        val app = SavedApp(info, image, head.generation, match.groupValues[1])
                        apps.add(app)
                        icons?.declare(app, match.value, bytes)
                        metal?.declare(app, match.value, fields?.get("CFBundleExecutable"))
                    }
                }
                consume((8 - (head.size - remaining) % 8) % 8)
            }
            require(remaining == 0L && crc.value.toInt() == head.crc)
            if (ambiguous.isNotEmpty()) owners.entries.removeAll { it.value?.lowercase() in ambiguous }
            if (metal != null) {
                for (i in apps.indices) apps[i] = metal.resolve(apps[i])
            }
            Snapshot(head, apps.sortedBy { it.info.name }, owners, counter?.finish(head, apps, owners), icons)
        }
}
