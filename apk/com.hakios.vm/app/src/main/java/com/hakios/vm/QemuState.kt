package com.hakios.vm

import java.io.File
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }

internal class SystemImage(val file: File, progress: ((Long) -> Unit)? = null, cancelled: () -> Boolean = { false }) {
    private val original = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    val sha256: String
    val legacyName: String

    init {
        val hash = MessageDigest.getInstance("SHA-256")
        val uuid = ByteArray(16)
        RandomAccessFile(file, "r").use { source ->
            source.seek(72)
            source.readFully(uuid)
            source.seek(0)
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val count = source.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
                progress?.invoke(source.filePointer)
            }
            check(source.filePointer == original.size()) { "系统镜像长度已变化，请重试" }
        }
        checkUnchanged()
        sha256 = hash.digest().hex()
        legacyName = "ios-${uuid.hex()}-${original.size()}.state"
    }

    fun checkUnchanged() {
        val current = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        check(original.fileKey() == current.fileKey() && original.size() == current.size() &&
            original.lastModifiedTime() == current.lastModifiedTime()) { "系统镜像已变化，请重新启动" }
    }
}

internal class LegacyStateFound(val sha256: String) : Exception("发现旧版 iOS 数据盘")
internal data class LegacyDecision(val sha256: String, val copyData: Boolean)

internal class MetalSessionLost(state: QemuState, cause: MetalDisconnected) : Exception(cause.message.orEmpty() + state.saveWarning(), cause) {
    private val image = state.image.sha256
    private val disk = state.disk
    private val original = attributes()

    private fun attributes() = Files.readAttributes(disk.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    fun reopen(directory: File, system: SystemImage, cancelled: () -> Boolean = { false }): QemuState {
        check(system.sha256 == image && QemuState.path(directory, image) == disk) { "系统镜像已切换，无法恢复原会话。" }
        check(disk.isFile) { "找不到原 iOS 数据盘，已取消重启。" }
        val current = attributes()
        check(original.isRegularFile && current.isRegularFile && current.size() == QemuState.DISK_BYTES &&
            current.size() == original.size() && current.fileKey() == original.fileKey() &&
            current.lastModifiedTime() == original.lastModifiedTime()) { "原 iOS 数据盘已变化，已取消重启。" }
        if (cancelled()) throw InterruptedIOException()
        return QemuState(directory, system, cancelled = cancelled)
    }
}

internal class QemuState(directory: File, val image: SystemImage, decision: LegacyDecision? = null,
                         cancelled: () -> Boolean = { false }) {
    val disk: File
    var app: AppSession? = null
        private set

    val ipa get() = app as? IpaTransfer

    fun <T> withTransfer(transfer: AppSession?, launch: () -> T): T = transfer.use {
        app = it
        try {
            launch()
        } finally {
            app = null
        }
    }
    private var nextSave = 0L

    init {
        image.checkUnchanged()
        check(decision == null || decision.sha256 == image.sha256) { "已切换系统镜像，请重新选择数据盘" }
        disk = path(directory, image.sha256)
        check(directory.isDirectory || directory.mkdirs()) { "无法创建 iOS 数据目录" }
        if (!disk.exists()) {
            val legacy = File(directory, image.legacyName)
            if (legacy.exists() && decision == null) throw LegacyStateFound(image.sha256)
            val temporary = File(directory, "ios-v2.state.part")
            Files.deleteIfExists(temporary.toPath())
            try {
                RandomAccessFile(temporary, "rw").use { output ->
                    output.setLength(DISK_BYTES)
                    if (decision?.copyData == true) copyLegacy(legacy, output, cancelled)
                    output.fd.sync()
                }
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
                image.checkUnchanged()
                check(temporary.renameTo(disk)) { "无法创建 iOS 数据磁盘" }
            } finally {
                temporary.delete()
            }
        }
        check(disk.length() == DISK_BYTES) { "iOS 数据磁盘大小无效" }
        RandomAccessFile(disk, "rw").use { it.write(ByteArray(4096)) }
    }

    private fun copyLegacy(legacy: File, output: RandomAccessFile, cancelled: () -> Boolean) {
        RandomAccessFile(legacy, "r").use { source ->
            check(source.length() == DISK_BYTES) { "旧版数据盘大小无效，原文件已保留" }
            val buffer = ByteArray(1024 * 1024)
            val zero = ByteArray(buffer.size)
            source.seek(4096)
            while (source.filePointer < DISK_BYTES) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
                source.readFully(buffer)
                if (!buffer.contentEquals(zero)) {
                    output.seek(source.filePointer - buffer.size)
                    output.write(buffer)
                }
            }
        }
    }

    enum class SaveStatus { Pending, Saved, Failed }

    fun requestSave(): Long {
        val request = ++nextSave
        RandomAccessFile(disk, "rw").use {
            it.seek(REQUEST_OFFSET)
            it.writeLong(java.lang.Long.reverseBytes(request))
        }
        return request
    }

    fun saveWarning(): String {
        if (nextSave == 0L) return ""
        return when (runCatching { saveStatus(nextSave) }.getOrNull()) {
            SaveStatus.Saved -> ""
            SaveStatus.Failed -> "最近一次保存失败。"
            else -> "最近一次保存未收到确认，重启时将校验存档。"
        }
    }

    fun saveStatus(request: Long): SaveStatus = RandomAccessFile(disk, "r").use { file ->
        file.seek(REPLY_OFFSET)
        if (java.lang.Long.reverseBytes(file.readLong()) != request) return@use SaveStatus.Pending
        when (file.readUnsignedByte()) {
            SAVED -> SaveStatus.Saved
            FAILED -> SaveStatus.Failed
            else -> SaveStatus.Pending
        }
    }

    companion object {
        fun path(directory: File, image: String) = File(directory, "ios-v2-$image.state")
        const val DISK_BYTES = 4096L + 4L * 1024 * 1024 * 1024
        const val REQUEST_OFFSET = 512L
        const val REPLY_OFFSET = 1024L
        const val SAVED = 2
        const val FAILED = 3
    }
}
