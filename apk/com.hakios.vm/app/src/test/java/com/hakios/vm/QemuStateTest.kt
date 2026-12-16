package com.hakios.vm

import java.io.File
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QemuStateTest {
    @get:Rule val folder = TemporaryFolder()
    private val directory get() = folder.root
    private val file get() = File(directory, "system.apfs")
    private val diskSize = 4096L + (4L shl 30)

    private fun image(last: Int = 0): SystemImage {
        val bytes = ByteArray(2 * 1024 * 1024 + 4096)
        bytes[bytes.lastIndex] = last.toByte()
        file.writeBytes(bytes)
        return SystemImage(file)
    }

    private fun File.readAt(offset: Long) = RandomAccessFile(this, "r").use {
        it.seek(offset)
        it.readUnsignedByte()
    }

    private fun legacy(image: SystemImage): File {
        val disk = File(directory, image.legacyName)
        RandomAccessFile(disk, "rw").use {
            it.setLength(diskSize)
            it.write(88)
            it.seek(4096)
            it.write(27)
            it.seek(diskSize - 1)
            it.write(42)
        }
        return disk
    }

    @Test fun sameUuidAndLengthDifferentLastByte() {
        val a = image()
        val first = QemuState(directory, a)
        RandomAccessFile(first.disk, "rw").use { it.seek(4096); it.write(61) }
        val b = image(1)
        assertEquals(a.legacyName, b.legacyName)
        val second = QemuState(directory, b)
        assertNotEquals(first.disk, second.disk)
        assertEquals(0, second.disk.readAt(4096))
        val reimport = QemuState(directory, image())
        assertEquals(first.disk, reimport.disk)
        assertEquals(61, reimport.disk.readAt(4096))
        val other = file.copyTo(File(directory, "external.apfs"))
        assertEquals(first.disk, QemuState(directory, SystemImage(other)).disk)
    }

    @Test fun digestCoversHeaderAndMatchesKnownSha256() {
        file.writeBytes(ByteArray(4096))
        val first = SystemImage(file)
        assertEquals("ad7facb2586fc6e966c004d7d1d16b024f5805ff7cb47c7a85dabd8b48892ca7", first.sha256)
        RandomAccessFile(file, "rw").use { it.write(1) }
        assertNotEquals(first.sha256, SystemImage(file).sha256)
    }

    @Test fun explicitCopyPreservesLegacyAndResetsOnlyControlArea() {
        val image = image()
        val old = legacy(image)
        val required = assertThrows(LegacyStateFound::class.java) { QemuState(directory, image) }
        val state = QemuState(directory, image, LegacyDecision(required.sha256, true))
        assertEquals(diskSize, state.disk.length())
        assertEquals(88, old.readAt(0))
        assertEquals(0, state.disk.readAt(0))
        assertEquals(27, state.disk.readAt(4096))
        assertEquals(0, state.disk.readAt(diskSize / 2))
        assertEquals(42, state.disk.readAt(diskSize - 1))
        assertEquals(1L, state.requestSave())
        assertEquals(1, state.disk.readAt(512))
        assertEquals(0, old.readAt(512))
        assertEquals(state.disk, QemuState(directory, image).disk)
    }

    @Test fun staleConsentDoesNotBindAnotherImage() {
        val first = image()
        val old = legacy(first)
        val second = image(1)
        assertThrows(IllegalStateException::class.java) {
            QemuState(directory, second, LegacyDecision(first.sha256, true))
        }
        val blank = QemuState(directory, second, LegacyDecision(second.sha256, false))
        assertEquals(0, blank.disk.readAt(4096))
        assertEquals(27, old.readAt(4096))
        assertThrows(LegacyStateFound::class.java) { QemuState(directory, image()) }
    }

    @Test fun interruptedAndInvalidCopiesLeaveNoNewDisk() {
        val image = image()
        val old = legacy(image)
        val copy = LegacyDecision(image.sha256, true)
        var calls = 0
        assertThrows(InterruptedIOException::class.java) {
            QemuState(directory, image, copy) { ++calls > 1 }
        }
        assertEquals(42, old.readAt(diskSize - 1))
        old.writeBytes(byteArrayOf(99))
        assertThrows(IllegalStateException::class.java) { QemuState(directory, image, copy) }
        assertEquals(setOf(old, file), directory.listFiles()!!.toSet())
        assertEquals(99, old.readAt(0))
    }

    @Test fun replacementAndCancellationStopStartup() {
        val first = image()
        assertThrows(InterruptedIOException::class.java) { SystemImage(file) { true } }
        val other = file.copyTo(File(directory, "new.apfs"))
        Files.move(other.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        assertThrows(IllegalStateException::class.java) { QemuState(directory, first) }
        assertEquals(listOf(file), directory.listFiles()!!.toList())
    }

    @Test fun malformedExistingDiskIsNotOverwritten() {
        val image = image()
        val disk = QemuState(directory, image).disk
        disk.writeBytes(byteArrayOf(77))
        assertThrows(IllegalStateException::class.java) { QemuState(directory, image) }
        assertEquals(77, disk.readAt(0))
    }

    @Test fun metalLossReportsOnlyTheLastSaveAndRequiresAMatchingReceipt() {
        val state = QemuState(directory, image())
        fun detail() = MetalSessionLost(state, MetalDisconnected("bridge")).message
        fun receipt(id: Long, result: Int) {
            RandomAccessFile(state.disk, "rw").use {
                it.seek(QemuState.REPLY_OFFSET)
                it.writeLong(java.lang.Long.reverseBytes(id))
                it.writeByte(result)
            }
        }
        assertEquals("bridge", detail())
        val first = state.requestSave()
        receipt(first, QemuState.SAVED)
        assertEquals("bridge", detail())
        val second = state.requestSave()
        assertTrue(detail()!!.contains("未收到确认"))
        receipt(second, QemuState.FAILED)
        assertTrue(detail()!!.contains("保存失败"))
        receipt(second, QemuState.SAVED)
        assertEquals("bridge", detail())
    }

    @Test fun metalRestartUsesOriginalContentsAndResetsTheControlBlock() {
        val state = QemuState(directory, image())
        state.requestSave()
        RandomAccessFile(state.disk, "rw").use {
            it.seek(4096)
            it.write(71)
            it.seek(diskSize - 1)
            it.write(29)
        }
        val loss = MetalSessionLost(state, MetalDisconnected("host"))
        assertThrows(InterruptedIOException::class.java) { loss.reopen(directory, SystemImage(file)) { true } }
        assertEquals(1, state.disk.readAt(QemuState.REQUEST_OFFSET))
        val next = loss.reopen(directory, SystemImage(file))
        assertEquals(state.disk, next.disk)
        assertEquals(0, next.disk.readAt(QemuState.REQUEST_OFFSET))
        assertEquals(71, next.disk.readAt(4096))
        assertEquals(29, next.disk.readAt(diskSize - 1))
        assertNull(next.app)
    }

    @Test fun metalRestartRejectsDifferentImageOrMissingDiskWithoutCreatingFiles() {
        val state = QemuState(directory, image())
        val loss = MetalSessionLost(state, MetalDisconnected("bridge"))
        val other = image(1)
        assertThrows(IllegalStateException::class.java) { loss.reopen(directory, other) }
        assertFalse(QemuState.path(directory, other.sha256).exists())
        val original = image()
        assertTrue(state.disk.delete())
        assertThrows(IllegalStateException::class.java) { loss.reopen(directory, original) }
        assertFalse(state.disk.exists())
    }

    @Test fun metalRestartRejectsReplacedOrChangedDiskBeforeResettingCommands() {
        val state = QemuState(directory, image())
        val loss = MetalSessionLost(state, MetalDisconnected("bridge"))
        val modified = Files.getLastModifiedTime(state.disk.toPath())
        val replacement = File(directory, "replacement")
        RandomAccessFile(replacement, "rw").use {
            it.setLength(diskSize)
            it.write(33)
        }
        Files.setLastModifiedTime(replacement.toPath(), modified)
        Files.move(replacement.toPath(), state.disk.toPath(), StandardCopyOption.REPLACE_EXISTING)
        assertThrows(IllegalStateException::class.java) { loss.reopen(directory, state.image) }
        assertEquals(33, state.disk.readAt(0))
        val changed = MetalSessionLost(state, MetalDisconnected("host"))
        Files.setLastModifiedTime(state.disk.toPath(), java.nio.file.attribute.FileTime.fromMillis(modified.toMillis() + 60000))
        assertThrows(IllegalStateException::class.java) { changed.reopen(directory, state.image) }
        assertEquals(33, state.disk.readAt(0))
    }
}
