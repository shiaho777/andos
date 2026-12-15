package com.hakios.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WindowAppTest {
    @Test fun mapsScaledButtonToFrame() {
        assertEquals(WindowApp.ATLAS.button, WindowApp.ATLAS.mapTap(672, 784, 336f, 694f))
        assertEquals(WindowApp.ATLAS.button, WindowApp.ATLAS.mapTap(336, 392, 168f, 347f))
        assertEquals(WindowApp.ATLAS.button, WindowApp.ATLAS.mapTap(1344, 1568, 672f, 1388f))
    }

    @Test fun excludesFitCenterMargins() {
        assertNull(WindowApp.ATLAS.mapTap(500, 392, 81f, 347f))
        assertNull(WindowApp.ATLAS.mapTap(336, 500, 168f, 446f))
        assertEquals(WindowApp.ATLAS.button, WindowApp.ATLAS.mapTap(500, 392, 250f, 347f))
        assertEquals(WindowApp.ATLAS.button, WindowApp.ATLAS.mapTap(336, 500, 168f, 401f))
    }

    @Test fun excludesInvalidCoordinates() {
        assertNull(WindowApp.ATLAS.mapTap(0, 0, 0f, 0f))
        assertNull(WindowApp.ATLAS.mapTap(672, 784, Float.NaN, 100f))
        assertNull(WindowApp.ATLAS.mapTap(672, 784, 672f, 0f))
        assertEquals(WindowTap(671, 783), WindowApp.ATLAS.mapTap(672, 784, 671.9f, 783.9f))
    }

    @Test fun mapsOrbitWindowIndependentlyOfAtlas() {
        val app = WindowApp.ORBIT
        assertEquals("375x812", app.viewport)
        assertEquals(WindowTap(375, 884), app.mapTap(375, 812, 187.5f, 442f))
        assertEquals(app.button, app.mapTap(1000, 1624, 500f, 884f))
        assertNull(app.mapTap(1000, 1624, 124f, 884f))
    }

    @Test fun bindsBothBuiltInAppsToDistinctIdentities() {
        assertEquals(setOf("org.hakios.atlas", "org.hakios.orbit"), WindowApp.samples.map { it.bundle }.toSet())
        assertEquals("336x392", WindowApp.ATLAS.viewport)
        for (app in WindowApp.samples) {
            val button = checkNotNull(app.button)
            assertEquals(button, app.mapTap(app.width, app.height, button.x.toFloat(), button.y.toFloat()))
        }
    }

    @Test fun developerWindowHasNoAutomaticButton() {
        val app = WindowApp.developer("dev.example.test", "练习", 360, 580, "a".repeat(64))
        assertEquals("360x580", app.viewport)
        assertNull(app.button)
        assertEquals(WindowTap(540, 800), app.mapTap(360, 580, 270f, 400f))
        assertNull(app.mapTap(500, 580, 62f, 340f))
    }

    @Test fun invalidRegistrationsCannotReplaceExamples() {
        val hash = "a".repeat(64)
        for (id in listOf("org.hakios.ATLAS", "org.hakios.orbit", "COM.Apple.test", "dev..app", "../app")) {
            assertThrows(IllegalArgumentException::class.java) { WindowApp.developer(id, "A", 380, 640, hash) }
        }
        for (bad in listOf("b".repeat(63), "x".repeat(64), "")) {
            assertThrows(IllegalArgumentException::class.java) { WindowApp.developer("dev.app", "A", 380, 640, bad) }
        }
        for (size in listOf(0, -1, 1025, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { WindowApp.developer("dev.app", "A", size, 640, hash) }
        }
    }
}
