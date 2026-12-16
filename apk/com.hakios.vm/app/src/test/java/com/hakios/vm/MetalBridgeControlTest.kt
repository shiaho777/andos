package com.hakios.vm

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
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

    @Test fun watchRequiresPauseAndDistinctChildIdentities() {
        for (suffix in listOf(" watch=2,3", " pause=1 watch=0,2", " pause=1 watch=3,3",
            " pause=1 watch=3,1", " pause=1 watch=2", " pause=1 watch=3,4,5", " pause=1 watch=2,-5")) {
            assertThrows(IllegalArgumentException::class.java) { bridge("$ready$suffix\n").connect() }
        }
        for (suffix in listOf("", " pause=1")) {
            val control = bridge("$ready$suffix\n")
            control.connect()
            control.poll()
            assertNull(control.hostPid)
        }
        assertEquals(0, commands.size())
    }

    @Test fun watchDoesNotBlockOrAccumulateRequestsAndSuspendsDuringPause() {
        val control = bridge("$ready pause=1 watch=2,3\nHHPRH")
        control.connect()
        assertEquals(2, control.hostPid)
        assertEquals(3, control.bridgePid)
        val start = System.nanoTime()
        control.poll(start)
        control.poll(start)
        control.poll(start + TimeUnit.SECONDS.toNanos(4))
        assertEquals("H", commands.toString())
        control.poll(start + TimeUnit.SECONDS.toNanos(5))
        control.setPaused(true)
        control.poll(start + TimeUnit.HOURS.toNanos(1))
        assertEquals("HHP", commands.toString())
        control.setPaused(false)
        control.poll()
        control.poll()
        assertEquals("HHPRH", commands.toString())
    }

    @Test fun clockCannotExpireAnAlreadyBufferedReply() {
        val control = bridge("$ready pause=1 watch=2,3\nH")
        control.connect()
        val start = System.nanoTime()
        control.poll(start)
        control.poll(start + TimeUnit.MINUTES.toNanos(2))
        assertEquals("H", commands.toString())
    }

    @Test fun continuouslyPendingSubmissionTimesOutDespiteHealthyReplies() {
        val control = bridge("$ready pause=1 watch=2,3\nH" + "B".repeat(25))
        control.connect()
        var now = System.nanoTime()
        fun sample() {
            control.poll(now)
            control.poll(now)
            now += TimeUnit.SECONDS.toNanos(5)
        }
        repeat(25) { sample() }
        val error = assertThrows(MetalDisconnected::class.java) { sample() }
        assertTrue("Vulkan 队列" in error.message.orEmpty())
        assertEquals("H".repeat(26), commands.toString())
    }

    @Test fun progressPauseAndLongSamplingGapsRestartTheQueueWatch() {
        val busy = "B".repeat(24)
        val control = bridge("$ready pause=1 watch=2,3\n${busy}H${busy}PR$busy$busy")
        control.connect()
        var now = System.nanoTime()
        fun sample() {
            control.poll(now)
            control.poll(now)
            now += TimeUnit.SECONDS.toNanos(5)
        }
        repeat(49) { sample() }
        control.setPaused(true)
        control.setPaused(false)
        repeat(24) { sample() }
        now += TimeUnit.MINUTES.toNanos(2)
        repeat(24) { sample() }
        assertEquals("H".repeat(49) + "PR" + "H".repeat(48), commands.toString())
    }

    @Test fun stalledAndBrokenChannelsTriggerSessionRecovery() {
        val control = MetalBridgeControl("$ready pause=1 watch=2,3\n".byteInputStream(), commands) { null }
        control.connect()
        val start = System.nanoTime()
        control.poll(start)
        repeat(35) { control.poll(start + TimeUnit.SECONDS.toNanos(it.toLong())) }
        assertEquals("H", commands.toString())
        val failure = assertThrows(MetalDisconnected::class.java) { control.poll(start + TimeUnit.SECONDS.toNanos(35)) }
        assertTrue("无响应" in failure.message.orEmpty())
        val invalid = bridge("$ready pause=1 watch=2,3\nP")
        invalid.connect()
        invalid.poll()
        assertThrows(MetalDisconnected::class.java) { invalid.poll() }
        val closed = object : ByteArrayOutputStream() {
            override fun write(b: Int) = throw IOException("closed")
        }
        val broken = MetalBridgeControl("$ready pause=1 watch=2,3\n".byteInputStream(), closed) { null }
        broken.connect()
        assertThrows(MetalDisconnected::class.java) { broken.poll() }
        assertThrows(MetalDisconnected::class.java) { broken.setPaused(true) }
    }

    @Test fun rejectsBadHandshakeBeforeSendingCommands() {
        for (line in listOf(ready.removePrefix("reims vm ready "), "$ready pause=2", "x".repeat(200), "$ready\u0000")) {
            assertThrows(Exception::class.java) { bridge("$line\n").connect() }
        }
        assertEquals(0, commands.size())
    }
}
