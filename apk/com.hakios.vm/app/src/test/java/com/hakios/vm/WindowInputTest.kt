package com.hakios.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WindowInputTest {
    private val app = WindowApp.developer("dev.test.input", "Input", 360, 580, "a".repeat(64))
    private val stopped = WindowVelocity(0, 0)
    private val gesture = WindowGesture(app, 8)

    private fun move(x: Float, y: Float, up: Boolean = false, allowTap: Boolean = true) =
        gesture.move(360, 580, x, y, if (up) stopped else null, allowTap)

    @Test fun sendsPressMotionAndLiftWithoutSynthesizingATapAfterLongPress() {
        assertEquals("press 20 40", gesture.press(360, 580, 10f, 20f)?.command(app))
        assertEquals("motion 24 44", gesture.update(360, 580, 12f, 22f, null, true)?.command(app))
        assertEquals("lift 24 44", gesture.update(360, 580, 12f, 22f, stopped, false)?.command(app))
        assertNull(gesture.cancel())
    }

    @Test fun multilineCommandsKeepUtf16SelectionAndEncodeLineBreaks() {
        val text = "湖\n🌿"
        val command = WindowEdit(7, text, true, 2, 4).command(app)
        assertEquals("input 7 2 4 " + java.util.Base64.getEncoder().encodeToString(text.toByteArray()), command)
        for ((start, end) in listOf(2 to 3, 3 to 4, 4 to 2, 0 to 5)) {
            assertThrows(IllegalArgumentException::class.java) { WindowEdit(7, text, true, start, end).command(app) }
        }
    }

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
        assertEquals(WindowDrag(1, start, start, stopped), move(50f, 100f, up = true))
        gesture.down(360, 580, 50f, 100f)
        assertEquals(WindowDrag(2, start, WindowTap(100, 600), stopped), move(50f, 300f, up = true))
    }

    @Test fun draggingOutsideClampsOnlyAfterAValidDown() {
        gesture.down(400, 580, 19f, 240f)
        assertNull(move(50f, 500f, up = true))
        gesture.down(400, 580, 70f, 100f)
        assertEquals(WindowDrag(2, WindowTap(100, 200), WindowTap(0, 1159), stopped),
            gesture.move(400, 580, -400f, 800f, stopped, false))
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

    @Test fun releaseUsesImageScaleAndFlingThreshold() {
        assertEquals(WindowVelocity(-1200, 400), app.mapVelocity(400, 580, -600f, 200f, 100))
        assertEquals(WindowVelocity(0, -100), app.mapVelocity(720, 1160, 99f, -100f, 100))
        assertEquals(WindowVelocity(12000, -12000), app.mapVelocity(36, 58, 8000f, -8000f, 100))
        assertEquals(stopped, app.mapVelocity(360, 580, Float.NaN, Float.POSITIVE_INFINITY, 0))
        assertThrows(IllegalArgumentException::class.java) { WindowVelocity(12001, 0) }
    }

    @Test fun queueKeepsFinalPositionAndReleaseVelocity() {
        val inputs = WindowInputs()
        inputs.offer(checkNotNull(gesture.down(360, 580, 50f, 100f)))
        inputs.offer(checkNotNull(move(90f, 100f)))
        inputs.offer(checkNotNull(gesture.move(360, 580, 150f, 100f, WindowVelocity(800, -70), true)))
        assertEquals("down", inputs.poll(0)?.command(app))
        assertEquals("end 1 100 200 300 200 800 -70", inputs.poll(0)?.command(app))
        assertNull(gesture.cancel())
        assertNull(inputs.poll(0))
    }

    @Test fun cancelOnceAndKeepTheLastContactUnderLoad() {
        assertNull(gesture.down(360, 580, -2f, 35f))
        assertNull(gesture.cancel())
        gesture.down(360, 580, 50f, 100f)
        val inputs = WindowInputs()
        repeat(32) { inputs.offer(WindowTap(10, it)) }
        inputs.offer(checkNotNull(gesture.cancel()))
        assertNull(gesture.cancel())
        assertEquals("cancel", generateSequence { inputs.poll(0) }.last().command(app))
    }

    @Test fun textIsBoundedAndEncodedAsOneCommand() {
        val message = "杭州 🌿 / 42"
        val edit = WindowEdit(3, message)
        val command = edit.command(app)
        assertEquals("edit 3", command.substringBeforeLast(' '))
        assertEquals(message, java.util.Base64.getDecoder().decode(command.substringAfterLast(' ')).decodeToString())
        assertEquals("edit 2 ", WindowEdit(2, "").command(app))
        assertEquals(false, edit.toString().contains(message))
        assertEquals(false, WindowField(3, message).toString().contains(message))
        assertEquals(4096, WindowEdit(1, "旅".repeat(1024)).command(app).substringAfterLast(' ').length)
        for (value in listOf("旅".repeat(1025), "\n", "\u0000", "A\rB", "\ud800")) {
            assertThrows(IllegalArgumentException::class.java) { WindowEdit(2, value).command(app) }
        }
        assertThrows(IllegalArgumentException::class.java) { WindowDone(0).command(app) }
        assertThrows(IllegalArgumentException::class.java) { WindowEdit(-1, "abc").command(app) }
    }

    @Test fun onlyAdjacentEditsForTheSameSessionAreMerged() {
        val inputs = WindowInputs()
        repeat(70) { inputs.offer(WindowEdit(1, "draft$it")) }
        val last = WindowEdit(1, "final")
        inputs.offer(last)
        val other = WindowEdit(2, "other")
        inputs.offer(other)
        inputs.offer(WindowDone(2))
        val next = WindowEdit(2, "next")
        inputs.offer(next)
        assertEquals(last, inputs.poll(0))
        assertEquals(other, inputs.poll(0))
        assertEquals("done 2", inputs.poll(0)?.command(app))
        assertEquals(next, inputs.poll(0))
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
