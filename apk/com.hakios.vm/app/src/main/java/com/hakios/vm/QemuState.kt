package com.hakios.vm

import java.io.File
import java.io.RandomAccessFile

internal class QemuState(directory: File, systemImage: File) {
    val disk: File
    private var nextSave = 0L

    init {
        val identity = RandomAccessFile(systemImage, "r").use { image ->
            val uuid = ByteArray(16)
            image.seek(72)
            image.readFully(uuid)
            uuid.joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        disk = File(directory, "ios-${identity}-${systemImage.length()}.state")
        check(directory.isDirectory || directory.mkdirs()) { "无法创建 iOS 数据目录" }
        if (!disk.exists()) {
            val temporary = File.createTempFile("ios-state-", ".part", directory)
            try {
                RandomAccessFile(temporary, "rw").use { it.setLength(DISK_BYTES) }
                check(temporary.renameTo(disk)) { "无法创建 iOS 数据磁盘" }
            } finally {
                temporary.delete()
            }
        }
        check(disk.length() == DISK_BYTES) { "iOS 数据磁盘大小无效" }
        RandomAccessFile(disk, "rw").use { it.write(ByteArray(4096)) }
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

    fun saveStatus(request: Long): SaveStatus = RandomAccessFile(disk, "r").use { file ->
        file.seek(REPLY_OFFSET)
        if (java.lang.Long.reverseBytes(file.readLong()) != request) return@use SaveStatus.Pending
        when (file.readUnsignedByte()) {
            SAVED -> SaveStatus.Saved
            FAILED -> SaveStatus.Failed
            else -> SaveStatus.Pending
        }
    }

    private companion object {
        const val DISK_BYTES = 4096L + 4L * 1024 * 1024 * 1024
        const val REQUEST_OFFSET = 512L
        const val REPLY_OFFSET = 1024L
        const val SAVED = 2
        const val FAILED = 3
    }
}
