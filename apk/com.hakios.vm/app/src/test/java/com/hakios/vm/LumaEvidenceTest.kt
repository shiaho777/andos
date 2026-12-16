package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class LumaEvidenceTest {
    @Test fun pauseScansAndCheckpointsMustBracketTheRightFrames() {
        val pauses = listOf("reims event import name=1 client=5 value=0",
            "reims vm paused scans=10", "reims vm resumed scans=10",
            "reims vm paused scans=20", "reims vm resumed scans=20", "reims event released name=1")
        val guest = listOf("signal=5 readback=576", "apk-state: saved", "signal=9 readback=576",
            "reims: luma rendered", "apk-state: saved").joinToString("\r\r\n")
        LumaEvidence.verifyPauses(guest, pauses)
        for (entry in pauses) assertThrows(IllegalStateException::class.java) {
            LumaEvidence.verifyPauses(guest, pauses - entry)
        }
        for (broken in listOf(pauses.map { it.replace("20", "10") },
            pauses.map { it.replace("resumed scans=20", "resumed scans=21") })) {
            assertThrows(IllegalStateException::class.java) { LumaEvidence.verifyPauses(guest, broken) }
        }
        for (broken in listOf(guest.replaceFirst("apk-state: saved", "apk-state: save failed"),
            guest.replace("signal=9 readback=576", "apk-state: saved"), guest.substringBeforeLast("apk-state: saved"))) {
            assertThrows(IllegalStateException::class.java) { LumaEvidence.verifyPauses(broken, pauses) }
        }
    }

    @Test fun tapTheNextSceneOnlyAfterTheCurrentMarkerAndSkyMatch() {
        val buttons = listOf(110, 453, 281, 110, 453, 281)
        val sky = listOf(0x559dc7, 0x0e143c, 0x513c94)
        for (frame in 0 until LumaEvidence.frames) {
            assertEquals(buttons[frame], LumaEvidence.button(frame))
            fun visible(shift: Int, scene: Int) = LumaEvidence.visible(frame) { x, y ->
                when {
                    y == 425 -> 0x141321
                    y == 332 -> sky[scene % 3]
                    y == 376 && x - (222 - frame * 30 + shift) in -9..8 -> 0xffffefaf.toInt()
                    else -> 0
                }
            }
            assertTrue(visible(0, frame))
            assertFalse(visible(1, frame))
            assertFalse(visible(-1, frame))
            assertFalse(visible(0, frame + 1))
        }
    }

    private val bridge = listOf(
        "reims vm opened slot=3 client=5", "reims vm opened slot=4 client=6",
        "reims event export name=1 client=6 value=0", "reims event import name=1 client=5 value=0",
        "reims vm wake=1 client=6", "reims vm wake=2 client=5",
        "reims vm closed slot=4 client=6", "reims event released name=1")
    private val host = listOf("gpu-host: shared texture export name=2 client=6 status=0",
        "gpu-host: shared texture import name=2 client=5 status=0", "gpu-host: shared texture release name=2")

    @Test fun sharedResourcesHaveOneProducerAndOneConsumer() {
        LumaEvidence.verifySharing(bridge, host)
        for (line in bridge) assertThrows(IllegalStateException::class.java) {
            LumaEvidence.verifySharing(bridge - line, host)
        }
        for (line in host) assertThrows(IllegalStateException::class.java) {
            LumaEvidence.verifySharing(bridge, host - line)
        }
        for ((from, to) in listOf("client=5" to "client=8", "status=0" to "status=1", "release name=2" to "release name=3")) {
            assertThrows(IllegalStateException::class.java) {
                LumaEvidence.verifySharing(bridge, host.map { it.replace(from, to) })
            }
        }
        assertThrows(IllegalStateException::class.java) {
            LumaEvidence.verifySharing(bridge + bridge.last(), host)
        }
    }

    @Test fun rendererExitsAfterFiveReadbacksAndBeforeFinalPresentation() {
        val guest = buildString {
            appendLine("reims: luma installed org.hakios.luma")
            appendLine("reims: luma open requested")
            appendLine("UIKitApplication:org.hakios.luma[12] Successfully spawned Luma[73]")
            appendLine("<sceneID:org.hakios.luma-default> background -> foreground")
            appendLine("reims: renderer pid=74 client=73")
            for ((i, scene) in listOf(0, 2, 1, 0, 2, 1).withIndex()) {
                appendLine("reims: renderer completed pid=74 scene=$scene signal=${2*i+1} readback=${if (i == 0) 0 else 576}")
            }
            appendLine("com.hakios.luma-renderer [74]) <Notice>: exited due to exit(0)")
            appendLine("reims: luma rendered")
        }
        LumaEvidence.verifyGuest(guest)
        for ((old, changed) in listOf("signal=7" to "signal=5", "foreground" to "background",
            "readback=576" to "readback=0", "pid=74" to "pid=73", "luma rendered" to "luma failed")) {
            assertThrows(IllegalStateException::class.java) { LumaEvidence.verifyGuest(guest.replace(old, changed)) }
        }
    }

    private fun dawn(center: Int): IntArray {
        val pixels = IntArray(563 * 1218)
        fun fill(x: Int, y: Int, color: Int, dx: Int = 1, dy: Int = 1) {
            for (row in y - dy..y + dy) for (column in x - dx..x + dx)
                pixels[row * 563 + column] = color
        }
        for (x in listOf(22, 540)) fill(x, 425, 0x141321)
        for (x in listOf(45, 90, 517)) fill(x, 332, 0x559dc7)
        for (x in listOf(174, 186, 198)) fill(x, 510, 0xfffee0)
        fill(256, 664, 0x144054)
        fill(150, 576, 0xbdb693)
        fill(110, 625, 0x808b7c)
        fill(206, 630, 0x486467)
        for (y in 368..385) {
            val radius = if (y in 374..379) 9 else 3
            for (x in center - radius until center + radius) pixels[y * 563 + x] = 0xffefaf
        }
        return pixels
    }

    @Test fun detectMissingStarsStaleFramesAndUnrelatedPixelChanges() {
        val first = dawn(222)
        val second = dawn(132)
        LumaEvidence.verifyFrame(0, first, null)
        LumaEvidence.verifyFrame(3, second, first)
        for ((x, y) in listOf(132 to 376, 222 to 376, 111 to 414, 517 to 332)) {
            val broken = second.copyOf()
            broken[y * 563 + x] = if (x == 222) 0xffefaf else 0xababab
            assertThrows(IllegalStateException::class.java) { LumaEvidence.verifyFrame(3, broken, first) }
        }
        assertThrows(IllegalStateException::class.java) { LumaEvidence.verifyFrame(3, first, first) }
    }
}
