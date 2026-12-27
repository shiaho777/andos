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
                    comment: String = "", libraries: Map<String, ByteArray> = emptyMap()) =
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
                for ((name, bytes) in libraries) add(app + name, bytes)
            }
        }.toByteArray()

    private fun stage(bytes: ByteArray) = store.prepare(bytes.inputStream(), InstallRequest())

    private fun savedCopy(bytes: ByteArray): IpaSelection {
        stage(bytes).use { it.save() }
        return store.select(store.items().single()) { false }
    }

    private fun named(id: String) = ipa(xml.replace("org.hakios.orbit", id).toByteArray())

    @Test fun lowSpaceDuringImportKeepsSavedVersionAndRemovesPartialCopy() {
        val original = savedCopy(ipa())
        var checks = 0
        val limited = IpaLibrary(folder.root) { if (++checks == 1) 16L shl 20 else 0L }
        val data = ByteArray(2 shl 20).also { java.util.Random(1).nextBytes(it) }
        val archive = ipa(libraries = mapOf("Assets.bin" to data))
        val error = assertThrows(IllegalStateException::class.java) {
            limited.prepare(archive.inputStream(), InstallRequest())
        }
        assertTrue(error.message.orEmpty().contains("空间不足"))
        assertEquals(2, checks)
        assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
        assertEquals(original, store.select(store.items().single()) { false })
    }

    @Test fun expandedPayloadMustFitAndSpaceIsRecheckedDuringUnpacking() {
        val root = folder.newFolder("root")
        val archive = ipa(libraries = mapOf("Assets.bin" to ByteArray(2 shl 20)))
        for (free in listOf(9L shl 20, 12L shl 20)) {
            var checks = 0
            val limited = IpaLibrary(folder.root) {
                if (it == folder.root) Long.MAX_VALUE else if (++checks == 1) free else 0L
            }
            limited.prepare(archive.inputStream(), InstallRequest()).use { pending ->
                val error = assertThrows(IllegalStateException::class.java) {
                    pending.unpackForUserspace(root, pending.info.id, pending.sha256)
                }
                assertTrue(error.message.orEmpty().contains("空间不足"))
                assertEquals(if (free == 9L shl 20) 1 else 2, checks)
                assertFalse(root.resolve("Applications/Orbit.app").exists())
            }
        }
    }

    private fun batch(vararg files: ByteArray) =
        store.prepareImport(files.size, InstallRequest(), { files[it].inputStream() })

    @Test fun importReviewsAllFilesBeforePublishingAddsAndReplacements() {
        val original = ipa(binary)
        val replacement = ipa()
        val luma = named("org.hakios.luma")
        savedCopy(original)
        batch(luma, replacement).use { pending ->
            assertNull(pending.entries[0].previous)
            assertEquals("1.0", pending.entries[1].previous?.info?.version)
            assertArrayEquals(original, store.items().single().file.readBytes())
            assertEquals(listOf(luma, replacement).map { MessageDigest.getInstance("SHA-256").digest(it).hex() },
                pending.entries.map { it.sha256 })
        }
        assertArrayEquals(original, folder.root.listFiles()!!.single().readBytes())
        batch(luma, replacement).use { it.save() }
        val saved = IpaLibrary(folder.root).items().associateBy { it.info!!.id }
        assertArrayEquals(replacement, saved.getValue("org.hakios.orbit").file.readBytes())
        assertArrayEquals(luma, saved.getValue("org.hakios.luma").file.readBytes())
        assertEquals(2, folder.root.listFiles()!!.size)
    }

    @Test fun invalidLaterFileCancellationOrDuplicateLeavesOnlyTheOriginal() {
        val original = ipa(binary)
        savedCopy(original)
        for (broken in listOf(byteArrayOf(1), named("org.hakios.ORBIT"))) {
            val failure = assertThrows(IllegalStateException::class.java) { batch(ipa(), broken) }
            assertTrue(failure.message.orEmpty().contains("2/2"))
            assertArrayEquals(original, folder.root.listFiles()!!.single().readBytes())
        }
        val request = InstallRequest()
        assertThrows(InterruptedIOException::class.java) {
            store.prepareImport(2, request, { ipa().inputStream() }) { index, bytes ->
                if (index == 1 && bytes > 0) request.cancel()
            }
        }
        assertArrayEquals(original, folder.root.listFiles()!!.single().readBytes())
    }

    @Test fun closedStreamErrorsAndMissingPermissionsDoNotLeakStagedFiles() {
        for (refused in listOf(true, false)) {
            val failure = assertThrows(IllegalStateException::class.java) {
                store.prepareImport(2, InstallRequest(), { index ->
                    if (index == 0) ipa().inputStream() else {
                        if (refused) throw SecurityException()
                        object : java.io.ByteArrayInputStream(named("org.hakios.luma")) {
                            override fun close() { throw java.io.IOException() }
                        }
                    }
                })
            }
            assertTrue(failure.message.orEmpty().contains("2/2"))
            assertTrue(folder.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun staleLastApprovalStopsTheWholeImport() {
        savedCopy(ipa(binary))
        val changed = ipa()
        batch(named("org.hakios.luma"), ipa(binary)).use { pending ->
            stage(changed).use { it.save() }
            assertThrows(IllegalStateException::class.java) { pending.save() }
        }
        assertArrayEquals(changed, folder.root.listFiles()!!.single().readBytes())
    }

    @Test fun identifiesFailedFileWithoutTrustingProviderText() {
        for (name in listOf("Broken.ipa", "a\nb.ipa", "\u202eFake.ipa", null)) {
            val failure = assertThrows(IllegalStateException::class.java) {
                store.prepareImport(2, InstallRequest(), { index ->
                    if (index == 0) ipa().inputStream() else byteArrayOf(1).inputStream()
                }, fileName = { index ->
                    assertEquals(1, index)
                    name
                })
            }
            assertEquals(name == "Broken.ipa", failure.message.orEmpty().contains("「"))
            assertTrue(folder.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun validatesImportCountBeforeOpeningAndAcceptsSixteenDistinctApps() {
        for (count in listOf(0, 17)) {
            assertThrows(IllegalArgumentException::class.java) {
                store.prepareImport(count, InstallRequest(), { error("unexpected open") })
            }
        }
        store.prepareImport(16, InstallRequest(), { named("org.hakios.app$it").inputStream() }).use { it.save() }
        assertEquals(16, store.items().size)
    }

    @Test fun writeFailureRollsBackNewAndReplacedArchives() {
        val old = folder.newFile("old.ipa").apply { writeText("previous") }
        val targets = listOf(old, folder.root.resolve("new.ipa"), folder.root.resolve("last.ipa"))
        assertThrows(java.io.IOException::class.java) {
            IpaImportJournal(folder.root).publish(targets) { index ->
                if (index == 2) throw java.io.IOException()
                targets[index].writeText("new")
            }
        }
        assertEquals("previous", folder.root.listFiles()!!.single().readText())
        assertTrue(old.exists())
    }

    @Test fun reopeningRestoresAnInterruptedImportButKeepsACommittedOne() {
        val original = ipa(binary)
        val replacement = ipa()
        val luma = named("org.hakios.luma")
        for (committed in listOf(false, true)) {
            val backup = folder.newFolder(if (committed) ".imported" else ".importing")
            backup.resolve("org.hakios.orbit.ipa").writeBytes(original)
            backup.resolve("org.hakios.luma.ipa.absent").createNewFile()
            folder.root.resolve("org.hakios.orbit.ipa").writeBytes(replacement)
            folder.root.resolve("org.hakios.luma.ipa").writeBytes(luma)
            val saved = IpaLibrary(folder.root).items()
            assertFalse(backup.exists())
            assertEquals(if (committed) 2 else 1, saved.size)
            val orbit = saved.single { it.info?.id == "org.hakios.orbit" }
            assertArrayEquals(if (committed) replacement else original, orbit.file.readBytes())
        }
    }

    @Test fun batchPreflightRejectsAChangedPackageOrStalePlanBeforeListening() {
        val state = QemuState(folder.root, SystemImage(folder.newFile("batch.apfs").apply { writeBytes(ByteArray(4096)) }))
        val inventory = AppInventory(state.image.sha256, emptyList())
        stage(ipa()).use { it.save() }
        stage(ipa(xml.replace("org.hakios.orbit", "org.hakios.luma").toByteArray())).use { it.save() }
        val files = store.items().sortedBy { it.info!!.id }
        val items = files.map { file -> store.select(file, true) { false }.copy(plan = inventory.plan(file.info!!)) }
        fun rejected(list: List<IpaSelection>, id: String) {
            val failure = assertThrows(IllegalStateException::class.java) { store.serveBatch(InstallBatch(list), state) { false } }
            assertTrue(failure.message.orEmpty().contains(id))
            java.io.RandomAccessFile(state.disk, "r").use {
                it.seek(1536)
                assertArrayEquals(ByteArray(1024), ByteArray(1024).also(it::readFully))
            }
        }
        val batch = InstallBatch(items)
        store.serveBatch(batch, state) { false }.use { assertNull(it.actionResult()) }
        val stale = InstallPlan(state.image.sha256, InstallKind.UPDATE, "old", 3, "2", "1")
        rejected(listOf(items.first(), items.last().copy(plan = stale)), items.last().id)
        rejected(items.map { it.copy(plan = it.plan!!.copy(image = "other")) }, items.first().id)
        stage(ipa(xml.replace("<string>2</string>", "<string>3</string>").toByteArray())).use { it.save() }
        rejected(items, items.last().id)
        files.last().file.writeText("invalid")
        rejected(items, items.last().id)
        store.remove(files.first())
        rejected(items, items.first().id)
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

    @Test fun preflightChecksSampleContentsInPreviewAndAfterReplacement() {
        val original = ipa()
        val preflight = WindowPreflight(WindowApp.samples) { _, _ -> stage(original) }
        val request = InstallRequest()
        val modified = ipa(exe = arm.clone().apply { this[31] = 1 })
        for ((bytes, expected) in listOf(ipa(comment = "new archive") to WindowApp.ORBIT,
                modified to null, ipa(extra = app + "extra") to null)) {
            val actual = stage(bytes).use {
                val result = preflight.check(it, request)
                it.save()
                result
            }
            val saved = store.items().single()
            assertNotNull(actual)
            assertEquals(actual, preflight.check(saved, request))
            assertArrayEquals(bytes, saved.file.readBytes())
            assertEquals(expected, actual?.matched)
            assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
        }
    }

    @Test fun preflightRequiresTheEntireRegisteredArchiveAndSkipsUnknownPackages() {
        val bytes = named("org.hakios.reader")
        val selection = savedCopy(bytes)
        val developer = WindowApp.developer(selection.id, "Reader", 410, 720, selection.sha256)
        val preflight = WindowPreflight(listOf(developer)) { _, _ -> error("no sample") }
        val request = InstallRequest()
        assertEquals(developer, preflight.check(store.items().single(), request)?.matched)
        val changed = ipa(xml.replace("org.hakios.orbit", selection.id).toByteArray(), comment = "new ZIP")
        batch(changed, named("org.hakios.other")).use { pending ->
            val checks = pending.entries.map { checkNotNull(preflight.check(it, request)) }
            assertTrue(checks.all { it.matched == null })
            assertTrue(checks[0].message.contains(selection.sha256.take(12)))
            assertTrue(checks[1].message.contains("未登记"))
            pending.save()
        }
        assertTrue(store.items().all { preflight.check(it, request)?.matched == null })
        val missing = store.items().single { it.info?.id == "org.hakios.other" }
        assertNull(preflight.check(missing.copy(info = null), request))
        assertNull(preflight.check(missing.copy(info = missing.info!!.copy(unsupportedPlatform = "macOS")), request))
    }

    @Test fun preflightFailureDoesNotLoseTheImportOrSwallowCancellation() {
        val request = InstallRequest()
        val preflight = WindowPreflight(WindowApp.samples) { _, _ -> throw java.io.IOException() }
        stage(ipa()).use {
            val result = checkNotNull(preflight.check(it, request))
            assertNull(result.matched)
            assertTrue(result.message.contains("无法核对"))
            request.cancel()
            assertThrows(InterruptedIOException::class.java) { preflight.check(it, request) }
            it.save()
        }
        assertEquals("org.hakios.orbit", store.items().single().info?.id)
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

    private fun buildVersion(platform: Int, minimum: Int = 0x100500) =
        ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x32).putInt(32).putInt(platform).putInt(minimum).putInt(0x1a0200).putInt(1)
            .putInt(3).putInt(0x010000).array()

    private fun legacy(command: Int, minimum: Int) = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(command).putInt(16).putInt(minimum).putInt(0x100500).array()

    private fun program(vararg commands: ByteArray, subtype: Int = 0): ByteArray {
        val bytes = commands.sumOf { it.size }
        val output = ByteBuffer.allocate(32 + bytes).order(ByteOrder.LITTLE_ENDIAN).put(arm)
            .putInt(8, subtype).putInt(16, commands.size).putInt(20, bytes)
        for (command in commands) output.put(command)
        return output.array()
    }

    private fun universal(wide: Boolean, first: ByteArray, second: ByteArray): ByteArray {
        val offset = 80
        val table = ByteBuffer.allocate(offset + first.size + second.size)
            .putInt(if (wide) 0xcafebabf.toInt() else 0xcafebabe.toInt()).putInt(2)
        fun slice(subtype: Int, start: Int, size: Int) {
            table.putInt(0x0100000c).putInt(subtype)
            if (wide) table.putLong(start.toLong()).putLong(size.toLong()).putInt(3).putInt(0)
            else table.putInt(start).putInt(size).putInt(3)
        }
        slice(2, offset + first.size, second.size)
        slice(0, offset, first.size)
        table.position(offset)
        return table.put(first).put(second).array()
    }

    @Test fun simulatorPackagesAreTransferOnlyAcrossReopeningSchedulingAndGuestDelivery() {
        val bytes = ipa(binary, program(buildVersion(7)))
        stage(bytes).use {
            assertEquals("iOS 模拟器", it.info.unsupportedPlatform)
            assertTrue(it.info.compatibilityNote!!.contains("临时目录"))
            assertThrows(IllegalStateException::class.java) {
                it.unpackForUserspace(folder.root, it.info.id, it.sha256)
            }
            it.save()
        }
        val item = IpaLibrary(folder.root).items().single()
        val info = checkNotNull(item.info)
        assertEquals("iOS 模拟器", info.unsupportedPlatform)
        assertThrows(IllegalStateException::class.java) { AppInventory("image", emptyList()).plan(info) }
        val installed = SavedApp(info.copy(unsupportedPlatform = null), "image", 2, "bundle")
        assertThrows(IllegalStateException::class.java) { AppInventory("image", listOf(installed)).plan(info) }
        assertThrows(IllegalStateException::class.java) { store.select(item, true) { false } }
        val transfer = store.select(item) { false }
        val disk = folder.newFile("state").apply { writeBytes(ByteArray(4096)) }
        assertThrows(IllegalStateException::class.java) {
            store.serve(transfer.copy(installBytes = bytes.size.toLong()), disk) { false }.close()
        }
        assertArrayEquals(ByteArray(4096), disk.readBytes())
        store.serve(transfer, disk) { false }.use { assertFalse(transfer.install) }
        assertArrayEquals(bytes, item.file.readBytes())
    }

    @Test fun usesStricterMinimumAcrossBinaryPlistAndDeviceCommandsWithoutReadingSdkAsMinimum() {
        fun checkOS(plist: ByteArray, version: Int, expected: String, warned: Boolean) {
            stage(ipa(plist, program(buildVersion(2, version)))).use {
                assertEquals(expected, it.info.minimumOS)
                assertEquals(warned, it.info.compatibilityNote != null)
                assertNull(it.info.unsupportedPlatform)
                assertEquals(InstallKind.INSTALL, AppInventory("image", emptyList()).plan(it.info).kind)
            }
        }
        checkOS(binary, 0x0e0000, "16.0", false)
        checkOS(binary, 0x100500, "16.5", false)
        checkOS(binary, 0x100501, "16.5.1", true)
        checkOS(xml.toByteArray(), 0x110201, "17.2.1", true)
        val higher = xml.replace("<key>Other</key>", "<key>MinimumOSVersion</key><string>16.10</string><key>Other</key>")
        checkOS(higher.toByteArray(), 0x100600, "16.10", true)
    }

    @Test fun legacyDeploymentCommandsAndMultiPlatformExecutablesAreDistinguished() {
        stage(ipa(exe = program(legacy(0x25, 0x0c0302)))).use {
            assertEquals("12.3.2", it.info.minimumOS)
            assertNull(it.info.compatibilityNote)
        }
        for ((cmd, name) in listOf(0x24 to "macOS", 0x2f to "tvOS", 0x30 to "watchOS")) {
            stage(ipa(exe = program(legacy(cmd, 0x100000)))).use { assertEquals(name, it.info.unsupportedPlatform) }
        }
        for (commands in listOf(arrayOf(buildVersion(6), buildVersion(2)), arrayOf(buildVersion(2), buildVersion(6)))) {
            stage(ipa(exe = program(*commands))).use {
                assertNull(it.info.unsupportedPlatform)
                assertEquals("16.5", it.info.minimumOS)
            }
        }
        stage(ipa(binary, arm)).use { assertNull(it.info.compatibilityNote) }
    }

    @Test fun distinguishesArm64PlatformsEvenWithMatchingBundleMetadata() {
        for ((platform, name) in listOf(1 to "macOS", 3 to "tvOS", 4 to "watchOS", 6 to "Mac Catalyst",
            8 to "tvOS 模拟器", 9 to "watchOS 模拟器", 11 to "visionOS", 12 to "visionOS 模拟器")) {
            stage(ipa(binary, program(buildVersion(platform)))).use { assertEquals(name, it.info.unsupportedPlatform) }
        }
    }

    @Test fun scansBothFatFormatsInPhysicalOrderAndUsesOnlyDeviceDeploymentTargets() {
        for (wide in listOf(false, true)) {
            val device = program(buildVersion(2, 0x110001))
            val simulator = program(buildVersion(7), subtype = 2)
            stage(ipa(exe = universal(wide, device, simulator))).use {
                assertNull(it.info.unsupportedPlatform)
                assertEquals("17.0.1", it.info.minimumOS)
            }
            stage(ipa(exe = universal(wide, program(buildVersion(6)), simulator))).use {
                assertNotNull(it.info.unsupportedPlatform)
            }
            stage(ipa(exe = universal(wide, program(buildVersion(1)), program(buildVersion(2), subtype = 2)))).use {
                assertEquals("16.5", it.info.minimumOS)
                assertNull(it.info.unsupportedPlatform)
            }
        }
    }

    @Test fun canCancelWhileAdvancingToAnotherArchitectureWithoutReadingItsBody() {
        val first = program(buildVersion(7)) + ByteArray(256 * 1024)
        val bytes = universal(true, first, program(buildVersion(2), subtype = 2))
        val input = bytes.inputStream()
        val reader = IpaExecutable(input, bytes.size.toLong()) {
            if (bytes.size - input.available() >= 65536) throw InterruptedIOException()
        }
        assertThrows(InterruptedIOException::class.java) { reader.inspect() }
        assertTrue(input.available() >= 128 * 1024)
    }

    @Test fun malformedCommandTablesCannotReadIntoOtherSlicesOrReplaceSavedCopies() {
        val valid = program(buildVersion(2))
        for ((offset, value) in listOf(16 to -1, 16 to 0, 16 to 2, 20 to 40, 20 to -1,
            36 to 0, 36 to 31, 36 to 40, 52 to 2, 52 to -1)) {
            val invalid = ByteBuffer.wrap(valid.copyOf()).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value).array()
            reject(ipa(exe = invalid))
        }
        reject(ipa(exe = program(buildVersion(2).copyOf(16))))
        for (wide in listOf(false, true)) {
            val fat = universal(wide, valid, program(buildVersion(2), subtype = 2))
            val table = ByteBuffer.wrap(fat)
            if (wide) table.putLong(56, 40) else table.putInt(40, 40)
            reject(ipa(exe = fat))
            if (wide) table.putLong(16, 88) else table.putInt(16, 88)
            reject(ipa(exe = fat))
        }
        val bytes = ipa(exe = valid)
        stage(bytes).use { it.save() }
        assertThrows(IllegalArgumentException::class.java) { stage(ipa(exe = valid.copyOf(48))).close() }
        assertArrayEquals(bytes, store.items().single().file.readBytes())
    }

    private fun link(path: String, command: Int = 0xc, flags: Int? = null): ByteArray {
        val name = path.toByteArray()
        val header = when {
            flags != null -> 28
            command == 0x8000001c.toInt() -> 12
            else -> 24
        }
        val size = (header + name.size + 8) and -8
        val data = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(size).putInt(header)
        if (flags != null) data.putInt(0x1a741800).putInt(0).putInt(0).putInt(flags)
        data.position(header)
        return data.put(name).array()
    }

    private fun runPath(path: String) = link(path, 0x8000001c.toInt())

    private fun dylib(vararg commands: ByteArray, subtype: Int = 0) =
        ByteBuffer.wrap(program(*commands, subtype = subtype)).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(12, 6).array()

    @Test fun followsRequiredFrameworksAndInheritedPathsWhenReopeningAnIpa() {
        val main = program(buildVersion(2, 0x100000), link("@rpath/Kit.framework/Kit"),
            runPath("@executable_path/Frameworks"))
        val kit = dylib(legacy(0x25, 0x100300), link("@rpath/libCore.dylib", 0x8000001f.toInt()))
        val core = dylib(buildVersion(2, 0x110201), link("@loader_path/Kit.framework/Kit", 0x80000023.toInt()))
        val files = mapOf("Frameworks/Kit.framework/Kit" to kit, "Frameworks/libCore.dylib" to core,
            "Frameworks/Unused.dylib" to dylib(buildVersion(2, 0x130000)),
            "PlugIns/Widget.appex/Frameworks/libCore.dylib" to dylib(buildVersion(7)))
        val bytes = ipa(binary, main, libraries = files)
        val checked = stage(bytes).use {
            assertEquals(2, it.info.libraryCount)
            assertEquals("17.2.1", it.info.minimumOS)
            assertTrue(it.info.compatibilityNote!!.contains("libCore.dylib"))
            assertNull(it.info.libraryIssue)
            it.save()
            it.info
        }
        val saved = store.items().single()
        assertEquals(checked, saved.info)
        assertArrayEquals(bytes, saved.file.readBytes())
        assertTrue(store.select(saved, true) { false }.install)
    }

    @Test fun resolvesTheNearestRunPathBeforeInheritedPathsAndFallsBackPastUnusableLibraries() {
        val main = program(buildVersion(2), runPath("@executable_path/Frameworks"),
            link("@executable_path/Frameworks/Kit.framework/Kit"))
        val kit = dylib(runPath("@loader_path/../Private"), link("@rpath/libCore.dylib"))
        val privatePath = "Frameworks/Private/libCore.dylib"
        val files = mapOf("Frameworks/Kit.framework/Kit" to kit,
            "Frameworks/libCore.dylib" to dylib(buildVersion(2, 0x110100)))
        for ((local, expected) in listOf(dylib(buildVersion(2)) to "16.5",
                dylib(buildVersion(7)) to "17.1", byteArrayOf(0) to "17.1")) {
            stage(ipa(exe = main, libraries = files + (privatePath to local))).use {
                assertEquals(expected, it.info.minimumOS)
                assertEquals(2, it.info.libraryCount)
                assertNull(it.info.libraryIssue)
            }
        }
    }

    @Test fun reportsMissingAndIncompatibleRequiredLibrariesWithoutBlockingTransfers() {
        val path = "Frameworks/libLight.dylib"
        val main = program(buildVersion(2), link("@loader_path/$path"))
        val versions = listOf(null to "未在应用包中找到", dylib(buildVersion(7)) to "iOS 模拟器",
            dylib(legacy(0x24, 0x100000)) to "macOS", arm to "ARM64", byteArrayOf(1) to "ARM64",
            ByteBuffer.wrap(dylib()).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 0x01000007).array() to "ARM64")
        for ((lib, reason) in versions) {
            val files = if (lib == null) emptyMap() else mapOf(path to lib)
            stage(ipa(exe = main, libraries = files)).use {
                val note = it.info.compatibilityNote.orEmpty()
                assertTrue(note, reason in note && "libLight.dylib" in note)
                assertNull(it.info.unsupportedPlatform)
                assertEquals(0, it.info.libraryCount)
                assertEquals(InstallKind.INSTALL, AppInventory("disk", emptyList()).plan(it.info).kind)
                it.save()
            }
            assertFalse(store.select(store.items().single()) { false }.install)
        }
    }

    @Test fun ignoresWeakAndSystemDependenciesAndUnreferencedFiles() {
        val main = program(buildVersion(2), runPath("@executable_path/Frameworks"),
            link("/System/Library/Frameworks/UIKit.framework/UIKit"), link("/usr/lib/libSystem.B.dylib"),
            link("@rpath/libswiftCore.dylib"), link("@rpath/Weak", 0x80000018.toInt()),
            link("@rpath/Optional", flags = 1), link("@rpath/Lazy", 0x20), link("@rpath/Id", 0xd))
        val files = mapOf("Frameworks/Weak" to dylib(buildVersion(7)), "Frameworks/Optional" to dylib(buildVersion(1)),
            "Frameworks/Other" to dylib(buildVersion(2, 0x120000)))
        stage(ipa(exe = main, libraries = files)).use {
            assertEquals(0, it.info.libraryCount)
            assertNull(it.info.compatibilityNote)
        }
    }

    @Test fun skipsOtherPlatformsAndUsesOneCopyOfEachReachableLibrary() {
        for (wide in listOf(false, true)) {
            val main = universal(wide, program(buildVersion(7), link("@executable_path/SimulatorOnly")),
                program(buildVersion(2), link("@executable_path/Shared"),
                    link("@loader_path/Folder/../Shared", flags = 2), subtype = 2))
            val lib = universal(wide, dylib(buildVersion(7), link("@loader_path/SimulatorOnly")),
                dylib(buildVersion(2, 0x100501), subtype = 2))
            stage(ipa(exe = main, libraries = mapOf("Shared" to lib))).use {
                assertNull(it.info.libraryIssue)
                assertEquals(1, it.info.libraryCount)
                assertEquals("16.5.1", it.info.minimumOS)
                assertEquals("Shared", it.info.minimumLibrary)
            }
        }
    }

    @Test fun doesNotFollowLibraryPathsOutOfTheMainBundle() {
        val main = program(buildVersion(2), runPath("@executable_path/../Other"), link("@rpath/Outside"),
            link("@loader_path/../../Outside"), link("@executable_path/../../../Payload/Orbit.app/Inside"))
        stage(ipa(exe = main, libraries = mapOf("Inside" to dylib(buildVersion(1))))).use {
            assertNull(it.info.compatibilityNote)
            assertEquals(0, it.info.libraryCount)
        }
    }

    @Test fun malformedLoadCommandNamesStayWithinTheirOwnCommand() {
        for (command in listOf(0xc, 0x8000001c.toInt())) {
            val name = link("@loader_path/Lib", command)
            for (offset in listOf(0, 8, name.size, Int.MAX_VALUE)) {
                val bad = ByteBuffer.wrap(name.copyOf()).order(ByteOrder.LITTLE_ENDIAN).putInt(8, offset).array()
                reject(ipa(exe = program(bad, buildVersion(2))))
            }
            val unterminated = name.copyOf()
            unterminated.fill(97, if (command == 0xc) 24 else 12)
            reject(ipa(exe = program(unterminated, buildVersion(2))))
        }
    }

    @Test fun stopsLongDependencyChainsAndPreservesTheManifestMinimum() {
        val path = "@executable_path/Lib"
        val files = (0..512).associate { "Lib$it" to dylib(buildVersion(2, 0xe0000), link("$path${it + 1}")) }
        stage(ipa(binary, program(link("${path}0")), libraries = files)).use {
            assertEquals("16.0", it.info.minimumOS)
            assertEquals(512, it.info.libraryCount)
            assertTrue(it.info.libraryIssue!!.contains("未能检查全部"))
            assertNull(it.info.minimumLibrary)
        }
    }

    @Test fun cancelsBeforeTransferringAnAppWithALargeUniversalDependency() {
        val first = dylib(buildVersion(7)) + ByteArray(4 * 1024 * 1024)
        val lib = universal(true, first, dylib(buildVersion(2), subtype = 2))
        val bytes = ipa(exe = program(link("@loader_path/Kit")), libraries = mapOf("Kit" to lib))
        stage(bytes).use { it.save() }
        val item = store.items().single()
        assertEquals(1, item.info!!.libraryCount)
        val selection = store.select(item, true) { false }
        val disk = folder.newFile("state").apply { writeBytes(ByteArray(4096)) }
        var checks = 0
        assertThrows(InterruptedIOException::class.java) {
            store.serve(selection, disk) { ++checks >= 40 }.close()
        }
        assertArrayEquals(ByteArray(4096), disk.readBytes())
        assertArrayEquals(bytes, item.file.readBytes())
    }

    @Test fun limitsPathCountAndStorageWithoutLosingTheMainDeploymentTarget() {
        val repeated = runPath("@loader_path/Frameworks")
        val long = runPath("@executable_path/" + "x".repeat(1000))
        for (paths in listOf(Array(4097) { repeated }, Array(1050) { long })) {
            stage(ipa(exe = program(*paths, buildVersion(2, 0x110200)))).use {
                assertTrue(it.info.libraryIssue!!.contains("未能检查全部"))
                assertTrue(it.info.compatibilityNote!!.contains("17.2"))
                assertEquals(0, it.info.libraryCount)
            }
        }
    }
}
