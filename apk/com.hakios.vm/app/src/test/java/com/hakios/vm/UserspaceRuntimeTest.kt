package com.hakios.vm

import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class UserspaceRuntimeTest {
    @Test fun firmwareAndBackingPixelsFollowTheLocalImageAndApp() {
        for (app in WindowApp.samples) {
            val values = UserspaceRuntime.identity("16.5", "20F66", app).trimEnd().lines().associate {
                it.substringBefore('=') to it.substringAfter('=')
            }
            assertEquals("iPhone10,3", values["machine"])
            assertEquals("D22AP", values["board"])
            assertEquals("16.5", values["os_version"])
            assertEquals("20F66", values["os_build"])
            assertEquals(app.width.toString(), values["panel_width"])
            assertEquals(app.height.toString(), values["panel_height"])
        }
        for ((version, build) in listOf("16.6" to "20F66", "16.5" to "20F66\nmachine=other")) {
            assertThrows(IllegalStateException::class.java) {
                UserspaceRuntime.identity(version, build, WindowApp.ATLAS)
            }
        }
    }

    @Test fun probeFailuresAreDistinctFromUIKitFailures() {
        assertTrue(UserspaceRuntime.exitReason(8, true)!!.contains("dyld"))
        assertTrue(UserspaceRuntime.exitReason(9, true)!!.contains("20F66"))
        assertTrue(UserspaceRuntime.exitReason(10, true)!!.contains("锁定"))
        assertNull(UserspaceRuntime.exitReason(10, false))
        assertTrue(UserspaceRuntime.exitReason(34, false)!!.contains("偏好设置"))
        assertNull(UserspaceRuntime.exitReason(34, true))
        assertNull(UserspaceRuntime.exitReason(0, false))
    }

    @Test fun twoReadersPrepareEveryEntryOnceAndReportInOrder() {
        val started = CountDownLatch(2)
        val readers = ConcurrentHashMap.newKeySet<Thread>()
        val seen = ConcurrentHashMap.newKeySet<Int>()
        val progress = mutableListOf<Int>()
        prepareLibraries(47, { false }, { progress.add(it) }) { index, _ ->
            readers.add(Thread.currentThread())
            started.countDown()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(seen.add(index))
        }
        assertEquals(2, readers.size)
        assertEquals((0 until 47).toSet(), seen)
        assertEquals((0..47).toList(), progress)
    }

    @Test fun failureStopsOtherReaderBeforeCleanup() {
        val started = CountDownLatch(2)
        val closed = AtomicBoolean()
        val failure = IllegalStateException("digest")
        val returned = assertThrows(IllegalStateException::class.java) {
            prepareLibraries(20, { false }, {}) { index, stopped ->
                started.countDown()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                if (index == 0) throw failure
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!stopped() && System.nanoTime() < deadline) Thread.sleep(1)
                closed.set(stopped())
            }
        }
        assertSame(failure, returned)
        assertTrue(closed.get())
    }

    @Test fun cancelledPreparationDoesNotStartExtraction() {
        assertThrows(InterruptedIOException::class.java) {
            prepareLibraries(2, { true }, {}) { _, _ -> fail() }
        }
    }
}
