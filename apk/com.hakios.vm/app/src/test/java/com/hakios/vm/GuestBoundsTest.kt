package com.hakios.vm

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class GuestBoundsTest {
    private fun bounds(w: Int, h: Int, sourceW: Int, sourceH: Int): IntArray {
        fitGuest(w, h, sourceW, sourceH) { left, top, width, height ->
            return intArrayOf(left, top, width, height)
        }
        error("No bounds")
    }

    @Test fun exactFit() {
        assertArrayEquals(intArrayOf(0, 0, 1080, 1920), bounds(1080, 1920, 720, 1280))
    }

    @Test fun topAndBottomBars() {
        assertArrayEquals(intArrayOf(0, 240, 1080, 1920), bounds(1080, 2400, 750, 1334))
    }

    @Test fun sideBars() {
        assertArrayEquals(intArrayOf(420, 0, 360, 800), bounds(1201, 800, 1080, 2400))
    }
}
