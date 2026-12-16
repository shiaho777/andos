package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class IpaInstallTest {
    private fun info(release: String?, build: String? = null) =
        IpaInfo("org.hakios.orbit", "Orbit", release, "16.0", build)

    @Test fun comparesNumericComponentsWithoutRoundingOrOverflow() {
        val newer = listOf(
            info("2.10", "1") to info("2.9", "100"),
            info("3") to info("2.10.1"),
            info("2.1.0", "10") to info("2.1", "9"),
            info(null, "11.4") to info(null, "11.3.9"),
            info("1.10000000000000000000000000") to info("1.9999999999999999999999999")
        )
        for ((local, installed) in newer) {
            assertEquals(InstallKind.UPDATE, InstallKind.forPackage(local, installed))
            assertEquals(InstallKind.OLDER, InstallKind.forPackage(installed, local))
        }
        assertEquals(InstallKind.INSTALL, InstallKind.forPackage(info(null), null))
        assertEquals(InstallKind.REINSTALL, InstallKind.forPackage(info("02.10", "01"), info("2.10.0", "1")))
        assertEquals(InstallKind.REINSTALL, InstallKind.forPackage(info("1"), info("1.0")))
    }

    @Test fun incomparableVersionsAreNotPresentedAsUpdatesOrDowngrades() {
        for ((local, installed) in listOf(
            info("2.1-beta") to info("2.0"),
            info("2..1") to info("2"),
            info("1", "3a1") to info("1", "1"),
            info("1", "3") to info("1"),
            info(null, "12") to info("2.0"),
            info(null) to info(null)
        )) {
            assertEquals(InstallKind.REPLACE, InstallKind.forPackage(local, installed))
            assertEquals(InstallKind.REPLACE, InstallKind.forPackage(installed, local))
        }
    }

    @Test fun preservesReleaseAndBuildInReview() {
        val fields = mapOf("CFBundleIdentifier" to "org.hakios.orbit", "CFBundlePackageType" to "APPL",
            "CFBundleShortVersionString" to "2.1", "CFBundleVersion" to "10")
        assertEquals("版本 2.1 · 构建 10", IpaInfo.parse(fields).versionText)
        assertEquals("构建 10", IpaInfo.parse(fields - "CFBundleShortVersionString").versionText)
        assertEquals("版本未知", info(null).versionText)
    }

    @Test fun conflictingIdentifiersAndTransfersCannotScheduleAnUpdate() {
        val local = info("2.1")
        val old = SavedApp(info("2.0"), "image", 1, "first")
        for (apps in listOf(listOf(old, old.copy(container = "second")),
            listOf(old.copy(info = old.info.copy(id = local.id.uppercase()))))) {
            assertThrows(IllegalStateException::class.java) { AppInventory("image", apps).plan(local) }
        }
        val plan = AppInventory("image", listOf(old)).plan(local)
        assertThrows(IllegalArgumentException::class.java) { IpaSelection(local.id, "digest", plan = plan) }
        assertThrows(IllegalArgumentException::class.java) { plan.copy(container = null) }
    }
}
