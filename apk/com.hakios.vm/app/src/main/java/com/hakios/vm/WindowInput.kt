package com.hakios.vm

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

internal sealed interface WindowInput {
    fun command(app: WindowApp): String
}

internal data class WindowTap(val x: Int, val y: Int) : WindowInput {
    override fun command(app: WindowApp): String {
        require(x in 0 until app.width && y in 0 until app.height)
        return "$x $y"
    }
}

internal data class WindowDrag(val id: Int, val start: WindowTap, val point: WindowTap) : WindowInput {
    override fun command(app: WindowApp): String {
        require(id > 0)
        return "drag $id ${start.command(app)} ${point.command(app)}"
    }
}

internal class WindowGesture(private val app: WindowApp, private val slop: Int) {
    private var start: WindowTap? = null
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var identifier = 0

    fun down(width: Int, height: Int, x: Float, y: Float) {
        start = app.mapTap(width, height, x, y)
        downX = x
        downY = y
        dragging = false
        identifier = if (identifier == Int.MAX_VALUE) 1 else identifier + 1
    }

    fun move(width: Int, height: Int, x: Float, y: Float, up: Boolean, allowTap: Boolean): WindowInput? {
        val origin = start ?: return null
        if (up) cancel()
        val dx = x - downX
        val dy = y - downY
        if (dx * dx + dy * dy > slop * slop) dragging = true
        if (!dragging) return if (up && allowTap) app.mapTap(width, height, x, y) else null
        val point = app.mapTap(width, height, x, y, clamp = true) ?: return null
        return WindowDrag(identifier, origin, point)
    }

    fun cancel() {
        start = null
    }
}

internal class WindowInputs {
    private val queue = LinkedBlockingDeque<WindowInput>(8)

    fun offer(event: WindowInput) {
        if (event is WindowDrag) {
            val last = queue.peekLast()
            if (last is WindowDrag && last.id == event.id) queue.removeLastOccurrence(last)
        }
        queue.offerLast(event)
    }

    fun poll(delay: Long): WindowInput? = queue.pollFirst(delay, TimeUnit.MILLISECONDS)
}
