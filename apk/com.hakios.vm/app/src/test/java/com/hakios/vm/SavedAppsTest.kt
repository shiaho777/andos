package com.hakios.vm

import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
    private fun save(generation: Long, vararg files: Pair<String, ByteArray>, invalid: Boolean = false,
                     kinds: Map<String, Int> = emptyMap(), flags: Map<String, Int> = emptyMap(),
                     times: List<String> = emptyList()) {
        val slot = ((generation - 1) % 2).toInt()
        val content = ByteArrayOutputStream()
        for ((name, data) in files) {
            val bytes = name.toByteArray()
            val entry = buffer(48).putInt(kinds[name] ?: 2).putInt(16, flags[name] ?: 0)
                .putInt(20, bytes.size).putInt(24, 1).putLong(40, data.size.toLong())
            content.write(entry.array())
            content.write(bytes)
            content.write(buffer(8).putInt(1).putInt(4).array())
            content.write("xdata".toByteArray())
            content.write(data)
            while (content.size() % 8 != 0) content.write(0)
        }
        for (name in times) {
            val bytes = name.toByteArray()
            content.write(buffer(48).putInt(5).putInt(20, bytes.size).array())
            content.write(bytes)
            while (content.size() % 8 != 0) content.write(0)
        }
        val archive = content.toByteArray()
        val header = buffer(56).put("RDWVAR\u0000\u0000".toByteArray()).putInt(1).putInt(slot)
            .putLong(generation).putLong(archive.size.toLong()).putLong(files.size.toLong() + times.size)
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

    @Test fun savedMetalRequirementSurvivesWithoutTheImportedPackage() {
        val contents = info().decodeToString().replace("</dict>", "<key>UIRequiredDeviceCapabilities</key>" +
            "<dict><key>metal</key><true/></dict></dict>")
        save(1, path to contents.toByteArray())
        val app = apps().single()
        assertTrue(app.info.requiresMetal)
        assertFalse(app.request(AppOperation.REMOVE).opensMetalApp)
        val open = app.request(AppOperation.OPEN)
        assertTrue(open.opensMetalApp)
        assertThrows(IllegalStateException::class.java) {
            SavedAppSession.open(state, open.copy(requiresMetal = false)) { false }
        }
        SavedAppSession.open(state, open) { false }.use { assertEquals(open, it.action) }
    }

    private fun apps() = SavedApps.read(state.disk, image.sha256) { false }

    private val root = "mobile/Containers/Data/Application/BA524D84-3512-48FE-981B-D237EDB47ED3"
    private val other = "mobile/Containers/Data/Application/$uuid"
    private fun owner(directory: String, identifier: String = id) =
        "$directory/.com.apple.mobile_container_manager.metadata.plist" to
            "<plist version=\"1.0\"><dict><key>MCMMetadataIdentifier</key><string>$identifier</string></dict></plist>".toByteArray()

    private fun inventory() = SavedApps.inventory(state.disk, image.sha256) { false }

    @Test fun resolvesIconsByScaleAndBundleAfterVerifyingTheSave() {
        val base = path.substringBeforeLast('/')
        val plist = info().decodeToString().replace("</dict>", "<key>CFBundleIconFile</key><string>Launch.png</string></dict>").toByteArray()
        val small = testIcon(24)
        val large = testIcon(36)
        save(1, "$base/Launch@2x.png" to small, path to plist, "$base/Launch@3x~iphone.png" to large,
            "$base/PlugIns/Launch.png" to testIcon(48), "$base.other.app/Launch.png" to testIcon(52))
        save(2, path to plist, "$base/Launch@3x.png" to testIcon(42), invalid = true)
        val attempts = mutableListOf<Int>()
        val inventory = SavedApps.inventory(state.disk, image.sha256, { app, bytes ->
            assertEquals(1L, app.generation)
            attempts.add(AppIcon.side(bytes))
            bytes.contentEquals(small)
        }) { false }
        assertEquals(listOf(36, 24), attempts)
        assertEquals(1L, inventory.storage!!.generation)
        assertEquals(apps(), inventory.apps)
    }

    @Test fun ignoresDuplicateLinkedAndOversizeIconsAndAmbiguousApps() {
        val base = path.substringBeforeLast('/')
        val link = "$base/Icon@2x.png"
        val icon = testIcon()
        save(1, path to info(), "$base/Icon.png" to icon, "$base/ICON.png" to icon,
            link to icon, "$base/Icon@3x.png" to ByteArray(AppIcon.MAX_BYTES + 1), kinds = mapOf(link to 4))
        val first = SavedApps.inventory(state.disk, image.sha256, { _, _ -> error("unexpected icon") }) { false }
        assertEquals(id, first.apps.single().info.id)
        save(2, path to info(), path.replace("Orbit.app", "Other.app") to info("org.other"), "$base/Icon.png" to icon)
        val next = SavedApps.inventory(state.disk, image.sha256, { _, _ -> error("ambiguous icon") }) { false }
        assertEquals(2, next.apps.size)
    }

    @Test fun countsRegularFilesInTheVerifiedBundleAndPrivateContainerOnly() {
        val meta = owner(root)
        val appDir = path.substringBeforeLast('/')
        val link = "$root/Documents/shortcut"
        val hard = "$root/Library/Caches/mirror"
        val large = ByteArray(1048577)
        save(1, "$root/Documents/work/file" to large, "$appDir/Frameworks/Engine" to large,
            "$root/Documents2/a" to ByteArray(11), "$root/Library/Caches/b" to ByteArray(23),
            "$root/Library/Caches2/b" to ByteArray(37), "$other/Documents/secret" to large,
            "$root/tmp/state" to ByteArray(3), "$appDir/PlugIns/Ext.appex/Info.plist" to ByteArray(8),
            link to "target".toByteArray(), hard to "target".toByteArray(),
            owner(other, "org.other"), path to info(), meta, kinds = mapOf(link to 3, hard to 4))
        val inventory = inventory()
        assertEquals(apps(), inventory.apps)
        val storage = checkNotNull(inventory.storage)
        val usage = storage[inventory.apps.single()]
        assertEquals(large.size + info().size + 8L, usage.bundle)
        assertEquals(AppDataSize(large.size.toLong(), 23L, meta.second.size + 51L), usage.data)
        assertEquals(usage.bundle!! + usage.data!!.total, usage.total)
        val head = SavedApps.documentTarget(state.disk, inventory.apps.single(), InstallRequest()).first
        assertEquals(head.size, storage.used)
        assertEquals(SavedApps.SLOT - SavedApps.BLOCK - head.size, storage.free)
    }

    @Test fun ranksCompleteSizesFirstAndLeavesUnconfirmedDataUnknown() {
        val second = path.replace(uuid, root.substringAfterLast('/'))
        val third = path.replace(uuid, "EE0124C2-A9AF-44F0-87EE-8AE1F61F3FA7")
        save(1, path to info(), second to info("org.second"), third to info("org.third"),
            owner(other, "org.second"), owner(root), "$other/Documents/large" to ByteArray(8000))
        val inventory = inventory()
        val storage = checkNotNull(inventory.storage)
        val order = storage.largestFirst(inventory.apps.reversed())
        assertEquals(listOf("org.second", id, "org.third"), order.map { it.info.id })
        assertNull(storage[order.last()].total)
        assertEquals(info("org.third").size.toLong(), storage[order.last()].bundle)
        for (owners in listOf(listOf(owner(root), owner(other)), listOf(owner(root, id.uppercase())),
            listOf(owner(root), owner(root, "org.other")))) {
            save(2, path to info(), *owners.toTypedArray())
            val ambiguous = inventory()
            assertNull(ambiguous.storage!![ambiguous.apps.single()].data)
        }
        save(3, path to info(), second to info(id.uppercase()), owner(root))
        val duplicate = inventory()
        for (app in duplicate.apps) assertNull(duplicate.storage!![app].data)
    }

    @Test fun storageFollowsTheSameValidGenerationAndSupportsCancellation() {
        assertNull(inventory().storage)
        save(1, path to info(), owner(root), "$root/Documents/test" to ByteArray(45))
        save(2, path to info(), owner(root), "$root/Documents/test" to ByteArray(76543), invalid = true)
        val fallback = inventory()
        val storage = checkNotNull(fallback.storage)
        assertEquals(1L, storage.generation)
        assertEquals(45L, storage[fallback.apps.single()].data?.documents)
        assertThrows(InterruptedIOException::class.java) { SavedApps.inventory(state.disk, image.sha256) { true } }
        save(3)
        assertEquals(0L, inventory().storage!!.used)
        assertTrue(inventory().apps.isEmpty())
    }

    private fun export(app: SavedApp, request: InstallRequest = InstallRequest()) =
        SavedApps.documents(state.disk, app, folder.root, request)

    @Test fun exportsOnlyRegularDocumentsFromTheMatchingDataContainer() {
        val note = ByteArray(187121) { (it * 19).toByte() }
        val link = "$root/Documents/link"
        val hard = "$root/Documents/hard"
        save(1, "$root/Documents/笔记/会议.txt" to note, path to info(), owner(other, "org.other"), owner(root),
            "$other/Documents/secret" to note, "$root/Library/secret" to note, "$root/Documents2/no" to note,
            "$root/Documents/empty" to byteArrayOf(), link to "target".toByteArray(), hard to "target".toByteArray(),
            kinds = mapOf(link to 3, hard to 4))
        val app = apps().single()
        val result = ByteArrayOutputStream()
        export(app).use {
            assertEquals(2, it.count)
            assertEquals(note.size.toLong(), it.bytes)
            assertFalse(folder.root.listFiles()!!.any { f -> f.name.endsWith(".zip") })
            save(2, path to info(), owner(root), "$root/Documents/different" to note)
            it.writeTo(result, InstallRequest())
        }
        ZipInputStream(result.toByteArray().inputStream()).use {
            assertEquals("Documents/笔记/会议.txt", it.nextEntry.name)
            assertArrayEquals(note, it.readBytes())
            assertEquals("Documents/empty", it.nextEntry.name)
            assertEquals(-1, it.read())
            assertNull(it.nextEntry)
        }
        assertThrows(IllegalStateException::class.java) { export(app) }
    }

    @Test fun rejectsAmbiguousDataContainersAndStaleSelections() {
        val doc = "$root/Documents/test" to byteArrayOf(3)
        for (owners in listOf(listOf(owner(other)), listOf(owner(root, id.uppercase())),
            listOf(owner(root), owner(other)), listOf(owner(root), owner(root, "other")),
            listOf(owner(root), owner(other, id.uppercase())))) {
            save(1, path to info(), doc, *owners.toTypedArray())
            val app = apps().single()
            assertThrows(IllegalStateException::class.java) { export(app) }
        }
        save(1, path to info(), doc, owner(root))
        val app = apps().single()
        assertThrows(IllegalStateException::class.java) { export(app.copy(container = "another")) }
        assertThrows(IllegalStateException::class.java) { export(app.copy(generation = 2)) }
    }

    @Test fun rejectsDuplicateOrUnsafeDocumentPathsAndEmptyFolders() {
        val base = "$root/Documents/"
        val file = base + "ok" to byteArrayOf()
        for (name in listOf("ok", "../note", "folder/./note", "a//b", "/abs", "x:y", "a\\b", "a\u0000b")) {
            save(1, path to info(), owner(root), file, base + name to byteArrayOf())
            assertThrows(IllegalStateException::class.java) { export(apps().single()) }
        }
        save(1, path to info(), owner(root))
        assertThrows(IllegalStateException::class.java) { export(apps().single()) }
    }

    @Test fun corruptArchiveDoesNotLeakEntriesAndBothStagesAreCancellable() {
        save(1, path to info(), owner(root), "$root/Documents/original" to byteArrayOf(1))
        save(2, path to info(), owner(root), "$root/Documents/corrupt" to byteArrayOf(2), invalid = true)
        val app = apps().single()
        val cancelled = InstallRequest().apply { cancel() }
        assertThrows(InterruptedIOException::class.java) { export(app, cancelled) }
        export(app).use {
            val out = ByteArrayOutputStream()
            assertThrows(InterruptedIOException::class.java) { it.writeTo(out, cancelled) }
            assertEquals(0, out.size())
            it.writeTo(out, InstallRequest())
            ZipInputStream(out.toByteArray().inputStream()).use { zip ->
                assertEquals("Documents/original", zip.nextEntry.name)
                assertEquals(1, zip.read())
                assertNull(zip.nextEntry)
            }
        }
        save(1, path to info(), invalid = true)
        assertThrows(IllegalStateException::class.java) { export(app) }
    }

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

    private val cache = "$root/Library/Caches"

    private fun cacheSave(generation: Long = 1, value: Int = 7, extra: List<Pair<String, ByteArray>> = emptyList(),
                          kinds: Map<String, Int> = emptyMap(), flags: Map<String, Int> = emptyMap()) {
        val dirs = generateSequence("$cache/web") { it.substringBeforeLast('/', "").ifEmpty { null } }.toList().reversed()
        val files = dirs.map { it to byteArrayOf() } + listOf(
            path to info(), owner(root), owner(other, "org.other"),
            "$cache/web/body" to ByteArray(90000) { value.toByte() },
            "$cache/empty" to byteArrayOf(), "$cache/shortcut" to "../../Documents/keep".toByteArray(),
            "$root/Library/Caches2/keep" to byteArrayOf(5), "$root/Library/Preferences/state" to byteArrayOf(4),
            "$root/Documents/keep" to byteArrayOf(3), "$root/tmp/file" to byteArrayOf(2),
            "$other/Library/Caches/keep" to byteArrayOf(1)) + extra
        save(generation, *files.toTypedArray(), kinds = dirs.associateWith { 1 } + ("$cache/shortcut" to 3) + kinds, flags = flags)
    }

    private fun records(storage: SaveStorage): Map<String, List<Byte>> {
        val records = mutableMapOf<String, List<Byte>>()
        RandomAccessFile(state.disk, "r").use { file ->
            SavedApps.visit(state.disk, storage.head, InstallRequest()) {
                val length = SaveEditor.aligned(it.data + it.size) - it.start
                records[it.name] = file.readFullyAt(storage.head.offset + it.start, length.toInt()).asList()
            }
        }
        return records
    }

    @Test fun clearsOnlyPrivateCacheFilesPreservingPreviousGenerationAndRawEntries() {
        cacheSave()
        val before = inventory()
        val app = before.apps.single()
        val storage = checkNotNull(before.storage)
        val contents = records(storage)
        assertEquals(2, AppCache.clear(state.disk, app, storage, InstallRequest()))
        val current = inventory()
        val next = checkNotNull(current.storage)
        assertEquals(listOf(app.copy(generation = 2)), current.apps)
        assertEquals(contents - "$cache/web/body" - "$cache/empty", records(next))
        assertEquals(contents, records(storage))
        assertEquals(storage.head.entries - 2, next.head.entries)
        assertEquals(storage.free + contents.getValue("$cache/web/body").size + contents.getValue("$cache/empty").size, next.free)
        val newApp = current.apps.single()
        assertEquals(0L, next[newApp].data!!.caches)
        assertThrows(IllegalStateException::class.java) { AppCache.clear(state.disk, newApp, next, InstallRequest()) }
        assertThrows(IllegalStateException::class.java) { AppCache.clear(state.disk, app, storage, InstallRequest()) }
        assertEquals(2L, inventory().storage!!.generation)
    }

    @Test fun invalidPathsProtectedFilesAndLinkedTargetsAbortCacheClear() {
        fun reject() {
            val before = inventory()
            assertThrows(IllegalStateException::class.java) {
                AppCache.clear(state.disk, before.apps.single(), before.storage!!, InstallRequest())
            }
            assertEquals(before.storage!!.head, inventory().storage!!.head)
            assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
        }
        val link = "$other/Documents/alias"
        cacheSave(extra = listOf(link to "$cache/web/body".toByteArray()), kinds = mapOf(link to 4))
        reject()
        cacheSave(kinds = mapOf("$cache/web" to 3))
        reject()
        for (name in listOf("$cache/../Documents/keep", "$cache/web/Body", "$cache/web/body", "$cache/missing/file")) {
            cacheSave(extra = listOf(name to byteArrayOf(5)))
            reject()
        }
        for (name in listOf("$root/Library", "$cache/web", "$cache/web/body")) {
            cacheSave(flags = mapOf(name to 2))
            reject()
        }
        cacheSave(extra = listOf(owner(other)))
        reject()
    }

    @Test fun cacheClearRechecksSameGenerationCancellationAndImageBeforeCommit() {
        cacheSave()
        val before = inventory()
        val storage = checkNotNull(before.storage)
        val app = before.apps.single()
        cacheSave(value = 8)
        assertThrows(IllegalStateException::class.java) { AppCache.clear(state.disk, app, storage, InstallRequest()) }
        val updated = inventory().storage!!
        val original = records(updated)
        val request = InstallRequest()
        assertThrows(InterruptedIOException::class.java) {
            AppCache.clear(state.disk, app, updated, request) { request.cancel() }
        }
        assertThrows(IllegalStateException::class.java) {
            AppCache.clear(state.disk, app, updated, InstallRequest()) { error("image changed") }
        }
        assertEquals(updated.head, inventory().storage!!.head)
        assertEquals(original, records(updated))
        assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
    }

    private fun resetSave(generation: Long = 1, note: Byte = 7, extra: List<Pair<String, ByteArray>> = emptyList(),
                          kinds: Map<String, Int> = emptyMap(), flags: Map<String, Int> = emptyMap()) {
        val dirs = generateSequence(root) { it.substringBeforeLast('/', "").ifEmpty { null } }.toList().reversed() +
            listOf("Documents", "Documents/notes", "Library", "Library/Preferences", "Library/Caches",
                "Library/Application Support", "SystemData", "tmp", "empty").map { "$root/$it" }
        val files = dirs.map { it to byteArrayOf() } + listOf(
            path to info(), owner(root), owner(other, "org.other"),
            "$root/Documents/notes/diary" to byteArrayOf(note), "$root/Library/Preferences/settings" to byteArrayOf(6),
            "$root/Library/Application Support/store" to ByteArray(70001), "$cache/preview" to ByteArray(512),
            "$root/tmp/upload" to byteArrayOf(), "$root/.local" to byteArrayOf(3),
            "$root/link" to "$other/Documents/safe".toByteArray(),
            "$other/Documents/safe" to byteArrayOf(42), "mobile/Library/Preferences/global.plist" to byteArrayOf(1)
        ) + extra
        save(generation, *files.toTypedArray(), kinds = dirs.associateWith { 1 } + ("$root/link" to 3) + kinds,
            flags = flags, times = dirs.reversed())
    }

    private fun prepareReset(request: InstallRequest = InstallRequest()): AppDataReset {
        val current = inventory()
        return AppDataReset.prepare(state.disk, current.apps.single(), current.storage!!, request)
    }

    @Test fun resetRemovesOnlyPrivateContentsAndKeepsMetadataDirectoryTimesAndPreviousGeneration() {
        resetSave()
        val before = inventory().storage!!
        val original = records(before)
        val reset = prepareReset()
        assertEquals(AppDataReset.Contents(6, 3, 1, 70516), reset.contents)
        assertEquals(before.head, inventory().storage!!.head)
        reset.save(state.disk, InstallRequest())
        val after = inventory()
        val next = after.storage!!
        val app = after.apps.single()
        assertEquals(reset.app.copy(generation = 2), app)
        assertEquals(original, records(before))
        val keep = listOf("Documents", "Library", "Library/Caches", "Library/Preferences", "SystemData", "tmp").map { "$root/$it" } +
            owner(root).first
        assertEquals(original.filterKeys { !it.startsWith("$root/") || it in keep }, records(next))
        assertEquals(before.head.entries - 13, next.head.entries)
        val times = mutableSetOf<String>()
        SavedApps.visit(state.disk, next.head, InstallRequest()) { if (it.kind == 5) times.add(it.name) }
        assertEquals(keep.dropLast(1).toSet(), times.filter { it.startsWith("$root/") }.toSet())
        assertEquals(AppDataSize(0, 0, owner(root).second.size.toLong()), next[app].data)
        assertThrows(IllegalStateException::class.java) { prepareReset() }
        assertThrows(IllegalStateException::class.java) { reset.save(state.disk, InstallRequest()) }
        assertEquals(next.head, inventory().storage!!.head)
    }

    @Test fun resetRefusesAmbiguousOwnersAliasesAndProtectedOrUnsafePaths() {
        fun reject() {
            val head = inventory().storage!!.head
            assertThrows(IllegalStateException::class.java) { prepareReset() }
            assertEquals(head, inventory().storage!!.head)
        }
        resetSave(extra = listOf(owner(other)))
        reject()
        resetSave(kinds = mapOf("$root/Documents" to 3))
        reject()
        resetSave(flags = mapOf("$root/Library/Preferences/settings" to 2))
        reject()
        val alias = "$other/Documents/hard"
        resetSave(extra = listOf(alias to "$root/Documents/notes/diary".lowercase().toByteArray()), kinds = mapOf(alias to 4))
        reject()
        for (bad in listOf("$root/documents", "$root/link/child", "$root/../outside", "$root/tmp/Upload",
            "$root/tmp/.", "$root/tmp/invalid\u0000", "$root/hidden/missing")) {
            resetSave(extra = listOf(bad to byteArrayOf(1)))
            reject()
        }
    }

    @Test fun resetRechecksArchiveIdentityAndCanCancelUntilCommit() {
        resetSave()
        val previous = prepareReset()
        resetSave(note = 8)
        val before = inventory().storage!!
        val unchanged = records(before)
        assertThrows(IllegalStateException::class.java) { previous.save(state.disk, InstallRequest()) }
        val reset = prepareReset()
        val request = InstallRequest()
        assertThrows(InterruptedIOException::class.java) { reset.save(state.disk, request) { request.cancel() } }
        assertThrows(InterruptedIOException::class.java) { prepareReset(InstallRequest().apply { cancel() }) }
        assertThrows(IllegalStateException::class.java) { reset.save(state.disk, InstallRequest()) { error("image changed") } }
        assertEquals(before.head, inventory().storage!!.head)
        assertEquals(unchanged, records(before))
        assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
        resetSave(generation = 2)
        assertThrows(IllegalStateException::class.java) { reset.save(state.disk, InstallRequest()) }
        assertEquals(2L, inventory().storage!!.generation)
    }

    private fun documentSave(gen: Long = 1, extra: List<Pair<String, ByteArray>> = emptyList(),
                             kinds: Map<String, Int> = emptyMap(), invalid: Boolean = false) {
        val folders = generateSequence("$root/Documents") { it.substringBeforeLast('/', "").ifEmpty { null } }
            .toList().reversed()
        val files = folders.map { it to byteArrayOf() } + listOf(path to info(), owner(root),
            "$root/Documents/Orbit.txt" to "old".toByteArray(), "$root/Documents/keep" to "keep".toByteArray(),
            "$root/Library/setting" to byteArrayOf(1, 2, 3)) + extra
        save(gen, *files.toTypedArray(), kinds = folders.associateWith { 1 } + kinds, invalid = invalid)
    }

    private fun archive(vararg files: Pair<String, ByteArray>): ByteArray {
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            for ((name, bytes) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
            }
        }
        return data.toByteArray()
    }

    private fun review(zip: ByteArray, app: SavedApp = apps().single()) =
        DocumentImport.prepare(state.disk, app, folder.root, zip.inputStream(), InstallRequest())

    private fun documents(): Map<String, ByteArray> {
        val result = ByteArrayOutputStream()
        export(apps().single()).use { it.writeTo(result, InstallRequest()) }
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(result.toByteArray().inputStream()).use {
            while (true) {
                val name = it.nextEntry?.name ?: break
                files[name] = it.readBytes()
            }
        }
        return files
    }

    @Test fun remeasuresDocumentsAfterReplacementAndRollback() {
        documentSave()
        fun current(): Pair<SaveStorage, AppStorage> {
            val inventory = inventory()
            val storage = checkNotNull(inventory.storage)
            return storage to storage[inventory.apps.single()]
        }
        val (first, before) = current()
        assertEquals(7L, before.data!!.documents)
        review(archive("Documents/Orbit.txt" to ByteArray(1_000_003))).use { it.save(state.disk, InstallRequest()) }
        val (second, after) = current()
        assertEquals(2L, second.generation)
        assertEquals(first.free - 1_000_000, second.free)
        assertEquals(before.total!! + 1_000_000, after.total)
        assertEquals(before.copy(data = before.data.copy(documents = 1_000_007L)), after)
        RandomAccessFile(state.disk, "rw").use { it.seek(SavedApps.SLOT + 8192); it.write(99) }
        val (restored, usage) = current()
        assertEquals(first.free, restored.free)
        assertEquals(before, usage)
    }

    @Test fun mergesDocumentsPreservingOtherEntriesAndPreviousSlot() {
        documentSave()
        val original = apps().single()
        val file = ByteArray(137921) { (it % 241).toByte() }
        val data = archive("Documents/" to byteArrayOf(), "Documents/Orbit.txt" to file,
            "Documents/相册/子目录/空" to byteArrayOf(), "Documents/相册/" to byteArrayOf(),
            "Documents/相册/照片" to file)
        review(data).use {
            assertEquals(3, it.count)
            assertEquals(1, it.replaced)
            assertEquals(2L * file.size, it.bytes)
            assertEquals(original, apps().single())
            assertFalse(folder.root.listFiles()!!.any { f -> f.extension == "zip" })
            it.save(state.disk, InstallRequest())
        }
        assertEquals(original.copy(generation = 2), apps().single())
        val docs = documents()
        assertEquals(4, docs.size)
        assertArrayEquals(file, docs["Documents/Orbit.txt"])
        assertArrayEquals(file, docs["Documents/相册/照片"])
        assertArrayEquals(byteArrayOf(), docs["Documents/相册/子目录/空"])
        assertArrayEquals("keep".toByteArray(), docs["Documents/keep"])
        review(archive("Documents/Orbit.txt" to byteArrayOf())).use { it.save(state.disk, InstallRequest()) }
        assertEquals(3L, apps().single().generation)
        assertArrayEquals(byteArrayOf(), documents()["Documents/Orbit.txt"])
        RandomAccessFile(state.disk, "rw").use { it.seek(8192); it.write(99) }
        assertEquals(2L, apps().single().generation)
        assertArrayEquals(file, documents()["Documents/Orbit.txt"])
    }

    @Test fun refusesZipConflictsLinksAndUnsafeNames() {
        documentSave()
        val data = byteArrayOf(1)
        for (name in listOf("Library/a", "/Documents/file", "Documents/../a", "Documents/a\\b", "Documents//a",
            "Documents/a:b", "Documents/\u0000", "Documents/.", "Documents/" + "a".repeat(256))) {
            assertThrows(IllegalArgumentException::class.java) { review(archive(name to data)) }
        }
        for ((a, b) in listOf("a" to "A", "a" to "a/b", "a/b" to "a", "é" to "e\u0301", "a/v" to "A/x")) {
            assertThrows(IllegalArgumentException::class.java) {
                review(archive("Documents/$a" to data, "Documents/$b" to data))
            }
        }
        for (name in listOf("orbit.txt", "keep/child")) {
            assertThrows(IllegalStateException::class.java) { review(archive("Documents/$name" to data)) }
        }
        val link = "$root/Documents/link"
        val original = "$root/Documents/Orbit.txt"
        documentSave(extra = listOf(link to "../../Library".toByteArray()), kinds = mapOf(link to 3))
        assertThrows(IllegalStateException::class.java) { review(archive("Documents/link/new" to data)) }
        documentSave(extra = listOf(link to original.toByteArray()), kinds = mapOf(link to 4))
        assertThrows(IllegalStateException::class.java) { review(archive("Documents/Orbit.txt" to data)) }
        assertEquals(1L, apps().single().generation)
    }

    @Test fun failedImportKeepsOriginalAndRejectsStaleReview() {
        documentSave()
        documentSave(2, invalid = true)
        val zip = archive("Documents/Orbit.txt" to "new".toByteArray())
        val corrupt = zip.clone()
        val table = ByteBuffer.wrap(corrupt).order(ByteOrder.LITTLE_ENDIAN)
        val offset = table.getInt(corrupt.size - 6)
        table.putInt(offset + 16, 123)
        assertThrows(IllegalStateException::class.java) { review(corrupt) }
        review(zip).use {
            assertThrows(InterruptedIOException::class.java) {
                val request = InstallRequest()
                it.save(state.disk, request) { request.cancel() }
            }
            assertThrows(IllegalStateException::class.java) {
                it.save(state.disk, InstallRequest()) { error("image changed") }
            }
            assertEquals(1L, apps().single().generation)
            assertFalse(folder.root.listFiles()!!.any { f -> f.extension == "part" })
            assertArrayEquals("old".toByteArray(), documents()["Documents/Orbit.txt"])
            documentSave(1, listOf("$root/Library/new" to byteArrayOf(4)))
            assertThrows(IllegalStateException::class.java) { it.save(state.disk, InstallRequest()) }
            documentSave(2)
            assertThrows(IllegalStateException::class.java) { it.save(state.disk, InstallRequest()) }
        }
        assertArrayEquals("old".toByteArray(), documents()["Documents/Orbit.txt"])
    }

    private fun restore(request: InstallRequest = InstallRequest()): AppDataRestore {
        val current = inventory()
        return AppDataRestore.prepare(state.disk, current.apps.single(), current.storage!!, request)
    }

    private fun rawEntries(storage: SaveStorage): List<Pair<String, List<Byte>>> {
        val result = mutableListOf<Pair<String, List<Byte>>>()
        RandomAccessFile(state.disk, "r").use { file ->
            SavedApps.visit(state.disk, storage.head, InstallRequest()) {
                val length = SaveEditor.aligned(it.data + it.size) - it.start
                result.add(it.name to file.readFullyAt(storage.head.offset + it.start, length.toInt()).asList())
            }
        }
        return result
    }

    @Test fun restoresResetDataAndRetainsBothTheCurrentAndTheRecoveredGeneration() {
        resetSave()
        val original = rawEntries(inventory().storage!!)
        prepareReset().save(state.disk, InstallRequest())
        val reset = inventory().storage!!
        val empty = rawEntries(reset)
        val recovery = restore()
        assertEquals(0, recovery.current.files)
        assertEquals(6, recovery.source.files)
        assertEquals(70516L, recovery.source.bytes)
        assertEquals(1, recovery.source.links)
        assertEquals(9, recovery.source.folders)
        assertEquals(reset.head, inventory().storage!!.head)
        recovery.save(state.disk, InstallRequest())
        val restored = inventory().storage!!
        assertEquals(3L, restored.generation)
        assertEquals(empty, rawEntries(reset))
        fun selected(records: List<Pair<String, List<Byte>>>) =
            records.filter { it.first.startsWith("$root/") && it.first != owner(root).first }
        assertEquals(selected(original), selected(rawEntries(restored)))
        assertArrayEquals(byteArrayOf(7), documents()["Documents/notes/diary"])
        val reverse = restore()
        assertEquals(recovery.current.digest, reverse.source.digest)
        assertEquals(recovery.source.digest, reverse.current.digest)
        reverse.save(state.disk, InstallRequest())
        assertEquals(4L, inventory().storage!!.generation)
        assertEquals(recovery.current.digest, restore().current.digest)
        assertEquals(recovery.source.digest, restore().source.digest)
    }

    @Test fun restoreKeepsCurrentBuildFilesOtherAppsSystemAndContainerIdentity() {
        val program = path.substringBeforeLast('/') + "/Orbit"
        val library = "$other/Library/db"
        val meta = owner(root)
        fun write(gen: Long, value: Byte) {
            val dirs = generateSequence("$root/Documents") { it.substringBeforeLast('/', "").ifEmpty { null } }
                .toList().reversed()
            val files = dirs.map { it to byteArrayOf() } + listOf(
                path to info(), program to byteArrayOf(value), owner(other, "org.other"),
                meta.first to meta.second + ByteArray(value.toInt()) { 32 },
                library to byteArrayOf(value), "mobile/global" to byteArrayOf(value),
                "$root/Documents/test" to byteArrayOf(value), "$root/generation-$gen" to byteArrayOf()
            )
            save(gen, *files.toTypedArray(), kinds = dirs.associateWith { 1 }, times = dirs.reversed())
        }
        write(2, 1)
        val before = rawEntries(inventory().storage!!)
        write(3, 2)
        val current = rawEntries(inventory().storage!!)
        val restore = restore()
        assertEquals(restore.current.bytes, restore.source.bytes)
        restore.save(state.disk, InstallRequest())
        val restored = rawEntries(inventory().storage!!)
        fun isPrivate(name: String) = name.startsWith("$root/") && name != meta.first
        assertEquals(before.filter { isPrivate(it.first) }, restored.filter { isPrivate(it.first) })
        assertEquals(current.filterNot { isPrivate(it.first) }, restored.filterNot { isPrivate(it.first) })
        assertEquals(4L, apps().single().generation)
    }

    @Test fun restoreCanUndoDocumentReplacementAndCacheClearing() {
        resetSave()
        val original = inventory().storage!!
        val zip = archive("Documents/notes/diary" to byteArrayOf(8), "Documents/new" to byteArrayOf(2))
        review(zip).use { it.save(state.disk, InstallRequest()) }
        assertArrayEquals(byteArrayOf(8), documents()["Documents/notes/diary"])
        restore().save(state.disk, InstallRequest())
        assertArrayEquals(byteArrayOf(7), documents()["Documents/notes/diary"])
        assertFalse("Documents/new" in documents())
        val current = inventory()
        AppCache.clear(state.disk, current.apps.single(), current.storage!!, InstallRequest())
        assertEquals(0L, inventory().storage!![apps().single()].data!!.caches)
        restore().save(state.disk, InstallRequest())
        assertEquals(original.used, inventory().storage!!.used)
        assertEquals(512L, inventory().storage!![apps().single()].data!!.caches)
    }

    @Test fun refusesMissingCorruptNonconsecutiveAndIdenticalSources() {
        fun reject() {
            val before = inventory().storage!!.head
            assertThrows(IllegalStateException::class.java) { restore() }
            assertEquals(before, inventory().storage!!.head)
        }
        resetSave()
        reject()
        resetSave(generation = 2)
        reject()
        resetSave(generation = 4, note = 9)
        reject()
        documentSave(gen = 3, invalid = true)
        reject()
        resetSave(generation = 3)
        val source = restore()
        RandomAccessFile(state.disk, "rw").use { file ->
            file.seek(4096 + 52)
            file.writeInt(0)
        }
        reject()
        assertThrows(IllegalStateException::class.java) { source.save(state.disk, InstallRequest()) }
    }

    @Test fun previousAppMustMatchVersionInstallationAndUniqueDataDirectory() {
        resetSave(generation = 2, note = 9)
        fun reject(vararg records: Pair<String, ByteArray>) {
            save(1, *records)
            assertThrows(IllegalStateException::class.java) { restore() }
            assertEquals(2L, apps().single().generation)
        }
        reject(owner(root))
        reject(path to info("org.other"), owner(root))
        reject(path to info().decodeToString().replace("2.0", "1.0").toByteArray(), owner(root))
        reject(path.replace(uuid, root.substringAfterLast('/')) to info(), owner(root))
        reject(path to info(), owner(other))
        reject(path to info(), owner(root), owner(other))
        reject(path to info(), owner(root), owner(root))
        reject(path to info(), path to info(), owner(root))
        resetSave(1, extra = listOf(path.replace("Orbit.app", "Other.app") to info("org.other")))
        assertThrows(IllegalStateException::class.java) { restore() }
    }

    @Test fun checksUnsafeRecordsAndHardLinksInBothGenerations() {
        val external = "$other/Documents/copy"
        for (gen in 1L..2L) {
            resetSave(3 - gen, note = 9)
            fun reject() {
                assertThrows(IllegalStateException::class.java) { restore() }
            }
            resetSave(gen, flags = mapOf("$root/Library/Preferences/settings" to 2))
            reject()
            resetSave(gen, kinds = mapOf("$root/Documents" to 3))
            reject()
            resetSave(gen, extra = listOf("$root/link/file" to byteArrayOf(1)))
            reject()
            resetSave(gen, extra = listOf("$root/../other" to byteArrayOf(1)))
            reject()
            resetSave(gen, kinds = mapOf("$root/link" to 4))
            reject()
            resetSave(gen, extra = listOf(external to "$root/.local".toByteArray()), kinds = mapOf(external to 4))
            reject()
        }
    }

    @Test fun restoreRechecksBothSlotsAndPreservesThemOnCancellationOrImageChange() {
        resetSave()
        resetSave(2, note = 9)
        val prior = restore()
        resetSave(1, note = 3)
        assertThrows(IllegalStateException::class.java) { prior.save(state.disk, InstallRequest()) }
        val stale = restore()
        resetSave(2, note = 8)
        assertThrows(IllegalStateException::class.java) { stale.save(state.disk, InstallRequest()) }
        val review = restore()
        val request = InstallRequest()
        assertThrows(InterruptedIOException::class.java) { review.save(state.disk, request) { request.cancel() } }
        assertThrows(InterruptedIOException::class.java) { restore(InstallRequest().apply { cancel() }) }
        assertThrows(IllegalStateException::class.java) { review.save(state.disk, InstallRequest()) { error("changed") } }
        assertEquals(review.current, restore().current)
        assertEquals(review.source, restore().source)
        assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
        review.save(state.disk, InstallRequest())
        assertThrows(IllegalStateException::class.java) { review.save(state.disk, InstallRequest()) }
    }

    @Test fun refusesToOverwriteAnExternallyReplacedDiskDuringRestore() {
        resetSave()
        prepareReset().save(state.disk, InstallRequest())
        val recovery = restore()
        val old = folder.root.resolve("original.state")
        assertThrows(IllegalStateException::class.java) {
            recovery.save(state.disk, InstallRequest()) {
                check(state.disk.renameTo(old))
                state.disk.writeText("replacement")
            }
        }
        assertEquals("replacement", state.disk.readText())
        assertEquals(2L, SavedApps.read(old, image.sha256) { false }.single().generation)
        assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
    }

    @Test fun portableBackupOpensIndependentCipherVector() = verifyBackupCipher()

    private val passphrase get() = "一段私人备份密码".toCharArray()

    private fun portable(): ByteArray {
        val buffer = ByteArrayOutputStream()
        AppBackup.export(state.disk, apps().single(), folder.root, passphrase, InstallRequest()).use {
            it.writeTo(buffer, InstallRequest())
        }
        return buffer.toByteArray()
    }

    private fun unlock(data: ByteArray, password: CharArray = passphrase, app: SavedApp = apps().single()) =
        AppBackup.prepare(state.disk, app, folder.root, data.inputStream(), password, InstallRequest())

    @Test fun portableBackupRestoresIntoNewContainersAndLeavesOtherDataUnchanged() {
        val note = ByteArray(198765) { (it * 11).toByte() }
        resetSave(extra = listOf("$root/Documents/notes/日记" to note, "$root/Library/Application Support/空" to byteArrayOf()))
        val data = portable()
        val newBundle = path.replace(uuid, root.substringAfterLast('/'))
        val dirs = generateSequence(other) { it.substringBeforeLast('/', "").ifEmpty { null } }.toList().reversed() +
            listOf("Documents", "Library", "Library/Preferences", "Library/Caches", "tmp").map { "$other/$it" }
        val paths = dirs.map { it to byteArrayOf() } + listOf(
            newBundle to info(), owner(other), "$other/Documents/old" to byteArrayOf(1),
            "$other/Library/Preferences/old" to byteArrayOf(8),
            "$other/Library/Caches/keep" to byteArrayOf(3), "$other/tmp/keep" to byteArrayOf(4),
            "$root/Documents/not-mine" to byteArrayOf(5), "other" to byteArrayOf(6))
        save(2, *paths.toTypedArray(), kinds = dirs.associateWith { 1 }, times = dirs.reversed())
        val before = records(inventory().storage!!)
        unlock(data, app = apps().single().copy(image = "a".repeat(64))).use {
            assertEquals(5, it.count)
            assertEquals(1L, it.generation)
            assertTrue(it.created > 0)
            assertEquals(note.size + 70001L + 2, it.bytes)
            assertEquals(2, it.replaced)
            assertEquals(2L, it.replacedBytes)
            it.restore(state.disk, InstallRequest())
        }
        val after = inventory().storage!!
        assertEquals(3L, after.generation)
        val found = records(after)
        for ((name, bytes) in before) {
            if (name.endsWith("/old") || name == "$other/Library/Preferences") continue
            assertEquals(name, bytes, found[name])
        }
        assertFalse(found.keys.any { it.endsWith("/old") })
        assertArrayEquals(note, documents()["Documents/notes/日记"])
        assertArrayEquals(byteArrayOf(7), documents()["Documents/notes/diary"])
        assertTrue(found.containsKey("$other/Library/Application Support/空"))
        assertTrue(found.containsKey("$other/Library/Preferences/settings"))
        assertFalse(found.containsKey("$other/.local"))
        assertFalse(found.containsKey("$other/Library/Caches/preview"))
        restore().save(state.disk, InstallRequest())
        assertEquals(before, records(inventory().storage!!))
    }

    @Test fun portableBackupRejectsWrongPasswordCorruptionTruncationAndExtraData() {
        resetSave()
        val before = rawEntries(inventory().storage!!)
        val data = portable()
        assertFalse(data.contentEquals(portable()))
        assertFalse(data.decodeToString().contains("Documents/notes/diary"))
        assertFalse(data.decodeToString().contains(id))
        assertThrows(IllegalArgumentException::class.java) { unlock(data, "wrong-password".toCharArray()) }
        val changed = data.copyOf().also { it[800] = (it[800].toInt() xor 1).toByte() }
        for (bad in listOf(data.copyOf(7), data.copyOf(data.size - 1), data + byteArrayOf(1), changed)) {
            assertThrows(IllegalArgumentException::class.java) { unlock(bad) }
        }
        assertEquals(before, rawEntries(inventory().storage!!))
        assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
    }

    @Test fun portableBackupChecksIdentifierReleaseAndBuildBeforeRestore() {
        resetSave()
        val data = portable()
        val app = apps().single()
        for (info in listOf(app.info.copy(id = "org.hakios.other"), app.info.copy(release = "2.1"),
                app.info.copy(build = "7"))) {
            val failure = assertThrows(IllegalArgumentException::class.java) { unlock(data, app = app.copy(info = info)) }
            assertTrue(failure.message!!.contains("构建号"))
        }
    }

    @Test fun portableRestoreFailsOnChangedSaveCancellationOrChangedImage() {
        resetSave()
        val data = portable()
        resetSave(2, note = 3)
        val before = rawEntries(inventory().storage!!)
        unlock(data).use { backup ->
            val cancelled = InstallRequest().apply { cancel() }
            assertThrows(InterruptedIOException::class.java) { backup.restore(state.disk, cancelled) }
            assertThrows(IllegalStateException::class.java) {
                backup.restore(state.disk, InstallRequest()) { error("镜像已变化") }
            }
            assertEquals(before, rawEntries(inventory().storage!!))
            resetSave(3, note = 4)
            assertThrows(IllegalStateException::class.java) { backup.restore(state.disk, InstallRequest()) }
        }
        assertArrayEquals(byteArrayOf(4), documents()["Documents/notes/diary"])
        assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
    }

    @Test fun portableBackupRefusesLinksAndProtectedDataInEitherDirection() {
        resetSave()
        val data = portable()
        val link = "$root/Documents/shared"
        resetSave(2, extra = listOf(link to "../Library".toByteArray()), kinds = mapOf(link to 3))
        assertThrows(IllegalStateException::class.java) { portable() }
        assertThrows(IllegalStateException::class.java) { unlock(data) }
        resetSave(3, flags = mapOf("$root/Library/Preferences/settings" to 2))
        assertThrows(IllegalStateException::class.java) { unlock(data) }
        assertThrows(IllegalStateException::class.java) { portable() }
    }

    @Test fun portableBackupChecksAuthenticatedPathsBeforeAnySaveChange() {
        resetSave()
        val original = rawEntries(inventory().storage!!)
        fun block(body: java.io.DataOutputStream.() -> Unit) = ByteArrayOutputStream().also {
            java.io.DataOutputStream(it).use(body)
        }.toByteArray()
        fun archive(vararg paths: String) = block {
            val cipher = BackupCipher.create(this, passphrase)
            cipher.write(this, block {
                writeUTF(id)
                writeUTF("2.0")
                writeUTF("")
                writeLong(1234567890L)
                writeLong(1)
            })
            for (name in paths) cipher.write(this, block { writeUTF(name); writeLong(0) })
            cipher.write(this, byteArrayOf())
        }
        for (bad in listOf(archive("Documents/../Library"), archive("Library/caches/bad"),
                archive("Library/Preferences"), archive("Documents/é", "Documents/e\u0301"),
                archive("Documents/a", "Documents/a/b"), archive("tmp/other"))) {
            assertThrows(IllegalArgumentException::class.java) { unlock(bad) }
        }
        assertEquals(original, rawEntries(inventory().storage!!))
    }
}
