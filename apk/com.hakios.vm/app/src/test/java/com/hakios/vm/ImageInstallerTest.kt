package com.hakios.vm

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageInstallerTest {
    @get:Rule val folder = TemporaryFolder()
    private val target get() = File(folder.root, "system.apfs")
    private val pending get() = File(folder.root, "system.apfs.part")
    private val previous = image(2, 1)
    private val raw = image(513, 2)

    private fun image(blocks: Int, id: Int): ByteArray {
        val bytes = ByteArray(4096 * blocks)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            position(32)
            put("NXSB".toByteArray())
            putInt(4096)
            putLong(blocks.toLong())
            putInt(72, id)
            putLong(0, ImageInstaller.checksum(bytes.copyOf(4096)))
        }
        bytes[bytes.lastIndex] = id.toByte()
        return bytes
    }

    private fun gzip(): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(raw) }
    }.toByteArray()

    private fun zip(vararg names: String): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { stream ->
            for (name in names) {
                stream.putNextEntry(ZipEntry(name))
                stream.write(raw)
                stream.closeEntry()
            }
        }
    }.toByteArray()

    private fun <T : Exception> reject(type: Class<T>, bytes: ByteArray, plan: ImageInfo? = null,
                                       request: InstallRequest = InstallRequest(), space: (Long) -> Unit = {},
                                       report: (InstallProgress) -> Unit = {}): T {
        target.writeBytes(previous)
        val error = assertThrows(type) {
            ImageInstaller.install(bytes.inputStream(), target, plan, request, space, report)
        }
        assertArrayEquals(previous, target.readBytes())
        assertFalse(pending.exists())
        return error
    }

    @Test fun roundTripAllFormatsWithProgressAndDigest() {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw).hex()
        for ((format, bytes) in listOf("APFS" to raw, "GZIP" to gzip(), "ZIP" to zip("system.apfs"))) {
            val plan = ImageInstaller.inspect(bytes.inputStream())
            assertEquals(format, plan.format)
            assertEquals(raw.size.toLong(), plan.bytes)
            val events = mutableListOf<InstallProgress>()
            val result = ImageInstaller.install(bytes.inputStream(), target, plan, InstallRequest(), {
                assertEquals(raw.size.toLong(), it)
                assertFalse(pending.exists())
            }) { events.add(it) }
            assertEquals(digest, result)
            assertArrayEquals(raw, target.readBytes())
            assertEquals(plan.bytes, ImageInstaller.installedSize(target))
            assertFalse(pending.exists())
            assertEquals(InstallProgress(0, plan.bytes, false), events.first())
            assertEquals(InstallProgress(plan.bytes, plan.bytes, true), events.last())
            assertTrue(events.zipWithNext().all { (a, b) ->
                if (a.verifying == b.verifying) a.copied <= b.copied
                else !a.verifying && a.copied == a.total && b.copied == 0L
            })
        }
    }

    @Test fun rejectsInvalidHeadersAndSizeMismatches() {
        val damaged = raw.copyOf().apply { this[77] = 1 }
        assertTrue(reject(IllegalArgumentException::class.java, damaged).message!!.contains("校验失败"))
        target.writeBytes(damaged)
        assertNull(ImageInstaller.installedSize(target))
        reject(IllegalArgumentException::class.java, raw.copyOf(4095))
        reject(IllegalArgumentException::class.java, raw.copyOf(raw.size - 1))
        reject(IllegalArgumentException::class.java, raw + 0.toByte())
    }

    @Test fun checksHeaderAgainAfterConfirmation() {
        val plan = ImageInstaller.inspect(raw.inputStream())
        val failure = reject(IllegalArgumentException::class.java, image(513, 3), plan)
        assertTrue(failure.message!!.contains("文件已变化"))
    }

    @Test fun rejectsUnsafeOrAmbiguousArchives() {
        for (name in listOf("../system.apfs", "folder/system.apfs", "BuildManifest.plist")) {
            reject(IllegalArgumentException::class.java, zip(name))
        }
        reject(IllegalArgumentException::class.java, zip("system.apfs", "second.apfs"))
    }

    @Test fun checksCompressedDataIntegrity() {
        val damaged = gzip()
        val crc = damaged.size - 8
        damaged[crc] = damaged[crc].inc()
        reject(ZipException::class.java, damaged)
    }

    @Test fun requiresSpaceForUncompressedImageBeforeWriting() {
        val failure = reject(IllegalStateException::class.java, gzip(), space = {
            assertFalse(pending.exists())
            assertEquals(raw.size.toLong(), it)
            error("full")
        })
        assertEquals("full", failure.message)
    }

    @Test fun cancellationDuringCopyOrVerificationPreservesImage() {
        for (verifying in listOf(false, true)) {
            val job = InstallRequest()
            reject(InterruptedIOException::class.java, raw, request = job) {
                if (it.verifying == verifying && it.copied > 0 && it.copied < it.total) job.cancel()
            }
        }
    }

    @Test fun cancelledRequestCannotCommit() {
        val job = InstallRequest()
        job.cancel()
        assertThrows(InterruptedIOException::class.java) { job.commit() }
        val committed = InstallRequest()
        committed.commit()
        committed.cancel()
        assertFalse(committed.cancelled)
    }

    @Test fun readBackDetectsWriteCorruption() {
        val failure = reject(IllegalStateException::class.java, raw) {
            if (it.verifying && it.copied == 0L) {
                RandomAccessFile(pending, "rw").use { file ->
                    file.seek(4096)
                    file.write(42)
                }
            }
        }
        assertTrue(failure.message!!.contains("SHA-256"))
    }
}
