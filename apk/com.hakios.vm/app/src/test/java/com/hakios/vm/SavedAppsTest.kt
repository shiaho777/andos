package com.hakios.vm

import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedAppsTest {
    @get:Rule val folder = TemporaryFolder()
    private val image by lazy { SystemImage(folder.newFile("system.apfs").apply { writeBytes(ByteArray(4096)) }) }
    private val state by lazy { QemuState(folder.root, image) }
    private val uuid = "CC92EEA9-6491-4958-A4D8-12C14F421817"
    private val path = "containers/Bundle/Application/$uuid/Orbit.app/Info.plist"
    private val id = "org.hakios.orbit"
    private fun info(identifier: String = id) = """
        <plist version="1.0"><dict>
        <key>CFBundleIdentifier</key><string>$identifier</string>
        <key>CFBundlePackageType</key><string>APPL</string>
        <key>CFBundleDisplayName</key><string>轨道</string>
        <key>CFBundleShortVersionString</key><string>2.0</string>
        </dict></plist>
    """.trimIndent().toByteArray()

    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()
    private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    private fun save(generation: Long, vararg files: Pair<String, ByteArray>, invalid: Boolean = false) {
        val slot = ((generation - 1) % 2).toInt()
        val content = ByteArrayOutputStream()
        for ((name, data) in files) {
            val bytes = name.toByteArray()
            val entry = buffer(48).putInt(2).putInt(20, bytes.size).putInt(24, 1).putLong(40, data.size.toLong())
            content.write(entry.array())
            content.write(bytes)
            content.write(buffer(8).putInt(1).putInt(4).array())
            content.write("xdata".toByteArray())
            content.write(data)
            while (content.size() % 8 != 0) content.write(0)
        }
        val archive = content.toByteArray()
        val header = buffer(56).put("RDWVAR\u0000\u0000".toByteArray()).putInt(1).putInt(slot)
            .putLong(generation).putLong(archive.size.toLong()).putLong(files.size.toLong())
            .putLong(0).putInt(if (invalid) -1 else crc(archive))
        header.putInt(crc(header.array()))
        RandomAccessFile(state.disk, "rw").use {
            val offset = 4096L + slot * (2L shl 30)
            it.seek(offset)
            it.write(header.array())
            it.seek(offset + 4096L)
            it.write(archive)
        }
    }

    private fun apps() = SavedApps.read(state.disk, image.sha256) { false }

    @Test fun readsOnlyTopLevelUserAppsAndPreservesControlSector() {
        state.requestSave()
        save(1, "mobile/Documents/map" to ByteArray(123456), path to info(),
            path.replace("Orbit.app", "Other.app") to info("COM.apple.Settings"),
            path.replace("Info.plist", "PlugIns/Helper.app/Info.plist") to info("other"),
            path.replace("Orbit.app", "Bad.app") to byteArrayOf(0))
        val app = apps().single()
        assertEquals(IpaInfo(id, "轨道", "2.0", null), app.info)
        assertEquals(SavedAppAction(id, image.sha256, 1, uuid, AppOperation.REMOVE), app.request(AppOperation.REMOVE))
        RandomAccessFile(state.disk, "r").use {
            it.seek(512)
            assertEquals(1, it.read())
        }
    }

    @Test fun newInstallDoesNotSilentlyReplaceANewlyInstalledApp() {
        val item = IpaInfo(id, "Orbit", "2.1", "16.0", "3")
        val plan = AppInventory(image.sha256, apps()).plan(item)
        assertEquals(InstallKind.INSTALL, plan.kind)
        plan.verify(state, id) { false }
        save(1, path to info())
        assertThrows(IllegalStateException::class.java) { plan.verify(state, id) { false } }
    }

    @Test fun updateRechecksImageGenerationContainerAndInstalledVersion() {
        save(1, path to info())
        val item = IpaInfo(id, "Orbit", "2.1", "16.0", "3")
        val plan = AppInventory(image.sha256, apps()).plan(item)
        assertEquals(InstallKind.UPDATE, plan.kind)
        plan.verify(state, id) { false }
        assertThrows(InterruptedIOException::class.java) { plan.verify(state, id) { true } }
        for (changed in listOf(plan.copy(image = "different"), plan.copy(container = "different"),
            plan.copy(release = "1.0"), plan.copy(build = "2"))) {
            assertThrows(IllegalStateException::class.java) { changed.verify(state, id) { false } }
        }
        save(2, path to info())
        assertThrows(IllegalStateException::class.java) { plan.verify(state, id) { false } }
        save(3)
        assertThrows(IllegalStateException::class.java) { plan.verify(state, id) { false } }
    }

    @Test fun newestValidSaveWinsIncludingAnEmptyInventory() {
        assertTrue(apps().isEmpty())
        save(1, path to info())
        save(2, path to info("other"), invalid = true)
        assertEquals(id, apps().single().info.id)
        save(2, "mobile/Documents/file" to byteArrayOf(1))
        assertTrue(apps().isEmpty())
        save(3, path to info("updated"))
        assertEquals("updated", apps().single().info.id)
        RandomAccessFile(state.disk, "rw").use { it.seek(4096 + 52L); it.writeInt(0) }
        assertTrue(apps().isEmpty())
    }

    @Test fun rejectsDamagedArchivesAndAllowsCancellation() {
        save(1, path to info(), invalid = true)
        assertThrows(IllegalStateException::class.java) { apps() }
        save(2, path to info())
        assertThrows(InterruptedIOException::class.java) { SavedApps.read(state.disk, image.sha256) { true } }
        val missing = QemuState.path(folder.root, "missing")
        assertTrue(SavedApps.read(missing, "missing") { false }.isEmpty())
        assertFalse(missing.exists())
    }

    @Test fun refusesUninstallOnChangedImageSaveContainerOrAmbiguousIdentifier() {
        save(1, path to info())
        val request = apps().single().request(AppOperation.REMOVE)
        for (other in listOf(request.copy(image = "other"), request.copy(generation = 2),
            request.copy(container = uuid.lowercase()), request.copy(id = "com.apple.Preferences"))) {
            assertThrows(IllegalStateException::class.java) { SavedAppSession.open(state, other) { false } }
        }
        save(2, path to info(), path.replace(uuid, uuid.lowercase()) to info())
        assertThrows(IllegalStateException::class.java) { SavedAppSession.open(state, request.copy(generation = 2)) { false } }
        RandomAccessFile(state.disk, "r").use { assertEquals(0, it.readFullyAt(1536, 512).count { b -> b != 0.toByte() }) }
    }

    private fun RandomAccessFile.readFullyAt(offset: Long, size: Int) = ByteArray(size).also { seek(offset); readFully(it) }

    @Test fun waitsForDesktopAndAcceptsOnlyTheOpenReceipt() {
        save(1, path to info())
        val request = apps().single().request(AppOperation.OPEN)
        assertThrows(IllegalStateException::class.java) {
            SavedAppSession.open(state, request.copy(container = uuid.lowercase())) { false }
        }
        RandomAccessFile(state.disk, "rw").use { file ->
            SavedAppSession.open(state, request) { false }.use { session ->
                val header = file.readFullyAt(1536, 512)
                assertEquals("HKOPEN01", String(header, 0, 8))
                assertEquals(id, String(header, 104, id.length))
                assertEquals(uuid, String(header, 320, uuid.length))
                assertEquals(0, header[8].toInt())
                session.desktopReady()
                header[8] = 1
                assertArrayEquals(header, file.readFullyAt(1536, 512))
                val reply = ByteArray(512)
                "HKIRES01".toByteArray().copyInto(reply)
                reply[8] = 10
                file.seek(2048)
                file.write(reply)
                assertNull(session.actionResult())
                header.copyInto(reply, 16, 24, 56)
                for (code in listOf(1, 3, 4, 7, 8, 9, 255)) {
                    reply[8] = code.toByte()
                    file.seek(2048)
                    file.write(reply)
                    assertThrows(IllegalStateException::class.java) { session.actionResult() }
                }
                reply[8] = 10
                file.seek(2048)
                file.write(reply)
                assertTrue(session.actionResult()!!.contains("打开 $id"))
            }
            assertArrayEquals(ByteArray(1024), file.readFullyAt(1536, 1024))
        }
    }

    @Test fun onlyCurrentRemovalReceiptConfirmsUninstall() {
        save(1, path to info())
        val request = apps().single().request(AppOperation.REMOVE)
        RandomAccessFile(state.disk, "rw").use { file ->
            SavedAppSession.open(state, request) { false }.use { session ->
                session.desktopReady()
                val bytes = file.readFullyAt(1536, 512)
                assertEquals(0, bytes[8].toInt())
                assertEquals("HKREMOVE", String(bytes, 0, 8))
                assertEquals(id, String(bytes, 104, id.length))
                assertEquals(uuid, String(bytes, 320, uuid.length))
                val reply = ByteArray(512)
                "HKIRES01".toByteArray().copyInto(reply)
                fun write(code: Int) {
                    reply[8] = code.toByte()
                    file.seek(2048)
                    file.write(reply)
                }
                write(8)
                assertNull(session.actionResult())
                bytes.copyInto(reply, 16, 24, 56)
                for (code in listOf(1, 3, 4, 6, 7, 9, 10, 255)) {
                    write(code)
                    assertThrows(IllegalStateException::class.java) { session.actionResult() }
                }
                write(8)
                assertTrue(session.actionResult()!!.contains("已卸载 $id"))
            }
            assertArrayEquals(ByteArray(1024), file.readFullyAt(1536, 1024))
        }
    }
}
