package com.hakios.vm

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class MetalBridgeControlTest {
    private val ready = "reims vm ready 12616466432 2097152 12889096192 1069547520 4194304"
    private val commands = ByteArrayOutputStream()

    private fun bridge(reply: String) = MetalBridgeControl(reply.byteInputStream(), commands) { "通信进程已退出" }

    @Test fun pauseAndResumeRequireMatchingConfirmations() {
        val control = bridge("$ready pause=1\nPRPR")
        assertThrows(IllegalStateException::class.java) { control.setPaused(true) }
        control.connect()
        repeat(2) {
            control.setPaused(false)
            control.setPaused(true)
            control.setPaused(true)
            control.setPaused(false)
        }
        assertEquals("PRPR", commands.toString())
    }

    @Test fun legacyBridgeNeverReceivesControlBytes() {
        val control = bridge("$ready\n")
        control.connect()
        control.setPaused(true)
        control.setPaused(false)
        assertEquals(0, commands.size())
    }

    @Test fun mismatchedOrMissingRepliesFailClosed() {
        for (reply in listOf("R", "")) {
            val control = bridge("$ready pause=1\n$reply")
            control.connect()
            assertThrows(IllegalStateException::class.java) { control.setPaused(true) }
        }
        val control = bridge("$ready pause=1\nPP")
        control.connect()
        control.setPaused(true)
        assertThrows(IllegalStateException::class.java) { control.setPaused(false) }
    }

    @Test fun rejectsBadHandshakeBeforeSendingCommands() {
        for (line in listOf(ready.removePrefix("reims vm ready "), "$ready pause=2", "x".repeat(200), "$ready\u0000")) {
            assertThrows(Exception::class.java) { bridge("$line\n").connect() }
        }
        assertEquals(0, commands.size())
    }
}
