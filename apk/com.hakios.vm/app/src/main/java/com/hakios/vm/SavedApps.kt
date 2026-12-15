package com.hakios.vm

import java.io.DataInputStream
import java.io.File
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream

internal sealed interface AppAction {
    val id: String
}

internal enum class AppOperation(val command: String, val label: String) {
    OPEN("HKOPEN01", "打开"), REMOVE("HKREMOVE", "卸载")
}

internal data class SavedAppAction(override val id: String, val image: String, val generation: Long,
                                   val container: String, val operation: AppOperation) : AppAction

internal data class SavedApp(val info: IpaInfo, val image: String, val generation: Long, val container: String) {
    fun request(operation: AppOperation) = SavedAppAction(info.id, image, generation, container, operation)
}

internal object SavedApps {
    private const val BLOCK = 4096L
    private const val SLOT = 2L shl 30
    private val path = Regex("""containers/Bundle/Application/([0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12})/[^/]+\.app/Info\.plist""")
    private data class Header(val offset: Long, val generation: Long, val size: Long, val entries: Long, val crc: Int)

    fun read(disk: File, image: String, cancelled: () -> Boolean): List<SavedApp> {
        if (!disk.exists()) return emptyList()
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
        for (header in headers.sortedByDescending { it.generation }) {
            try {
                return scan(disk, header, image, cancelled)
            } catch (_: IllegalArgumentException) {
                continue
            }
        }
        check(!populated) { "没有可校验的 iOS 存档，请检查数据盘。" }
        return emptyList()
    }

    private fun scan(disk: File, head: Header, image: String, cancelled: () -> Boolean): List<SavedApp> =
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
            fun discard(size: Long) {
                require(size in 0..remaining)
                var left = size
                while (left > 0) {
                    val chunk = minOf(left, scratch.size.toLong()).toInt()
                    read(scratch, chunk)
                    left -= chunk
                }
            }
            val apps = mutableListOf<SavedApp>()
            repeat(head.entries.toInt()) {
                read(scratch, 48)
                val kind = entry.getInt(0)
                val length = entry.getInt(20)
                val attributes = entry.getInt(24)
                val size = entry.getLong(40)
                require(kind in 1..5 && length in 0..1023 && attributes in 0..4096)
                read(scratch, length)
                val match = if (kind == 2 && size in 1..1048576)
                    path.matchEntire(String(scratch, 0, length, Charsets.UTF_8)) else null
                repeat(attributes) {
                    read(scratch, 8)
                    val key = entry.getInt(0)
                    val value = entry.getInt(4)
                    require(key >= 0 && value >= 0)
                    discard(key.toLong() + value)
                }
                if (match == null) {
                    discard(size)
                } else {
                    val bytes = ByteArray(size.toInt())
                    read(bytes, bytes.size)
                    val info = try {
                        IpaInfo.parse(IpaPlist.read(bytes))
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    if (info != null && !info.id.startsWith("com.apple.", true)) {
                        apps.add(SavedApp(info, image, head.generation, match.groupValues[1]))
                    }
                }
                discard((8 - (head.size - remaining) % 8) % 8)
            }
            require(remaining == 0L && crc.value.toInt() == head.crc)
            apps.sortedBy { it.info.name }
        }
}
