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

    private fun extendedFrame(sequence: Int, revision: Int, first: Int, rows: Int): ByteBuffer =
        ByteBuffer.allocate(80 + WindowEdit.MAX_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(sequence).putInt(0x484b5732).putInt(4).putInt(2).putInt(16).putInt(revision)
            putInt(40, first).putInt(44, rows)
            position(48)
            repeat(32) { put(sequence.toByte()) }
        }

    @Test fun extendedStreamUpdatesOnlyChangedRowsAndPublishesSelectionWithoutRedrawing() {
        val file = folder.newFile()
        WindowStream(file, app, extended = true).use { stream ->
            file.writeBytes(extendedFrame(1, 1, 0, 2).array())
            assertEquals(true, stream.poll())
            file.writeBytes(extendedFrame(2, 2, 1, 1).array())
            assertEquals(true, stream.poll())
            assertEquals(1, stream.frame().get(15).toInt())
            assertEquals(2, stream.frame().get(16).toInt())
            val text = "湖\n🌿"
            val bytes = text.toByteArray()
            val update = extendedFrame(3, 2, 0, 0).apply {
                putInt(24, 7).putInt(28, bytes.size or (1 shl 16) or (1 shl 25))
                putInt(32, 2).putInt(36, 4)
                put(bytes)
            }
            file.writeBytes(update.array())
            assertEquals(false, stream.poll())
            assertEquals(WindowField(7, text, multiline = true, start = 2, end = 4), stream.field)
            assertTrue(stream.animating)
            assertEquals(2, stream.frame().get(16).toInt())
            file.writeBytes(extendedFrame(4, 2, 0, 0).putInt(28, Int.MIN_VALUE).array())
            assertEquals(false, stream.poll())
            assertTrue(stream.exitRequested)
            assertNull(stream.field)
        }
    }

    @Test fun extendedStreamRejectsIncompleteFramesInvalidRowRangesAndSplitSurrogates() {
        val file = folder.newFile()
        WindowStream(file, app, extended = true).use { stream ->
            for ((first, rows) in listOf(0 to 1, 1 to 2, -1 to 2, 0 to 0)) {
                file.writeBytes(extendedFrame(1, 1, first, rows).array())
                assertThrows(IllegalStateException::class.java) { stream.poll() }
            }
            file.writeBytes(extendedFrame(1, 1, 0, 2).apply {
                putInt(24, 1).putInt(28, 4).putInt(32, 1).putInt(36, 2)
                put("🌿".toByteArray())
            }.array())
            assertThrows(IllegalStateException::class.java) { stream.poll() }
            assertEquals(0, stream.sequence)
        }
    }

    @Test fun displayLinkKeepsTheInteractiveWindowRefreshingPastTheProbeTimeout() {
        val pacer = WindowPacer(0)
        repeat(24) { pacer.requested(it * 16L, false, false, animating = true) }
        assertEquals(16L, pacer.frameDelay(23 * 16L))
        assertEquals(0L, pacer.frameDelay(120_000))
        pacer.requested(120_000, false, false)
        assertEquals(33L, pacer.frameDelay(120_000))
    }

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
