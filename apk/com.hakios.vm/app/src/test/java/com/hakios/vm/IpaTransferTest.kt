package com.hakios.vm

import java.io.DataInputStream
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IpaTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val disk by lazy { folder.newFile("state").apply { writeBytes(ByteArray(8192) { 71 }) } }
    private val data = ByteArray(511 * 1024 + 33) { (it * 13).toByte() }
    private val source by lazy { folder.newFile("app.ipa").apply { writeBytes(data) } }
    private val digest = MessageDigest.getInstance("SHA-256").digest(data)

    private fun connect(port: Int) = Socket(InetAddress.getByName("127.0.0.1"), port).apply { soTimeout = 3000 }

    private fun transfer(test: (IpaTransfer, Int, ByteArray) -> Unit) {
        val original = disk.readBytes()
        IpaTransfer.open(disk, source, digest.hex()) { false }.use { session ->
            val bytes = disk.readBytes()
            val header = ByteBuffer.wrap(bytes.copyOfRange(1536, 2048))
            assertEquals("HKIPA001", String(header.array(), 0, 8))
            val port = header.getShort(8).toInt() and 65535
            assertTrue(port > 0)
            assertEquals(data.size.toLong(), header.getLong(16))
            assertArrayEquals(digest, header.array().copyOfRange(56, 88))
            val secret = header.array().copyOfRange(24, 56)
            assertFalse(secret.contentEquals(ByteArray(32)))
            assertArrayEquals(original.copyOfRange(0, 1536), bytes.copyOfRange(0, 1536))
            assertArrayEquals(original.copyOfRange(2048, bytes.size), bytes.copyOfRange(2048, bytes.size))
            test(session, port, secret)
        }
        original.fill(0, 1536, 2048)
        assertArrayEquals(original, disk.readBytes())
    }

    private fun deliver(port: Int, secret: ByteArray, ack: ByteArray) {
        connect(port).use { peer ->
            peer.getOutputStream().write(secret)
            val bytes = ByteArray(data.size)
            DataInputStream(peer.getInputStream()).readFully(bytes)
            assertArrayEquals(data, bytes)
            peer.getOutputStream().write(ack)
            assertEquals(-1, peer.getInputStream().read())
        }
    }

    @Test fun onlySelectedArchiveIsStreamedOnceAndRequiresReceipt() {
        transfer { session, port, secret ->
            connect(port).use {
                it.getOutputStream().write(ByteArray(32))
                assertEquals(-1, it.getInputStream().read())
            }
            assertEquals(IpaTransfer.Status.PENDING, session.status)
            deliver(port, secret, digest)
            assertEquals(IpaTransfer.Status.RECEIVED, session.status)
            assertThrows(java.io.IOException::class.java) { connect(port).close() }
        }
    }

    @Test fun corruptGuestReadbackDoesNotConfirmTransfer() {
        transfer { session, port, secret ->
            deliver(port, secret, ByteArray(32))
            assertEquals(IpaTransfer.Status.FAILED, session.status)
        }
    }

    @Test fun cancellationOrReplacementBeforeStartNeverWritesControlSector() {
        val original = disk.readBytes()
        assertThrows(InterruptedIOException::class.java) { IpaTransfer.open(disk, source, digest.hex()) { true } }
        source.writeText("different")
        assertThrows(IllegalStateException::class.java) { IpaTransfer.open(disk, source, digest.hex()) { false } }
        assertArrayEquals(original, disk.readBytes())
    }

    @Test fun failedBootReleasesSocketAndClearsCredentials() {
        val image = folder.newFile("system.apfs").apply { writeBytes(ByteArray(4096)) }
        val state = QemuState(folder.root, SystemImage(image))
        val request = state.requestSave()
        var port = 0
        assertThrows(IllegalStateException::class.java) {
            state.withTransfer(IpaTransfer.open(state.disk, source, digest.hex()) { false }) {
                port = java.io.RandomAccessFile(state.disk, "r").use { it.seek(1544); it.readUnsignedShort() }
                error("boot failed")
            }
        }
        assertTrue(port > 0)
        assertThrows(java.io.IOException::class.java) { connect(port).close() }
        assertNull(state.ipa)
        java.io.RandomAccessFile(state.disk, "r").use {
            it.seek(512)
            assertEquals(request, java.lang.Long.reverseBytes(it.readLong()))
            it.seek(1536)
            assertArrayEquals(ByteArray(512), ByteArray(512).also(it::readFully))
        }
    }
}
