package com.hakios.vm

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

internal data class ImageInfo(val format: String, val bytes: Long, val headerDigest: String)
internal data class InstallProgress(val copied: Long, val total: Long, val verifying: Boolean)

internal class InstallRequest {
    @Volatile var cancelled = false
        private set
    private var committing = false

    @Synchronized fun cancel() {
        if (!committing) cancelled = true
    }

    fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }

    @Synchronized fun commit() {
        checkActive()
        committing = true
    }
}

internal object ImageInstaller {
    private const val MOD = 0xffffffffL

    fun checksum(block: ByteArray): Long {
        val buffer = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        var a = 0L
        var b = 0L
        for (index in 8 until block.size step 4) {
            a = (a + (buffer.getInt(index).toLong() and MOD)) % MOD
            b = (b + a) % MOD
        }
        val low = MOD - (a + b) % MOD
        return ((MOD - (a + low) % MOD) shl 32) or low
    }

    private fun readHeader(input: InputStream): ByteArray {
        val reader = DataInputStream(input)
        val prefix = ByteArray(48)
        try {
            reader.readFully(prefix)
            require(prefix.copyOfRange(32, 36).contentEquals("NXSB".toByteArray())) {
                "请选择 APFS 系统镜像（system.apfs）。"
            }
            val data = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
            val blockSize = data.getInt(36)
            val blocks = data.getLong(40)
            require(blockSize in 4096..65536 && blockSize and (blockSize - 1) == 0 &&
                blocks in 1..Long.MAX_VALUE / blockSize) { "APFS 镜像参数无效。" }
            val header = prefix.copyOf(blockSize)
            reader.readFully(header, prefix.size, blockSize - prefix.size)
            require(data.getLong(0) == checksum(header)) { "APFS 文件头校验失败，请重新获取镜像。" }
            return header
        } catch (error: EOFException) {
            throw IllegalArgumentException("APFS 文件头长度不完整，请重新选择。", error)
        }
    }

    private fun length(header: ByteArray) =
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getLong(40) * header.size

    fun installedSize(file: File): Long? {
        if (!file.isFile) return null
        return runCatching {
            val size = file.inputStream().use { length(readHeader(it)) }
            size.takeIf { it == file.length() }
        }.getOrNull()
    }

    private fun <T> read(input: InputStream, action: (ImageInfo, ByteArray, InputStream) -> T): T =
        BufferedInputStream(input, 128 * 1024).use { source ->
            source.mark(48)
            val signature = ByteArray(48)
            try {
                DataInputStream(source).readFully(signature)
            } catch (_: EOFException) {
                throw IllegalArgumentException("镜像文件头不完整。")
            }
            source.reset()
            fun decode(format: String, stream: InputStream): T {
                val header = readHeader(stream)
                val info = ImageInfo(format, length(header), MessageDigest.getInstance("SHA-256").digest(header).hex())
                return action(info, header, stream)
            }
            val magic = ByteBuffer.wrap(signature)
            when {
                magic.getInt(32) == 0x4e585342 -> decode("APFS", source)
                magic.getInt(0) == 0x504b0304 -> ZipInputStream(source).use { zip ->
                    require(zip.nextEntry?.name == "system.apfs") {
                        "请选择只含 system.apfs 的 ZIP。IPSW 固件需先在电脑上构建镜像。"
                    }
                    decode("ZIP", zip)
                }
                magic.getShort(0).toInt() and 0xffff == 0x1f8b -> GZIPInputStream(source, 128 * 1024).use {
                    decode("GZIP", it)
                }
                else -> throw IllegalArgumentException("请选择 APFS 系统镜像，或包含该镜像的 ZIP、GZIP 文件。")
            }
        }

    fun inspect(input: InputStream): ImageInfo = read(input) { info, _, _ -> info }

    fun install(input: InputStream, target: File, plan: ImageInfo?, request: InstallRequest,
                checkSpace: (Long) -> Unit, progress: (InstallProgress) -> Unit): String {
        val pending = File(target.parentFile, target.name + ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val size = read(input) { info, header, stream ->
                request.checkActive()
                require(plan == null || plan == info) { "所选文件已变化，请重新选择。" }
                checkSpace(info.bytes)
                progress(InstallProgress(0, info.bytes, false))
                pending.outputStream().use { output ->
                    output.write(header)
                    digest.update(header)
                    val buffer = ByteArray(1024 * 1024)
                    var copied = header.size.toLong()
                    while (copied < info.bytes) {
                        request.checkActive()
                        val count = stream.read(buffer, 0, minOf(buffer.size.toLong(), info.bytes - copied).toInt())
                        require(count > 0) { "系统镜像长度不完整，仅读取了 $copied / ${info.bytes} 字节。" }
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        copied += count
                        progress(InstallProgress(copied, info.bytes, false))
                    }
                    require(stream.read() == -1) { "文件含有超出 APFS 声明长度的数据，请重新选择。" }
                    require(stream !is ZipInputStream || stream.nextEntry == null) { "ZIP 中只能包含 system.apfs。" }
                    output.fd.sync()
                }
                info.bytes
            }
            request.checkActive()
            progress(InstallProgress(0, size, true))
            val actual = SystemImage(pending, progress = { progress(InstallProgress(it, size, true)) },
                cancelled = { request.cancelled || Thread.currentThread().isInterrupted })
            check(actual.sha256 == digest.digest().hex()) { "写入后 SHA-256 校验失败，请重试。" }
            actual.checkUnchanged()
            request.commit()
            Files.move(pending.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            return actual.sha256
        } finally {
            pending.delete()
        }
    }
}
