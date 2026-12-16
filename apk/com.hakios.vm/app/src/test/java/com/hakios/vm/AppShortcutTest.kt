package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class AppShortcutTest {
    private val image = "a".repeat(64)
    private val app = SavedApp(IpaInfo("org.hakios.sample", "Sample", "1.0", "16.0", "1"), image, 1, "initial")
    private val id = AppShortcut.key(app)
    private fun lookup(vararg apps: SavedApp) = AppShortcut.resolve(id, AppInventory(image, apps.toList()))

    @Test fun updatedAppUsesTheCurrentMetadataAndCanOnlyOpen() {
        val next = app.copy(info = app.info.copy(name = "新版", release = "3", build = "24", requiresMetal = true),
            generation = 18, container = "updated")
        assertEquals(id, AppShortcut.key(next))
        assertEquals(SavedAppAction(app.info.id, image, 18, "updated", AppOperation.OPEN, true),
            lookup(next).request(AppOperation.OPEN))
        assertNotEquals(id, AppShortcut.key(next.copy(image = "b".repeat(64))))
        assertNotEquals(id, AppShortcut.key(app.copy(info = app.info.copy(id = "org.other"))))
        assertTrue(id.matches(Regex("ios-[0-9a-f]{64}")))
    }

    @Test fun missingDifferentOrAmbiguousAppsCannotBeOpened() {
        val duplicate = app.copy(container = "duplicate")
        val differentCase = app.copy(info = app.info.copy(id = app.info.id.uppercase()))
        val inventories = listOf(emptyList(), listOf(app, duplicate), listOf(app, differentCase),
            listOf(differentCase), listOf(app.copy(image = "b".repeat(64))), listOf(app.copy(generation = 0)))
        for (apps in inventories) {
            assertThrows(IllegalStateException::class.java) { lookup(*apps.toTypedArray()) }
        }
        assertThrows(IllegalStateException::class.java) {
            AppShortcut.resolve(id, AppInventory("b".repeat(64), listOf(app)))
        }
    }

    @Test fun shortcutIdCannotBeUsedForSystemAppsOrRawCommands() {
        val system = app.copy(info = app.info.copy(id = "com.Apple.test"))
        val inventory = AppInventory(image, listOf(app, system))
        assertThrows(IllegalStateException::class.java) { AppShortcut.resolve(AppShortcut.key(system), inventory) }
        for (value in listOf("", app.info.id, id + "0", id.uppercase(), "REMOVE", "HKOPEN01")) {
            assertThrows(IllegalArgumentException::class.java) { AppShortcut.resolve(value, inventory) }
        }
    }
}
