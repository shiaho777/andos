package com.hakios.vm

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UserspaceStorageTest {
    @get:Rule val folder = TemporaryFolder()
    private val storage by lazy { UserspaceStorage(folder.root) }
    private val first = app("org.test.first")
    private val second = app("org.test.second")

    private fun app(id: String, digit: String = "1") = WindowApp.developer(id, "Test", 360, 580, digit.repeat(64))

    private fun start(app: WindowApp?): File {
        val root = storage.start(app).resolve("root")
        storage.prepareHome(root)
        return root
    }

    private fun home(root: File) = root.resolve(UserspaceStorage.HOME.trimStart('/'))

    @Test fun retainsFilesAcrossRegisteredBuildsOfSameApp() {
        val root = start(first)
        val paths = listOf("Documents", "Library/Application Support", "Library/Preferences", "Library/Caches")
        for (name in paths) home(root).resolve("$name/test").writeText(name)
        storage.finish(first)
        val updated = start(app(first.bundle, "a"))
        for (name in paths) assertEquals(name, home(updated).resolve("$name/test").readText())
        assertEquals(listOf(first.bundle), storage.recover())
    }

    @Test fun recoveryCleansInterruptedSessionWithoutChangingDocuments() {
        val root = start(first)
        val document = home(root).resolve("Documents/card.json").apply { writeText("杭州") }
        val files = listOf("tmp/data", "var/tmp/file", "usr/lib/dyld", "private/var/tmp/window.rgba",
            "Applications/Demo.app/Demo", "../probe.log", "../packages/app.ipa").map { root.resolve(it) }
        for (file in files) {
            file.parentFile!!.mkdirs()
            file.writeText("temporary")
        }
        val reopened = UserspaceStorage(folder.root)
        assertEquals(listOf(first.bundle), reopened.recover())
        assertTrue(files.none { it.exists() })
        assertEquals("杭州", document.readText())
        assertEquals(listOf(first.bundle), reopened.recover())
    }

    @Test fun clearTargetsOnlyOneApplicationAndKeepsPackages() {
        val ipa = folder.newFolder("ipa").resolve(first.bundle + ".ipa").apply { writeText("package") }
        val firstRoot = start(first)
        home(firstRoot).resolve("Documents/card").writeText("one")
        val other = home(start(second)).resolve("Documents/card")
        assertFalse(other.exists())
        other.writeText("two")
        storage.finish(second)
        storage.clear(first.bundle)
        assertFalse(firstRoot.exists())
        assertEquals("two", other.readText())
        assertEquals("package", ipa.readText())
        assertEquals(listOf(second.bundle), storage.recover())
        assertFalse(home(start(first)).resolve("Documents/card").exists())
    }

    @Test fun automatedAndSampleSessionsAreDisposable() {
        val saved = home(start(first)).resolve("Documents/card").apply { writeText("retained") }
        val probe = start(null)
        assertFalse(home(probe).resolve("Documents/card").exists())
        home(probe).resolve("Documents/card").writeText("discard")
        storage.finish(null)
        assertFalse(probe.exists())
        assertEquals("retained", saved.readText())
        assertThrows(IllegalArgumentException::class.java) { storage.start(WindowApp.ATLAS) }
    }

    @Test fun cleanupDoesNotFollowLinks() {
        val target = folder.newFolder("outside")
        val marker = target.resolve("keep").apply { writeText("kept") }
        val root = start(first)
        Files.createSymbolicLink(root.resolve("tmp/link").toPath(), target.toPath())
        Files.createSymbolicLink(home(root).resolve("Documents/link").toPath(), target.toPath())
        storage.finish(first)
        assertFalse(root.resolve("tmp").exists())
        storage.clear(first.bundle)
        assertEquals("kept", marker.readText())
    }

    @Test fun refusesLinkedHomeAncestorAndInvalidNames() {
        val target = folder.newFolder("external")
        val marker = target.resolve("keep").apply { writeText("kept") }
        val root = storage.start(first).resolve("root").apply { mkdir() }
        Files.createSymbolicLink(root.resolve("var").toPath(), target.toPath())
        assertThrows(IllegalStateException::class.java) { storage.prepareHome(root) }
        assertThrows(IllegalStateException::class.java) { storage.recover() }
        for (id in listOf("", ".", "..", "org..foo", "../external", "/external")) {
            assertThrows(IllegalArgumentException::class.java) { storage.clear(id) }
        }
        storage.clear(first.bundle)
        assertEquals("kept", marker.readText())
    }
}
