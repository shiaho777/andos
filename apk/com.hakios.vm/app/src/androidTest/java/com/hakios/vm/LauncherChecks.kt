package com.hakios.vm

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

internal fun verifyLauncherChecks(context: Context) {
    val ready = LaunchReadiness(true, null, 0x30000, 4096, 16384, "AVF unavailable")
    check(ready.xnuIssue == null && (ready.iosIssue == null) == BuildConfig.GUEST_GPU)
    check(ready.copy(runtimeAvailable = false).xnuIssue != null)
    check(ready.copy(kvmIssue = "KVM unavailable").iosIssue?.contains("KVM unavailable") == true)
    check(ready.copy(imageBytes = null).iosIssue != null && ready.copy(imageBytes = null).xnuIssue == null)
    check(ready.copy(gles = 0x20000).iosIssue != null)

    val directory = Files.createTempDirectory(context.cacheDir.toPath(), "launcher-check-").toFile()
    val isolated = object : ContextWrapper(context) {
        override fun getFilesDir(): File = directory
        override fun getExternalFilesDir(type: String?): File? = null
    }
    try {
        val launcher = QemuLauncher(isolated)
        val source = File(directory, "input.apfs")
        val installed = File(directory, "system.apfs")
        val pending = File(directory, "system.apfs.part")
        val uri = Uri.fromFile(source)
        val headerFixture = ByteArray(4096)
        ByteBuffer.wrap(headerFixture).order(ByteOrder.LITTLE_ENDIAN).apply {
            position(32)
            put("NXSB".toByteArray())
            putInt(4096)
            putLong(1)
        }
        source.writeBytes(headerFixture)
        launcher.importSystemImage(uri)
        check(installed.readBytes().contentEquals(headerFixture))
        fun expectFailure(bytes: ByteArray, reason: String) {
            source.writeBytes(bytes)
            val failure = runCatching { launcher.importSystemImage(uri) }.exceptionOrNull()
            check(failure?.message?.contains(reason) == true) { "Expected $reason, got $failure" }
            check(!pending.exists() && installed.readBytes().contentEquals(headerFixture))
        }
        expectFailure(ByteArray(0), "文件头不完整")
        expectFailure(ByteArray(6), "文件头不完整")
        expectFailure(ByteArray(48), "请选择 APFS")
        expectFailure(headerFixture.copyOf(48), "长度不完整")
        expectFailure(headerFixture + 0.toByte(), "超出 APFS 声明长度")
        val invalid = headerFixture.copyOf(48)
        ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putLong(40, Long.MAX_VALUE)
        expectFailure(invalid, "APFS 镜像参数无效")
        pending.writeBytes(headerFixture.copyOf(256))
        check(launcher.readiness().imageBytes == 4096L)
        check(!pending.exists() && installed.readBytes().contentEquals(headerFixture))
        val disks = File(directory, "disks")
        val firstImage = SystemImage(installed)
        val first = QemuState(disks, firstImage)
        RandomAccessFile(first.disk, "rw").use {
            it.seek(4096)
            it.write(37)
        }
        source.writeBytes(headerFixture.copyOf().apply { this[lastIndex] = 1 })
        launcher.importSystemImage(uri)
        val secondImage = SystemImage(installed)
        check(firstImage.legacyName == secondImage.legacyName)
        val second = QemuState(disks, secondImage)
        check(first.disk != second.disk)
        fun readData(state: QemuState) = RandomAccessFile(state.disk, "r").use {
            it.seek(4096)
            it.readUnsignedByte()
        }
        check(readData(second) == 0)
        source.writeBytes(headerFixture)
        launcher.importSystemImage(uri)
        check(readData(QemuState(disks, SystemImage(installed))) == 37)
    } finally {
        directory.deleteRecursively()
    }
}
