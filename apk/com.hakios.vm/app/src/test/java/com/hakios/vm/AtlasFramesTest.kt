package com.hakios.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AtlasFramesTest {
    @Test fun mapsScaledButtonToFrame() {
        assertEquals(AtlasFrames.BUTTON, AtlasFrames.mapTap(672, 784, 336f, 694f))
        assertEquals(AtlasFrames.BUTTON, AtlasFrames.mapTap(336, 392, 168f, 347f))
        assertEquals(AtlasFrames.BUTTON, AtlasFrames.mapTap(1344, 1568, 672f, 1388f))
    }

    @Test fun excludesFitCenterMargins() {
        assertNull(AtlasFrames.mapTap(500, 392, 81f, 347f))
        assertNull(AtlasFrames.mapTap(336, 500, 168f, 446f))
        assertEquals(AtlasFrames.BUTTON, AtlasFrames.mapTap(500, 392, 250f, 347f))
        assertEquals(AtlasFrames.BUTTON, AtlasFrames.mapTap(336, 500, 168f, 401f))
    }

    @Test fun excludesInvalidCoordinates() {
        assertNull(AtlasFrames.mapTap(0, 0, 0f, 0f))
        assertNull(AtlasFrames.mapTap(672, 784, Float.NaN, 100f))
        assertNull(AtlasFrames.mapTap(672, 784, 672f, 0f))
        assertEquals(AtlasTap(671, 783), AtlasFrames.mapTap(672, 784, 671.9f, 783.9f))
    }
}
