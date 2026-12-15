package com.hakios.vm

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WindowStreamTest {
    @get:Rule val folder = TemporaryFolder()
    private val app = WindowApp.developer("dev.example.frame", "Test", 2, 1, "a".repeat(64))

    private fun frame(sequence: Int, revision: Int, value: Int = 1): ByteArray =
        ByteBuffer.allocate(64 + WindowEdit.MAX_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(sequence)
            putInt(0x484b5731)
            putInt(4)
            putInt(2)
            putInt(16)
            putInt(revision)
            position(32)
            repeat(32) { put(value.toByte()) }
        }.array()

    @Test fun readsPixelsOnlyOnRevisionChange() {
        val file = folder.newFile()
        file.writeBytes(frame(1, 1))
        WindowStream(file, app).use { stream ->
            assertNull(stream.poll())
            assertThrows(IllegalStateException::class.java) { stream.frame() }
            file.writeBytes(frame(1, 1))
            assertEquals(true, stream.poll())
            assertTrue(stream.frame().isReadOnly)
            assertEquals(32, stream.frame().remaining())
            assertEquals(1, stream.frame().get().toInt())
            assertNull(stream.poll())
            file.writeBytes(frame(2, 1, 2))
            assertEquals(false, stream.poll())
            assertEquals(1, stream.frame().get().toInt())
            file.writeBytes(frame(3, 2, 3))
            assertEquals(true, stream.poll())
            assertEquals(3, stream.frame().get(31).toInt())
        }
    }

    @Test fun fieldsCanChangeWithoutAnImageRevision() {
        val file = folder.newFile()
        WindowStream(file, app).use { stream ->
            file.writeBytes(frame(1, 1))
            assertEquals(true, stream.poll())
            assertNull(stream.field)
            val bytes = "湖边 🌿".toByteArray()
            val editing = frame(2, 1)
            ByteBuffer.wrap(editing).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(24, 23)
                putInt(28, bytes.size)
                position(64)
                put(bytes)
            }
            file.writeBytes(editing)
            assertEquals(false, stream.poll())
            assertEquals(WindowField(23, "湖边 🌿"), stream.field)
            file.writeBytes(frame(3, 1).apply { this[24] = 24 })
            assertEquals(false, stream.poll())
            assertEquals(WindowField(24, ""), stream.field)
            file.writeBytes(frame(4, 1))
            assertEquals(false, stream.poll())
            assertNull(stream.field)
        }
    }

    @Test fun rejectsInvalidEditorMetadata() {
        val file = folder.newFile()
        WindowStream(file, app).use { stream ->
            for ((id, size) in listOf(0 to 1, -1 to 3, 3 to -1, 5 to 3073, 6 to 1)) {
                val buffer = ByteBuffer.wrap(frame(1, 1)).order(ByteOrder.LITTLE_ENDIAN)
                buffer.putInt(24, id).putInt(28, size)
                file.writeBytes(buffer.array())
                assertThrows(IllegalStateException::class.java) { stream.poll() }
            }
            assertEquals(0, stream.sequence)
        }
    }

    @Test fun rejectsInvalidHeadersAndSizes() {
        val file = folder.newFile()
        WindowStream(file, app).use { stream ->
            for (offset in listOf(0, 4, 8, 12, 16, 20)) {
                file.writeBytes(frame(1, 1).also { it[offset] = 7 })
                assertThrows(IllegalStateException::class.java) { stream.poll() }
            }
            for (size in listOf(63 + WindowEdit.MAX_BYTES, 65 + WindowEdit.MAX_BYTES)) {
                file.writeBytes(frame(1, 1).copyOf(size))
                assertThrows(IllegalStateException::class.java) { stream.poll() }
            }
            file.writeBytes(frame(1, 1).copyOf(29))
            assertThrows(EOFException::class.java) { stream.poll() }
            assertEquals(0, stream.sequence)
        }
    }

    @Test fun rejectsStaleSequencesAndRevisions() {
        val file = folder.newFile()
        WindowStream(file, app).use { stream ->
            for (n in 1..2) {
                file.writeBytes(frame(n, n))
                assertEquals(true, stream.poll())
            }
            for (invalid in listOf(frame(1, 2), frame(3, 1), frame(3, 4))) {
                file.writeBytes(invalid)
                assertThrows(IllegalStateException::class.java) { stream.poll() }
            }
            assertEquals(2, stream.sequence)
            assertEquals(2, stream.revision)
        }
    }

    @Test fun slowsStaticWindowsAndResumesOnChangeOrTap() {
        val pacer = WindowPacer(0)
        assertEquals(33L, pacer.delay(0))
        assertEquals(0L, pacer.delay(40))
        repeat(6) { pacer.requested(40L + it * 33, false, false) }
        assertEquals(100L, pacer.delay(205))
        repeat(14) { pacer.requested(305L + it * 100, false, false) }
        assertEquals(250L, pacer.delay(1605))
        pacer.requested(1855, false, true)
        assertEquals(33L, pacer.delay(1855))
        repeat(6) { pacer.requested(1888L + it * 33, false, false) }
        pacer.requested(2054, true, false)
        assertEquals(33L, pacer.delay(2054))
    }

    @Test fun refreshesDoNotExtendIdleLimit() {
        val pacer = WindowPacer(500)
        pacer.requested(120490, false, true)
        assertEquals(10L, pacer.delay(120490))
        assertNull(pacer.delay(120500))
        val active = WindowPacer(500)
        active.requested(120490, true, false)
        assertEquals(23L, active.delay(120500))
        assertNull(active.delay(240490))
    }
}
