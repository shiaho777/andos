package com.hakios.vm

import java.util.Base64
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

internal sealed interface WindowInput {
    fun command(app: WindowApp): String
}

internal data class WindowField(
    val session: Int, val value: String, val multiline: Boolean = false,
    val keyboard: Int = 0, val action: Int = 0, val start: Int = value.length, val end: Int = start
) {
    override fun toString() = "WindowField($session)"
}

internal class WindowEdit(
    val session: Int, private val value: String, private val multiline: Boolean = false,
    private val start: Int = -1, private val end: Int = start
) : WindowInput {
    companion object {
        const val MAX_BYTES = 3072

        fun boundary(value: String, index: Int) = index in 0..value.length &&
            (index == value.length || !value[index].isLowSurrogate())

        fun valid(value: String, multiline: Boolean = false): Boolean = value.length <= MAX_BYTES &&
            value.none { it == '\r' || (!multiline && it == '\n') || it == '\u0000' } &&
            value.toByteArray().let { it.size <= MAX_BYTES && it.decodeToString() == value }
    }

    override fun command(app: WindowApp): String {
        require(session > 0 && valid(value, multiline))
        val encoded = Base64.getEncoder().encodeToString(value.toByteArray())
        if (start == -1 && end == -1) return "edit $session $encoded"
        require(start <= end && boundary(value, start) && boundary(value, end))
        return "input $session $start $end $encoded"
    }
}

internal class WindowDone(private val session: Int) : WindowInput {
    override fun command(app: WindowApp): String {
        require(session > 0)
        return "done $session"
    }
}

internal data class WindowTap(val x: Int, val y: Int) : WindowInput {
    override fun command(app: WindowApp): String {
        require(x in 0 until app.width && y in 0 until app.height)
        return "$x $y"
    }
}

internal enum class WindowState : WindowInput {
    BACKGROUND, FOREGROUND, BACK, CLOSE;
    override fun command(app: WindowApp): String {
        check(this != CLOSE)
        return name.lowercase()
    }
}

internal data class WindowPress(val point: WindowTap, val lift: Boolean = false) : WindowInput {
    override fun command(app: WindowApp) = (if (lift) "lift " else "press ") + point.command(app)
}

internal data class WindowMotion(val point: WindowTap) : WindowInput {
    override fun command(app: WindowApp) = "motion " + point.command(app)
}

internal enum class WindowContact : WindowInput {
    DOWN, CANCEL;
    override fun command(app: WindowApp) = name.lowercase()
}

internal data class WindowVelocity(val x: Int, val y: Int) {
    init {
        require(x in -12000..12000 && y in -12000..12000)
    }
}

internal data class WindowDrag(
    val id: Int, val start: WindowTap, val point: WindowTap, val release: WindowVelocity? = null
) : WindowInput {
    override fun command(app: WindowApp): String {
        require(id > 0)
        val path = "$id ${start.command(app)} ${point.command(app)}"
        return if (release == null) "drag $path" else "end $path ${release.x} ${release.y}"
    }
}

internal data class WindowZoom(
    val id: Int, val anchor: WindowTap, val center: WindowTap, val scale: Int, val ended: Boolean
) : WindowInput {
    override fun command(app: WindowApp): String {
        require(id > 0 && scale in 1..100_000)
        val path = "$id ${anchor.command(app)} ${center.command(app)} $scale"
        return if (ended) "zoomend $path" else "zoom $path"
    }
}

internal class WindowGesture(private val app: WindowApp, private val slop: Int) {
    private var start: WindowTap? = null
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var identifier = 0

    fun down(width: Int, height: Int, x: Float, y: Float): WindowContact? {
        start = app.mapTap(width, height, x, y)
        downX = x
        downY = y
        dragging = false
        identifier = if (identifier == Int.MAX_VALUE) 1 else identifier + 1
        return if (start == null) null else WindowContact.DOWN
    }

    fun press(width: Int, height: Int, x: Float, y: Float): WindowPress? {
        down(width, height, x, y)
        return start?.let { WindowPress(it) }
    }

    fun update(width: Int, height: Int, x: Float, y: Float, release: WindowVelocity?, allowTap: Boolean): WindowInput? {
        val origin = start ?: return null
        val event = move(width, height, x, y, release, allowTap)
        if (event != null) return event
        val point = app.mapTap(width, height, x, y, clamp = true) ?: origin
        return if (release != null) WindowPress(point, true) else WindowMotion(point)
    }

    fun move(width: Int, height: Int, x: Float, y: Float, release: WindowVelocity?, allowTap: Boolean): WindowInput? {
        val origin = start ?: return null
        if (release != null) start = null
        val dx = x - downX
        val dy = y - downY
        if (dx * dx + dy * dy > slop * slop) dragging = true
        if (!dragging) return if (release != null && allowTap) app.mapTap(width, height, x, y) else null
        val point = app.mapTap(width, height, x, y, clamp = true) ?: return null
        return WindowDrag(identifier, origin, point, release)
    }

    fun cancel(): WindowContact? {
        if (start == null) return null
        start = null
        return WindowContact.CANCEL
    }
}

internal class WindowInputs {
    private val queue = LinkedBlockingDeque<WindowInput>(8)

    fun suspendInput() {
        queue.removeIf { it !is WindowEdit && it !is WindowDone && it !is WindowState || it == WindowState.BACK }
        offer(WindowContact.CANCEL)
    }

    fun offer(event: WindowInput) {
        val last = queue.peekLast()
        if ((event == WindowState.BACKGROUND || event == WindowState.FOREGROUND) && last == event) return
        if (event is WindowMotion && last is WindowMotion) queue.removeLastOccurrence(last)
        if (event is WindowEdit && last is WindowEdit && event.session == last.session) {
            queue.removeLastOccurrence(last)
        }
        if (event is WindowDrag && last is WindowDrag && last.id == event.id && last.release == null) {
            queue.removeLastOccurrence(last)
        }
        if (event is WindowZoom && last is WindowZoom && last.id == event.id && !last.ended) {
            queue.removeLastOccurrence(last)
        }
        if (!queue.offerLast(event)) {
            val discard = queue.firstOrNull {
                it is WindowMotion || it is WindowDrag && it.release == null || it is WindowZoom && !it.ended
            } ?: queue.firstOrNull { it == WindowContact.DOWN || it is WindowPress && !it.lift }
                ?: queue.firstOrNull { it is WindowTap || it == WindowState.BACK }
                ?: queue.firstOrNull { it !is WindowState && it !is WindowEdit }
            when {
                discard != null -> queue.removeFirstOccurrence(discard)
                event is WindowMotion || event is WindowDrag && event.release == null ||
                    event is WindowZoom && !event.ended -> return
                else -> queue.pollFirst()
            }
            queue.offerLast(event)
        }
    }

    fun poll(delay: Long): WindowInput? = queue.pollFirst(delay, TimeUnit.MILLISECONDS)
}
