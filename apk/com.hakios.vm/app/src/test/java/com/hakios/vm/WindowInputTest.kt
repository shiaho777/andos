package com.hakios.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WindowInputTest {
    private val app = WindowApp.developer("dev.test.input", "Input", 360, 580, "a".repeat(64))
    private val gesture = WindowGesture(app, 8)

    private fun move(x: Float, y: Float, up: Boolean = false, allowTap: Boolean = true) =
        gesture.move(360, 580, x, y, up, allowTap)

    @Test fun smallMovementsStayTapsAndLongPressDoesNotClick() {
        gesture.down(360, 580, 100f, 200f)
        assertNull(move(104f, 203f))
        assertEquals(WindowTap(212, 394), move(106f, 197f, up = true))
        assertNull(move(106f, 197f, up = true))
        gesture.down(360, 580, 100f, 200f)
        assertNull(move(100f, 200f, up = true, allowTap = false))
    }

    @Test fun draggingBackToOriginDoesNotTap() {
        val start = WindowTap(100, 200)
        gesture.down(360, 580, 50f, 100f)
        assertEquals(WindowDrag(1, start, WindowTap(114, 214)), move(57f, 107f))
        assertEquals(WindowDrag(1, start, start), move(50f, 100f, up = true))
        gesture.down(360, 580, 50f, 100f)
        assertEquals(WindowDrag(2, start, WindowTap(100, 600)), move(50f, 300f, up = true))
    }

    @Test fun draggingOutsideClampsOnlyAfterAValidDown() {
        gesture.down(400, 580, 19f, 240f)
        assertNull(move(50f, 500f, up = true))
        gesture.down(400, 580, 70f, 100f)
        assertEquals(WindowDrag(2, WindowTap(100, 200), WindowTap(0, 1159)),
            gesture.move(400, 580, -400f, 800f, true, false))
        assertNull(app.mapTap(360, 580, Float.POSITIVE_INFINITY, 1f, clamp = true))
    }

    @Test fun cancellationIgnoresRemainingMovesAndUp() {
        gesture.down(360, 580, 10f, 10f)
        gesture.cancel()
        assertNull(move(10f, 200f))
        assertNull(move(10f, 10f, up = true))
    }

    @Test fun coalescingPreservesTheOriginAndOrderingOfOtherInputs() {
        val inputs = WindowInputs()
        val start = WindowTap(112, 74)
        repeat(100) { inputs.offer(WindowDrag(1, start, WindowTap(112, it))) }
        inputs.offer(WindowDrag(2, start, WindowTap(200, 74)))
        inputs.offer(start)
        assertEquals("drag 1 112 74 112 99", inputs.poll(0)?.command(app))
        assertEquals("drag 2 112 74 200 74", inputs.poll(0)?.command(app))
        assertEquals("112 74", inputs.poll(0)?.command(app))
        assertNull(inputs.poll(0))
    }

    @Test fun invalidCoordinatesAndIdentifiersAreNotSent() {
        val start = WindowTap(0, 0)
        for (input in listOf(WindowDrag(0, start, start), WindowDrag(1, WindowTap(-1, 0), start),
            WindowDrag(2, start, WindowTap(720, 1159)), WindowTap(719, 1160))) {
            assertThrows(IllegalArgumentException::class.java) { input.command(app) }
        }
    }
}
