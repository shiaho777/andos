package com.hakios.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertEquals(setOf("org.hakios.atlas", "org.hakios.orbit"), WindowApp.values().map { it.bundle }.toSet())
        assertEquals("336x392", WindowApp.ATLAS.viewport)
        for (app in WindowApp.values()) {
            assertEquals(app.button, app.mapTap(app.width, app.height, app.button.x.toFloat(), app.button.y.toFloat()))
        }
    }
}
