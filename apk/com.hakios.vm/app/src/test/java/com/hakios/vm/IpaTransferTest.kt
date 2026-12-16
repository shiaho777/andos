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

    @Test fun installationNeedsMatchingReceiptAfterSuccessfulTransfer() {
        val request = IpaSelection("org.hakios.orbit", digest.hex(), 90429L)
        IpaTransfer.open(disk, source, request.sha256, request) { false }.use { transfer ->
            val bytes = disk.readBytes()
            val header = ByteBuffer.wrap(bytes.copyOfRange(1536, 2048))
            val token = header.array().copyOfRange(24, 56)
            assertEquals("INST", String(header.array(), 88, 4))
            assertEquals(0, header.getInt(92))
            assertEquals(90429L, header.getLong(96))
            assertEquals(request.id, String(header.array(), 104, request.id.length))
            assertEquals(0, header.get(104 + request.id.length).toInt())
            fun reply(result: Int, secret: ByteArray = token) {
                val response = ByteBuffer.allocate(512)
                response.put("HKIRES01".toByteArray()).put(result.toByte()).putInt(12, -17)
                response.position(16)
                response.put(secret)
                java.io.RandomAccessFile(disk, "rw").use {
                    it.seek(2048)
                    it.write(response.array())
                }
            }
            reply(1)
            assertNull(transfer.actionResult())
            reply(1, ByteArray(32))
            deliver(header.getShort(8).toInt() and 65535, token, digest)
            assertNull(transfer.actionResult())
            transfer.desktopReady()
            assertEquals(0, disk.readBytes()[1536 + 360].toInt())
            reply(11)
            assertThrows(IllegalStateException::class.java) { transfer.actionResult() }
            for ((result, reason) in listOf(2 to "空间不足", 3 to "服务不可用", 4 to "-17", 5 to "签名",
                6 to "未确认", 7 to "系统应用", 99 to "未知")) {
                reply(result)
                val error = assertThrows(IllegalStateException::class.java) { transfer.actionResult() }
                assertTrue(error.message.orEmpty().contains(reason))
            }
            reply(1)
            assertTrue(transfer.actionResult()!!.contains(request.id))
        }
        val closed = disk.readBytes()
        assertTrue(closed.sliceArray(1536 until 2560).all { it == 0.toByte() })
        assertEquals(71, closed[2560].toInt())
    }

    @Test fun installationAndOpenRequireTransferAndDesktopBeforeAcceptingOpenReply() {
        val request = IpaSelection("org.hakios.orbit", digest.hex(), 90429L, openAfterInstall = true)
        assertThrows(IllegalArgumentException::class.java) { request.copy(installBytes = null) }
        IpaTransfer.open(disk, source, request.sha256, request) { false }.use { transfer ->
            fun header() = disk.readBytes().copyOfRange(1536, 2048)
            val initial = header()
            assertEquals("INSTOPEN", String(initial, 88, 8))
            assertEquals(0, initial[360].toInt())
            transfer.desktopReady()
            assertArrayEquals(initial, header())
            val token = initial.copyOfRange(24, 56)
            deliver(ByteBuffer.wrap(initial).getShort(8).toInt() and 65535, token, digest)
            fun reply(result: Int) {
                val response = ByteArray(512)
                "HKIRES01".toByteArray().copyInto(response)
                token.copyInto(response, 16)
                response[8] = result.toByte()
                java.io.RandomAccessFile(disk, "rw").use { it.seek(2048); it.write(response) }
            }
            reply(11)
            assertThrows(IllegalStateException::class.java) { transfer.actionResult() }
            transfer.desktopReady()
            transfer.desktopReady()
            initial[360] = 1
            assertArrayEquals(initial, header())
            assertTrue(transfer.actionResult()!!.contains("已接受打开请求"))
            reply(1)
            assertTrue(transfer.actionResult()!!.contains("未确认自动打开"))
            reply(10)
            assertThrows(IllegalStateException::class.java) { transfer.actionResult() }
            reply(5)
            assertThrows(IllegalStateException::class.java) { transfer.actionResult() }
        }
        assertArrayEquals(ByteArray(1024), disk.readBytes().copyOfRange(1536, 2560))
    }

    @Test fun changedInstallRequestIsNotRewrittenWhenDesktopBecomesReady() {
        val request = IpaSelection("org.hakios.orbit", digest.hex(), 90429L, openAfterInstall = true)
        IpaTransfer.open(disk, source, request.sha256, request) { false }.use { transfer ->
            val header = ByteBuffer.wrap(disk.readBytes().copyOfRange(1536, 2048))
            deliver(header.getShort(8).toInt() and 65535, header.array().copyOfRange(24, 56), digest)
            java.io.RandomAccessFile(disk, "rw").use { it.seek(1536 + 92); it.writeInt(0) }
            val changed = disk.readBytes()
            assertThrows(IllegalStateException::class.java) { transfer.desktopReady() }
            assertArrayEquals(changed, disk.readBytes())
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
