package com.hakios.vm

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InterruptedIOException
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallBatchTest {
    @get:Rule val folder = TemporaryFolder()
    private val disk by lazy { folder.newFile("state").apply { writeBytes(ByteArray(4096) { 91 }) } }
    private val files by lazy {
        List(3) { i -> folder.newFile("$i.ipa").apply { writeBytes(ByteArray(131073 + i) { (it + i).toByte() }) } }
    }
    private val plan = InstallPlan("image", InstallKind.INSTALL, null, 0, null, null)
    private val items by lazy {
        files.mapIndexed { i, file -> IpaSelection("org.hakios.app$i", digest(file.readBytes()).hex(),
            300000L + i, plan = plan, requiresMetal = true) }
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    @Test fun rejectsDuplicateOrUnreviewedRequests() {
        fun reject(list: List<IpaSelection>) {
            assertThrows(IllegalArgumentException::class.java) { InstallBatch(list) }
        }
        val first = items.first()
        reject(listOf(first))
        reject(items + first.copy(id = first.id.uppercase()))
        reject(items + first.copy(id = "com.Apple.hidden"))
        reject(items + first.copy(id = "other", openAfterInstall = true))
        reject(items + first.copy(id = "other", plan = null))
        reject(items + first.copy(id = "other", plan = plan.copy(image = "other")))
        reject(List(InstallBatch.LIMIT + 1) { first.copy(id = "app$it") })
        assertEquals(InstallBatch.LIMIT, InstallBatch(List(InstallBatch.LIMIT) { first.copy(id = "app$it") }).items.size)
        assertFalse(InstallBatch(items).opensMetalApp)
    }

    @Test fun allInputsAreCheckedBeforePublishingARequest() {
        val original = disk.readBytes()
        val batch = InstallBatch(items)
        assertThrows(InterruptedIOException::class.java) { IpaTransfer.openBatch(disk, files, batch) { true } }
        files.last().writeText("changed")
        assertThrows(IllegalStateException::class.java) { IpaTransfer.openBatch(disk, files, batch) { false } }
        assertArrayEquals(original, disk.readBytes())
    }

    @Test fun cancellingWhileWaitingForRegistrationClosesTheConnectionAndClearsTheRequest() {
        val original = disk.readBytes()
        val transfer = IpaTransfer.openBatch(disk, files, InstallBatch(items)) { false }
        val header = ByteBuffer.wrap(disk.readBytes(), 1536, 512).slice()
        Socket("127.0.0.1", header.getShort(8).toInt() and 65535).use { socket ->
            socket.soTimeout = 3000
            val input = DataInputStream(socket.getInputStream())
            transfer.use {
                val output = DataOutputStream(socket.getOutputStream())
                output.write(header.array(), header.arrayOffset() + 24, 32)
                input.readFully(ByteArray(items.size * 512))
                output.writeLong(0)
                output.write(digest(files.first().readBytes()))
                input.readFully(ByteArray(files.first().length().toInt()))
                assertNull(transfer.actionResult())
            }
            assertEquals(-1, input.read())
        }
        assertEquals(0, transfer.completed)
        assertEquals(IpaTransfer.Status.FAILED, transfer.status)
        original.fill(0, 1536, 2560)
        assertArrayEquals(original, disk.readBytes())
    }

    private fun exchange(failure: Int? = null, stale: Boolean = false, disconnect: Boolean = false) {
        val original = disk.readBytes()
        IpaTransfer.openBatch(disk, files, InstallBatch(items)) { false }.use { transfer ->
            val header = ByteBuffer.wrap(disk.readBytes().copyOfRange(1536, 2048))
            assertEquals("HKIBAT01", String(header.array(), 0, 8))
            assertEquals(items.size, header.get(10).toInt())
            val port = header.getShort(8).toInt() and 65535
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write(ByteArray(32))
                assertEquals(-1, socket.getInputStream().read())
            }
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                output.write(header.array(), 24, 32)
                val manifest = ByteArray(512 * items.size).also { input.readFully(it) }
                assertArrayEquals(header.array().copyOfRange(56, 88), digest(manifest))
                for ((index, item) in items.withIndex()) {
                    val base = index * 512
                    val hash = manifest.copyOfRange(base + 56, base + 88)
                    assertEquals("HKIPA001", String(manifest, base, 8))
                    assertEquals(files[index].length(), ByteBuffer.wrap(manifest).getLong(base + 16))
                    assertEquals(item.sha256, hash.hex())
                    assertEquals("INST", String(manifest, base + 88, 4))
                    assertEquals(item.installBytes, ByteBuffer.wrap(manifest).getLong(base + 96))
                    assertEquals(item.id, String(manifest, base + 104, item.id.length))
                    assertNull(transfer.actionResult())
                    fun reply(status: Int, bytes: ByteArray = hash) {
                        output.writeInt(status)
                        output.writeInt(if (status == 4) -17 else 0)
                        output.write(bytes)
                    }
                    if (index == 1 && failure == 2) {
                        reply(2)
                        assertEquals(-1, input.read())
                        break
                    }
                    reply(0)
                    val bytes = ByteArray(files[index].length().toInt()).also { input.readFully(it) }
                    assertArrayEquals(files[index].readBytes(), bytes)
                    assertEquals(index, transfer.completed)
                    assertNull(transfer.actionResult())
                    if (index == 1 && disconnect) break
                    if (index == 1 && (failure != null || stale)) {
                        reply(failure ?: 1, if (stale) digest(files[0].readBytes()) else hash)
                        assertEquals(-1, input.read())
                        break
                    }
                    reply(1)
                }
                if (!disconnect) assertEquals(-1, input.read())
            }
            val deadline = System.nanoTime() + 3_000_000_000L
            while (transfer.status == IpaTransfer.Status.PENDING && System.nanoTime() < deadline) Thread.sleep(5)
            if (failure == null && !stale && !disconnect) {
                assertEquals(3, transfer.completed)
                assertTrue(transfer.actionResult()!!.contains("3 个应用"))
            } else {
                assertEquals(1, transfer.completed)
                val reason = assertThrows(IllegalStateException::class.java) { transfer.actionResult() }.message.orEmpty()
                assertTrue(reason.contains(items[1].id) && reason.contains("未保存"))
                if (failure == 4) assertTrue(reason.contains("-17"))
                if (stale) assertTrue(reason.contains("不符"))
            }
        }
        original.fill(0, 1536, 2560)
        assertArrayEquals(original, disk.readBytes())
    }

    @Test fun waitsForRegistrationBeforeSendingNextArchive() = exchange()
    @Test fun storageRefusalSkipsTheBody() = exchange(failure = 2)
    @Test fun installationRefusalStopsTheBatch() = exchange(failure = 4)
    @Test fun staleReplyCannotConfirmAnotherApp() = exchange(stale = true)
    @Test fun disconnectAfterOneSuccessCannotConfirmTheBatch() = exchange(disconnect = true)
}
