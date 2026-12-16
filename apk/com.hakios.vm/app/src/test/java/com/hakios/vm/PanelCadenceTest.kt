package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class PanelCadenceTest {
    @Test fun followsVsyncWhileSoftwareKeepsItsBudget() {
        for (hz in listOf(24, 30, 60, 90, 120, 144, 240)) {
            val metal = PanelCadence(RenderMode.METAL)
            val software = PanelCadence(RenderMode.SOFTWARE)
            var copies = 0
            repeat(hz * 10) {
                val now = 10_000_000_000L + it * 1_000_000_000L / hz
                assertTrue(metal.due(now))
                if (software.due(now)) copies++
            }
            assertEquals("$hz Hz", minOf(hz, 30) * 10, copies)
        }
    }

    @Test fun skipsMissedDeadlinesAndResumesImmediately() {
        val software = PanelCadence(RenderMode.SOFTWARE)
        assertTrue(software.due(0))
        assertFalse(software.due(8_333_333L))
        assertTrue(software.due(909_000_000L))
        assertFalse(software.due(925_000_000L))
        software.reset()
        assertTrue(software.due(925_000_000L))
    }
}
