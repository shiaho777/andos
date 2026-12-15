package com.hakios.vm

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.DeflaterOutputStream
import java.io.ByteArrayOutputStream

class UserspaceCacheTest {
    @get:Rule val folder = TemporaryFolder()

    private val payload = ByteArray(65540).also {
        ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(65536, 0xd53bd073.toInt())
    }
    private val sha = MessageDigest.getInstance("SHA-256").digest(payload).hex()

    private fun fixture(): ByteArray {
        val data = ByteArrayOutputStream()
        DeflaterOutputStream(data).use { it.write(payload, 0, 65536) }
        return ByteBuffer.allocate(45 + data.size()).apply {
            putInt(16)
            position(20)
            order(ByteOrder.LITTLE_ENDIAN)
            putInt(2).putInt(20).putInt(data.size()).putInt(20 + data.size()).putInt(5)
            put(data.toByteArray()).put((-1).toByte()).put(payload, 65536, 4)
        }.array()
    }

    private fun extract(bytes: ByteArray, reads: IntArray, expected: String = sha): ByteArray {
        val source = folder.newFile().apply { writeBytes(ByteArray(128) + bytes) }
        val output = folder.newFile()
        RandomAccessFile(source, "r").use { disk ->
            UserspaceCache(disk).use {
                it.unpack(output, 128, bytes.size.toLong(), payload.size, expected, reads)
            }
        }
        return output.readBytes()
    }

    @Test fun inflateAndTranslateOnlyIndexedThreadReads() {
        assertArrayEquals(payload, extract(fixture(), intArrayOf()))
        val translated = payload.clone()
        ByteBuffer.wrap(translated).order(ByteOrder.LITTLE_ENDIAN).putInt(65536, 0xaa1203f3.toInt())
        assertArrayEquals(translated, extract(fixture(), intArrayOf(65536)))
    }

    @Test fun rejectInvalidForkIndexThreadReadAndDigest() {
        val data = fixture()
        assertThrows(IllegalArgumentException::class.java) { extract(data.copyOf(data.size - 1), intArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { extract(data, intArrayOf(4)) }
        assertThrows(IllegalStateException::class.java) { extract(data, intArrayOf(), "0".repeat(64)) }
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(24, -1)
        assertThrows(IllegalArgumentException::class.java) { extract(data, intArrayOf()) }
    }

    @Test fun slideTwoFollowsDeltasWithoutCrossingPageBoundaries() {
        val data = ByteBuffer.allocate(8196).order(ByteOrder.LITTLE_ENDIAN)
        data.putLong(0, 0x1234L or (2L shl 40))
        data.putLong(8, 0x789aL or (4L shl 40))
        data.putLong(24, 0x5555)
        data.putLong(4096, 0x1234L or (2L shl 40))
        data.putShort(8192, 0).putShort(8194, 0x4000)
        val file = folder.newFile().apply { writeBytes(data.array()) }
        RandomAccessFile(file, "rw").use { stream ->
            UserspaceCache(stream).use { cache ->
                cache.rebase(stream, 0, 8192, 2)
                val actual = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(0x1234L, actual.getLong(0))
                assertEquals(0x789aL, actual.getLong(8))
                assertEquals(0x5555L, actual.getLong(24))
                assertEquals(data.getLong(4096), actual.getLong(4096))
                data.putLong(0, 1024L shl 40)
                stream.seek(0)
                stream.write(data.array())
                assertThrows(IllegalArgumentException::class.java) { cache.rebase(stream, 0, 8192, 2) }
            }
        }
    }
}
