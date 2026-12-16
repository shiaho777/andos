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

    @Test fun widgetClockIsLimitedToTcgMetal() {
        val cpu = GuestCpu.TCG_WIDGETS
        val test = MetalBoardTest(false, cpu, processors = 4, cap = 4)
        assertEquals(cpu, test.cpu)
        assertEquals(4, test.tcgMetalCpus)
        assertThrows(IllegalArgumentException::class.java) { MetalBoardTest(true, cpu) }
        assertThrows(IllegalArgumentException::class.java) { MetalBoardTest(false, GuestCpu.TCG) }
        assertThrows(IllegalArgumentException::class.java) { MetalBoardTest(false, cpu, java.io.File("luma.bin")) }
        assertTrue(cpu.emulated)
        assertEquals("tcg", cpu.accelerator)
        assertEquals(GuestCpu.TCG.model, cpu.model)
        assertEquals(15000L, cpu.openDelayMs)
        assertEquals(GuestCpu.IOS_START_MS + 1000, cpu.desktopDeadline(GuestCpu.IOS_START_MS, 1000, true))
        assertEquals(cpu, cpu.forRenderer(RenderMode.METAL))
        assertEquals(GuestCpu.TCG, cpu.forRenderer(RenderMode.SOFTWARE))
        for (mode in RenderMode.values()) {
            assertEquals(GuestCpu.KVM, GuestCpu.KVM.forRenderer(mode))
            assertEquals(GuestCpu.TCG, GuestCpu.TCG.forRenderer(mode))
        }
        assertEquals(listOf("-fw_cfg", "name=opt/hakios/tcg-widget-clock,string=3"), cpu.clockArguments)
        for (cap in 2..8) for (processors in 1..8) {
            assertEquals(GuestCpu.TCG.cores(true, processors, cap), cpu.cores(true, processors, cap))
        }
    }

    @Test fun requireTimebaseConfirmationBeforeAcceptingWidgetBoot() {
        val boot = "cmdline: rd=md0 apk_boot=1 hk_reims=2\r\n"
        val clock = "TCG widget clock: timebase 187500000 Hz\r\n"
        val cpu = GuestCpu.TCG_WIDGETS
        val monitor = MetalStartup(cpu)
        assertNull(monitor.inspect(clock))
        assertNull(monitor.inspect(boot))
        assertFalse(monitor.ready)
        assertNull(monitor.inspect("hakios: the server has an accelerated renderer"))
        assertTrue(monitor.ready)
        for (observed in listOf("", clock.replace("187500000", "625000000"), clock.replace("187500000", "62500000"))) {
            assertNotNull(MetalStartup(cpu).inspect(observed + boot))
        }
        for (other in listOf(GuestCpu.TCG, GuestCpu.TCG_SLOW, GuestCpu.KVM)) {
            assertNotNull(MetalStartup(other).inspect(clock + boot))
        }
    }

    @Test fun softwareAndMetalShareTheEmulatedCpuModelAndOpeningDelay() {
        assertEquals("cortex-a76", GuestCpu.TCG.model)
        assertEquals(5000L, GuestCpu.TCG.openDelayMs)
        assertEquals("host", GuestCpu.KVM.model)
        assertEquals(1000L, GuestCpu.KVM.openDelayMs)
        for (cap in 2..8) {
            assertEquals(2, GuestCpu.TCG.cores(false, processors = 8, cap = cap))
            assertEquals(2, GuestCpu.TCG_SLOW.cores(true, 8, cap))
            assertEquals(if (cap >= 4) 4 else 2, GuestCpu.TCG.cores(true, 8, cap))
            assertEquals(2, GuestCpu.TCG.cores(true, 3, cap))
            assertEquals(cap, GuestCpu.KVM.cores(false, processors = 8, cap = cap))
            assertEquals(minOf(cap, 4), GuestCpu.KVM.cores(true, processors = 8, cap = cap))
        }
    }
}
