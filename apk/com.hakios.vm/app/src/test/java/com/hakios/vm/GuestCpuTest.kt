package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class GuestCpuTest {
    private val missingKvm = LaunchReadiness(true, "KVM 不可用", 0x30000, 8192L, 4096L, null,
        GpuReport("Adreno", "ES 3.2"), tcgAvailable = true)

    @Test fun requiresAnExplicitSuccessfulAcceleratorListing() {
        val listing = listOf("Accelerators supported in QEMU binary:", "kvm", "tcg")
        assertTrue(GuestCpu.hasTcg(0, listing.asSequence()))
        assertTrue(GuestCpu.hasTcg(0, sequenceOf("  tcg  ")))
        assertFalse(GuestCpu.hasTcg(1, listing.asSequence()))
        assertFalse(GuestCpu.hasTcg(0, sequenceOf("kvm", "tcg unavailable", "not-tcg")))
        assertFalse(GuestCpu.hasTcg(0, emptySequence()))
    }

    @Test fun tcgOnlyUnlocksTheDesktopWithAnInstalledImage() {
        assertTrue(missingKvm.useTcg)
        assertNull(missingKvm.iosIssue)
        assertNotNull(missingKvm.xnuIssue)
        assertNotNull(missingKvm.copy(imageBytes = null).iosIssue)
        assertEquals(RenderMode.SOFTWARE, missingKvm.renderMode(false))
        for (disabled in listOf(missingKvm.copy(runtimeAvailable = false), missingKvm.copy(tcgAvailable = false))) {
            assertFalse(disabled.useTcg)
            assertNotNull(disabled.iosIssue)
        }
        val kvm = missingKvm.copy(kvmIssue = null)
        assertFalse(kvm.useTcg)
        assertNull(kvm.iosIssue)
        assertNull(kvm.xnuIssue)
        assertEquals(kvm.copy(tcgAvailable = false).renderMode(false), kvm.renderMode(false))
    }

    @Test fun onlyTcgInstallationGetsItsOwnWaitAfterDesktopStartup() {
        val limit = GuestCpu.IOS_START_MS
        val ready = 311366L
        assertEquals(limit + ready, GuestCpu.TCG.desktopDeadline(limit, ready, true))
        assertEquals(limit, GuestCpu.TCG.desktopDeadline(limit, ready, false))
        assertEquals(limit, GuestCpu.KVM.desktopDeadline(limit, ready, true))
        assertEquals(2 * limit, GuestCpu.TCG.desktopDeadline(2 * limit, ready, true))
    }

    @Test fun softwareAndMetalShareTheEmulatedCpuModelAndOpeningDelay() {
        assertEquals("cortex-a76", GuestCpu.TCG.model)
        assertEquals(5000L, GuestCpu.TCG.openDelayMs)
        assertEquals("host", GuestCpu.KVM.model)
        assertEquals(1000L, GuestCpu.KVM.openDelayMs)
        for (cap in 2..8) {
            assertEquals(2, GuestCpu.TCG.cores(false, processors = 8, cap = cap))
            assertEquals(2, GuestCpu.TCG.cores(true, true, 8, cap))
            assertEquals(if (cap >= 4) 4 else 2, GuestCpu.TCG.cores(true, false, 8, cap))
            assertEquals(2, GuestCpu.TCG.cores(true, false, 3, cap))
            assertEquals(cap, GuestCpu.KVM.cores(false, processors = 8, cap = cap))
            assertEquals(minOf(cap, 4), GuestCpu.KVM.cores(true, processors = 8, cap = cap))
        }
    }
}
