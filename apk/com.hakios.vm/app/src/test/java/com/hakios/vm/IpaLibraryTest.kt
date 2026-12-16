package com.hakios.vm

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IpaLibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private val store by lazy { IpaLibrary(folder.root) }
    private val app = "Payload/Orbit.app/"
    private val binary = Base64.getDecoder().decode(
        "YnBsaXN0MDDcAQIDBAUGBwgJCgsMDQ4PDhAREhQVFhcZXxATQ0ZCdW5kbGVEaXNwbGF5TmFtZV8QEkNGQnVuZGxl" +
        "RXhlY3V0YWJsZV8QEkNGQnVuZGxlSWRlbnRpZmllclxDRkJ1bmRsZU5hbWVfEBNDRkJ1bmRsZVBhY2thZ2VUeXBl" +
        "XxAaQ0ZCdW5kbGVTaG9ydFZlcnNpb25TdHJpbmdfEBpDRkJ1bmRsZVN1cHBvcnRlZFBsYXRmb3Jtc18QD0NGQnVu" +
        "ZGxlVmVyc2lvbl8QEkxTUmVxdWlyZXNJUGhvbmVPU18QEE1pbmltdW1PU1ZlcnNpb25eVUlEZXZpY2VGYW1pbHle" +
        "VUlMYXVuY2hTY3JlZW5qj2iQUwAgALcAIABPAHIAYgBpAHRVT3JiaXRfEBBvcmcuaGFraW9zLm9yYml0VEFQUExT" +
        "MS4woRNYaVBob25lT1NRMQlUMTYuMKEYEAHQAAgAIQA3AEwAYQBuAIQAoQC+ANAA5QD4AQcBFgErATEBRAFJAU0B" +
        "TwFYAVoBWwFgAWIBZAAAAAAAAAIBAAAAAAAAABoAAAAAAAAAAAAAAAAAAAFl")
    private val xml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0"><dict>
        <key>CFBundleIdentifier</key><string>org.hakios.orbit</string>
        <key>CFBundleDisplayName</key><string>Orbit &amp; Sun</string>
        <key>CFBundlePackageType</key><string>APPL</string>
        <key>CFBundleExecutable</key><string>Orbit</string>
        <key>CFBundleVersion</key><string>2</string>
        <key>Other</key><dict><key>CFBundleIdentifier</key><string>other</string></dict>
        </dict></plist>
    """.trimIndent()
    private val arm = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0xfeedfacf.toInt()).putInt(0x0100000c).putInt(0).putInt(2).array()

    private fun ipa(info: ByteArray = xml.toByteArray(), exe: ByteArray = arm, extra: String? = null,
                    comment: String = "") =
        ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { stream ->
                stream.setComment(comment)
                fun add(path: String, data: ByteArray) {
                    stream.putNextEntry(ZipEntry(path))
                    stream.write(data)
                    stream.closeEntry()
                }
                add(app + "Info.plist", info)
                add(app + "Orbit", exe)
                add(app + "PlugIns/Widget.appex/Info.plist", binary)
                if (extra != null) add(extra, byteArrayOf(1))
            }
        }.toByteArray()

    private fun stage(bytes: ByteArray) = store.prepare(bytes.inputStream(), InstallRequest())

    private fun savedCopy(bytes: ByteArray): IpaSelection {
        stage(bytes).use { it.save() }
        return store.select(store.items().single()) { false }
    }

    @Test fun onlyExplicitTopLevelMetalRequirementsAffectOpening() {
        val key = "<key>UIRequiredDeviceCapabilities</key>"
        fun packageWith(value: String) = ipa(xml.replace("<key>Other</key>", "$key$value<key>Other</key>").toByteArray())
        for (value in listOf("<array><string>arm64</string><string>metal</string></array>",
                "<dict><key>arm64</key><false/><key>metal</key><true/></dict>")) {
            stage(packageWith(value)).use {
                assertTrue(it.info.requiresMetal)
                it.save()
            }
            val file = store.items().single()
            assertTrue(file.info!!.requiresMetal)
            val install = store.select(file, true) { false }
            assertFalse(install.opensMetalApp)
            assertTrue(install.copy(openAfterInstall = true).opensMetalApp)
            assertFalse(store.select(file) { false }.opensMetalApp)
        }
        for (value in listOf("<dict><key>metal</key><false/><key>arm64</key><true/></dict>",
                "<dict><key>metal</key><string>true</string></dict>", "<string>metal</string>",
                "<array><string>Metal</string><array><string>metal</string></array></array>",
                "<dict><key>other</key><array><string>metal</string></array></dict>")) {
            stage(packageWith(value)).use { assertFalse(it.info.requiresMetal) }
        }
        val nested = xml.replace("<key>Other</key><dict>", "<key>Other</key><dict>$key<array><string>metal</string></array>")
        stage(ipa(nested.toByteArray())).use { assertFalse(it.info.requiresMetal) }
        val saved = store.items().single()
        val original = saved.file.readBytes()
        for (invalid in listOf("<dict><key>metal</key><false/><key>metal</key><true/></dict>",
                "<dict><key>metal</key></dict>")) {
            assertThrows(IllegalArgumentException::class.java) { stage(packageWith(invalid)).close() }
            assertEquals(saved.file, folder.root.listFiles()!!.single())
            assertArrayEquals(original, saved.file.readBytes())
        }
    }

    @Test fun binaryCapabilitiesDistinguishArrayItemsAndBooleanValues() {
        val cases = listOf(
            "YnBsaXN0MDDRAQJfEBxVSVJlcXVpcmVkRGV2aWNlQ2FwYWJpbGl0aWVzogMEVWFybTY0VW1ldGFsCAsqLTMAAAAAAAABAQAAAAAAAAAFAAAAAAAAAAAAAAAAAAAAOQ==" to true,
            "YnBsaXN0MDDRAQJfEBxVSVJlcXVpcmVkRGV2aWNlQ2FwYWJpbGl0aWVz0gMEBQZVbWV0YWxVYXJtNjQJCAgLKi81OzwAAAAAAAABAQAAAAAAAAAHAAAAAAAAAAAAAAAAAAAAPQ==" to true,
            "YnBsaXN0MDDRAQJfEBxVSVJlcXVpcmVkRGV2aWNlQ2FwYWJpbGl0aWVz0gMEBQZVbWV0YWxVYXJtNjQICQgLKi81OzwAAAAAAAABAQAAAAAAAAAHAAAAAAAAAAAAAAAAAAAAPQ==" to false,
            "YnBsaXN0MDDRAQJfEBxVSVJlcXVpcmVkRGV2aWNlQ2FwYWJpbGl0aWVz0QMEVW1ldGFsVHRydWUICyotMwAAAAAAAAEBAAAAAAAAAAUAAAAAAAAAAAAAAAAAAAA4" to false,
            "YnBsaXN0MDDRAQJfEBxVSVJlcXVpcmVkRGV2aWNlQ2FwYWJpbGl0aWVzogMEVU1ldGFsoQVVbWV0YWwICyotMzUAAAAAAAABAQAAAAAAAAAGAAAAAAAAAAAAAAAAAAAAOw==" to false
        )
        for ((encoded, required) in cases) {
            val fields = IpaPlist.read(Base64.getDecoder().decode(encoded))
            assertEquals(required, fields[IpaPlist.CAPABILITIES] == "metal")
        }
        val data = Base64.getDecoder().decode(cases.first().first)
        val array = data.indexOf(0xa2.toByte())
        assertTrue(array >= 8)
        for (index in listOf(array, array + 1)) {
            val invalid = data.copyOf()
            invalid[index] = if (index == array) 0xae.toByte() else 0xff.toByte()
            assertThrows(IllegalArgumentException::class.java) { IpaPlist.read(invalid) }
        }
    }

    @Test fun userspaceAcceptsMatchingContentsWithDifferentZipMetadata() {
        val saved = ipa(comment = "VM build")
        val selected = savedCopy(saved)
        val guest = folder.newFolder("guest")
        val scratch = IpaLibrary(folder.newFolder("scratch"))
        scratch.prepare(ipa().inputStream(), InstallRequest()).use { sample ->
            assertNotEquals(sample.sha256, selected.sha256)
            val path = sample.unpackImported(guest, store, selected, sample.sha256)
            assertEquals("/Applications/Orbit.app/Orbit", path)
            assertArrayEquals(arm, guest.resolve(path.removePrefix("/")).readBytes())
        }
        assertArrayEquals(saved, store.items().single().file.readBytes())
        assertTrue(scratch.items().isEmpty())
    }

    @Test fun userspaceRejectsSubstitutedCodeResourcesAndExtraEntries() {
        val guest = folder.newFolder("guest")
        for (saved in listOf(
            ipa(exe = arm.clone().apply { this[31] = 1 }),
            ipa(info = xml.replace("Sun", "Sky").toByteArray()),
            ipa(extra = app + "additional")
        )) {
            val selected = savedCopy(saved)
            stage(ipa()).use { sample ->
                assertThrows(IllegalArgumentException::class.java) {
                    sample.unpackImported(guest, store, selected, sample.sha256)
                }
            }
            assertTrue(guest.listFiles()!!.isEmpty())
        }
    }

    @Test fun userspaceRequiresUnchangedSelectionAndTrustedReference() {
        val guest = folder.newFolder("guest")
        val old = savedCopy(ipa())
        val latest = savedCopy(ipa(comment = "updated archive"))
        stage(ipa()).use { sample ->
            assertThrows(IllegalArgumentException::class.java) {
                sample.unpackImported(guest, store, old, sample.sha256)
            }
            assertThrows(IllegalArgumentException::class.java) {
                sample.unpackImported(guest, store, latest, "0".repeat(64))
            }
            store.remove(store.items().single())
            assertThrows(IllegalStateException::class.java) {
                sample.unpackImported(guest, store, latest, sample.sha256)
            }
        }
        assertTrue(guest.listFiles()!!.isEmpty())
    }

    @Test fun developerLaunchRequiresAnExactDigestAndPreservesTheOriginal() {
        val data = ipa(info = xml.replace("org.hakios.orbit", "dev.example.reader").toByteArray())
        val selected = savedCopy(data)
        val app = WindowApp.developer(selected.id, "Reader", 410, 720, selected.sha256)
        val guest = folder.newFolder("guest")
        val scratch = IpaLibrary(folder.newFolder("work"))
        val path = scratch.unpackDeveloper(guest, store, selected, app)
        assertEquals("/Applications/Orbit.app/Orbit", path)
        assertArrayEquals(arm, guest.resolve(path.removePrefix("/")).readBytes())
        assertArrayEquals(data, store.items().single().file.readBytes())
        assertTrue(scratch.items().isEmpty())
    }

    @Test fun developerLaunchRejectsMismatchesAndAReplacedArchive() {
        val data = xml.replace("org.hakios.orbit", "dev.example.reader").toByteArray()
        val selected = savedCopy(ipa(info = data))
        val app = WindowApp.developer(selected.id, "Reader", 410, 720, selected.sha256)
        val guest = folder.newFolder("guest")
        val scratch = IpaLibrary(folder.newFolder("work"))
        for (bad in listOf(selected.copy(id = "other.id"), selected.copy(sha256 = "f".repeat(64)),
                selected.copy(installBytes = 512L))) {
            assertThrows(IllegalArgumentException::class.java) { scratch.unpackDeveloper(guest, store, bad, app) }
        }
        savedCopy(ipa(info = data, comment = "new build"))
        assertThrows(IllegalArgumentException::class.java) { scratch.unpackDeveloper(guest, store, selected, app) }
        assertTrue(guest.listFiles()!!.isEmpty())
        assertTrue(scratch.items().isEmpty())
    }

    @Test fun userspaceUnpacksOnlyTheCheckedBundleAndPreservesExistingFiles() {
        val bytes = ipa(extra = "iTunesArtwork")
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
        val root = folder.newFolder("guest")
        stage(bytes).use { pending ->
            val path = pending.unpackForUserspace(root, "org.hakios.orbit", digest)
            assertEquals("/Applications/Orbit.app/Orbit", path)
            val app = root.resolve("Applications/Orbit.app")
            assertArrayEquals(arm, app.resolve("Orbit").readBytes())
            assertArrayEquals(binary, app.resolve("PlugIns/Widget.appex/Info.plist").readBytes())
            assertFalse(root.resolve("iTunesArtwork").exists())
            assertFalse(app.resolve("iTunesArtwork").exists())
            app.resolve("Orbit").writeText("preserved")
            assertThrows(IllegalStateException::class.java) {
                pending.unpackForUserspace(root, "org.hakios.orbit", digest)
            }
            assertEquals("preserved", app.resolve("Orbit").readText())
        }
        assertTrue(store.items().isEmpty())
    }

    @Test fun userspaceRequiresBothExpectedIdentityAndContents() {
        val root = folder.newFolder("guest")
        stage(ipa()).use { pending ->
            assertThrows(IllegalArgumentException::class.java) {
                pending.unpackForUserspace(root, "org.hakios.atlas", pending.sha256)
            }
            assertThrows(IllegalArgumentException::class.java) {
                pending.unpackForUserspace(root, pending.info.id, "0".repeat(64))
            }
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }

    @Test fun userspaceRemovesAPartialBundleOnConflictingPaths() {
        val root = folder.newFolder("guest")
        stage(ipa(extra = app + "Orbit/conflict")).use { pending ->
            assertThrows(IllegalStateException::class.java) {
                pending.unpackForUserspace(root, pending.info.id, pending.sha256)
            }
            assertFalse(root.resolve("Applications/Orbit.app").exists())
        }
    }

    @Test fun userspaceRejectsChangedStagingFileBeforeExtraction() {
        val root = folder.newFolder("guest")
        stage(ipa()).use { pending ->
            val file = folder.root.listFiles()!!.single { it.extension == "part" }
            file.writeBytes(file.readBytes().also { it[12] = (it[12].toInt() xor 1).toByte() })
            assertThrows(IllegalStateException::class.java) {
                pending.unpackForUserspace(root, pending.info.id, pending.sha256)
            }
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }

    @Test fun installRequiresExplicitSelectionAndIncludesUncompressedSize() {
        stage(ipa()).use { it.save() }
        val item = store.items().single()
        val transfer = store.select(item) { false }
        val install = store.select(item, install = true) { false }
        assertFalse(transfer.install)
        assertTrue(install.install)
        assertEquals(transfer.sha256, install.sha256)
        assertEquals(xml.toByteArray().size.toLong() + arm.size + binary.size, install.installBytes)
    }

    @Test fun appleBundleIdentifiersCannotBeScheduledForInstallation() {
        stage(ipa(xml.replace("org.hakios.orbit", "Com.Apple.Preferences").toByteArray())).use { it.save() }
        val item = store.items().single()
        assertThrows(IllegalArgumentException::class.java) { store.select(item, install = true) { false } }
        assertFalse(store.select(item) { false }.install)
    }

    private fun reject(bytes: ByteArray) {
        assertThrows(IllegalArgumentException::class.java) { stage(bytes).close() }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun binaryAndXmlPreviewAndReplaceOnlyAfterConfirmation() {
        val original = ipa(binary)
        stage(original).use {
            assertEquals(IpaInfo("org.hakios.orbit", "轨道 · Orbit", "1.0", "16.0", "1"), it.info)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(original).hex(), it.sha256)
            assertNull(it.previous)
            assertTrue(store.items().isEmpty())
            it.save()
        }
        val old = store.items().single()
        val replacement = ipa()
        stage(replacement).use {
            assertEquals(old, it.previous)
            assertEquals(IpaInfo("org.hakios.orbit", "Orbit & Sun", null, null, "2"), it.info)
        }
        assertArrayEquals(original, old.file.readBytes())
        stage(replacement).use { it.save() }
        val saved = IpaLibrary(folder.root).items().single()
        assertArrayEquals(replacement, saved.file.readBytes())
        assertEquals("2", saved.info?.version)
        assertThrows(IllegalStateException::class.java) { store.remove(old) }
        store.remove(saved)
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun staleApprovalCannotOverwriteAnotherImport() {
        stage(ipa()).use { first ->
            stage(ipa(binary)).use { it.save() }
            assertThrows(IllegalStateException::class.java) { first.save() }
        }
        assertEquals("1.0", store.items().single().info?.version)
    }

    @Test fun selectedTransferDoesNotFollowReplacementOrRemoval() {
        stage(ipa(binary)).use { it.save() }
        val disk = folder.newFile("state").apply { writeBytes(ByteArray(4096)) }
        val item = store.items().single()
        val selection = store.select(item) { false }
        stage(ipa()).use { it.save() }
        assertThrows(IllegalStateException::class.java) { store.serve(selection, disk) { false } }
        assertThrows(IllegalStateException::class.java) { store.select(item) { false } }
        store.remove(store.items().single())
        assertThrows(IllegalStateException::class.java) { store.serve(selection, disk) { false } }
        assertArrayEquals(ByteArray(4096), disk.readBytes())
    }

    @Test fun cancellationAndFailedCopyDoNotTouchSavedArchive() {
        val original = ipa()
        stage(original).use { it.save() }
        val request = InstallRequest()
        assertThrows(InterruptedIOException::class.java) {
            store.prepare(ipa(binary).inputStream(), request) { request.cancel() }
        }
        assertThrows(IllegalStateException::class.java) {
            store.prepare(original.inputStream(), InstallRequest()) { error("interrupted") }
        }
        assertArrayEquals(original, folder.root.listFiles()!!.single().readBytes())
    }

    @Test fun cleansAbandonedCopiesAndCanRemoveCorruptItems() {
        File(folder.root, "unfinished.part").writeText("unfinished")
        File(folder.root, "broken.ipa").writeText("broken")
        val item = store.items().single()
        assertNull(item.info)
        store.remove(item)
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun rejectsAmbiguousPackagesAndUnsafeNames() {
        for (name in listOf("Payload/Second.app/Info.plist", "../outside", "/root", "Payload\\bad", "foo//bar"))
            reject(ipa(extra = name))
        reject(ipa(xml.replace("org.hakios.orbit", "../outside").toByteArray()))
        reject(ipa(xml.replace("<string>Orbit</string>", "<string>Missing</string>").toByteArray()))
        reject(ipa(xml.replace("APPL", "XPC!").toByteArray()))
    }

    @Test fun rejectsTruncatedArchiveAndBadCentralCrc() {
        val bytes = ipa()
        reject(bytes.copyOf(bytes.size - 4))
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val pos = data.getInt(bytes.size - 6)
        data.putInt(pos + 16, data.getInt(pos + 16) xor 1)
        reject(bytes)
    }

    @Test fun rejectsSystemImageBeforeCopyingIt() {
        val stream = ByteArray(1024 * 1024).inputStream()
        assertThrows(IllegalArgumentException::class.java) {
            store.prepare(stream, InstallRequest()) { fail("Non-ZIP data was copied") }
        }
        assertTrue(stream.available() > 0)
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun rejectsBrokenOffsetsDuplicateKeysAndEntities() {
        reject(ipa(binary.copyOf().apply { fill(0xff.toByte(), size - 8) }))
        reject(ipa(xml.replace("<key>Other</key>", "<key>CFBundleIdentifier</key>").toByteArray()))
        reject(ipa(xml.replace("1.0.dtd\">", "1.0.dtd\" [<!ENTITY test 'x'>]>").toByteArray()))
    }

    @Test fun checksArm64ThinAndUniversalExecutableHeaders() {
        reject(ipa(exe = ByteArray(48)))
        val intel = arm.copyOf().apply { this[4] = 7 }
        reject(ipa(exe = intel))
        val fat = ByteBuffer.allocate(112).putInt(0xcafebabe.toInt()).putInt(2)
            .putInt(0x01000007).putInt(0).putInt(48).putInt(32).putInt(0)
            .putInt(0x0100000c).putInt(0).putInt(80).putInt(32).putInt(0)
            .put(intel).put(arm)
        stage(ipa(exe = fat.array())).use { assertEquals("org.hakios.orbit", it.info.id) }
        reject(ipa(exe = fat.putInt(36, Int.MAX_VALUE).array()))
    }
}
