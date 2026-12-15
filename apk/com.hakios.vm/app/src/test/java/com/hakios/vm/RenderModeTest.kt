package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class RenderModeTest {
    private val device = LaunchReadiness(true, null, 0x30000, 4096, 16384, null, GpuReport("Adreno", "ES 3.1"))

    @Test fun automaticAndManualSelection() {
        assertEquals(if (BuildConfig.GUEST_GPU) RenderMode.GPU else RenderMode.SOFTWARE, device.renderMode(false))
        assertEquals(RenderMode.SOFTWARE, device.renderMode(true))
        for (report in listOf(GpuReport("SwiftShader", "ES 3"), GpuReport("", ""),
                GpuReport("Mali", "ES 3", "Pixel mismatch"), GpuProbe.checkDevice(0x20000, true),
                GpuProbe.checkDevice(0x30000, false))) {
            val candidate = device.copy(gpu = report)
            assertEquals(RenderMode.SOFTWARE, candidate.renderMode(false))
            assertNull(candidate.iosIssue)
        }
    }

    @Test fun fallbackRetainsBootRequirements() {
        val software = device.copy(gpu = GpuReport("llvmpipe", "ES 3"))
        assertNotNull(software.copy(runtimeAvailable = false).iosIssue)
        assertNotNull(software.copy(kvmIssue = "Unavailable").iosIssue)
        assertNotNull(software.copy(imageBytes = null).iosIssue)
    }

    @Test fun guestConfigurationIsModeSpecific() {
        fun options(mode: RenderMode, hz: Float?) = mutableListOf<String>().also { mode.configure(it, hz) }
        assertEquals(emptyList<String>(), options(RenderMode.GPU, null))
        assertEquals(emptyList<String>(), options(RenderMode.METAL, null))
        assertEquals(listOf("-fw_cfg", "name=opt/hakios/display-hz,string=60"), options(RenderMode.METAL, 60f))
        assertEquals(listOf("-fw_cfg", "name=opt/hakios/display-hz,string=120"), options(RenderMode.GPU, 120f))
        for (hz in listOf(null, 60f, 120f, Float.NaN)) {
            assertEquals(listOf("-fw_cfg", "name=opt/hakios/software-rendering,string=1",
                "-fw_cfg", "name=opt/hakios/display-hz,string=30"), options(RenderMode.SOFTWARE, hz))
        }
        assertEquals("name=opt/hakios/display-hz,string=24", options(RenderMode.SOFTWARE, 24f).last())
    }
}
