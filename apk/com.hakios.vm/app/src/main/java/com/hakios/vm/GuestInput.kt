package com.hakios.vm

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageView
import kotlin.math.abs

internal inline fun fitGuest(hostWidth: Int, hostHeight: Int, sourceWidth: Int, sourceHeight: Int,
                             apply: (Int, Int, Int, Int) -> Unit) {
    val width = minOf(hostWidth.toLong(), hostHeight.toLong() * sourceWidth / sourceHeight).toInt()
    val height = minOf(hostHeight.toLong(), hostWidth.toLong() * sourceHeight / sourceWidth).toInt()
    apply((hostWidth - width) / 2, (hostHeight - height) / 2, width, height)
}

internal class GuestInput(
    private val screen: View,
    private val display: ImageView,
    private val touch: (Int, Int, Boolean?) -> Unit,
    private val openControls: () -> Unit
) {
    var frame: SharedScanout? = null
        set(value) {
            if (field !== value) release()
            field = value
        }
    private val slop = ViewConfiguration.get(screen.context).scaledTouchSlop
    private var pending: MotionEvent? = null
    private var left = 0f
    private var top = 0f
    private var width = 0f
    private var height = 0f
    private var edgePointer = MotionEvent.INVALID_POINTER_ID
    private var offsetX = 0f
    private var offsetY = 0f
    private var pointer = MotionEvent.INVALID_POINTER_ID
    var lastGuestTap = -1L
    private var lastX = 0
    private var lastY = 0
    private var touchFrame: SharedScanout? = null
    private var sharedTouchCancelled = false
    private val touchIds = IntArray(10) { MotionEvent.INVALID_POINTER_ID }
    private val touchPositions = IntArray(touchIds.size)

    fun send(event: MotionEvent): Boolean {
        val arrived = if (BuildConfig.APK_LATENCY) System.nanoTime() else 0L
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            release()
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) {
            release()
            val image = display.drawable
            val sourceWidth = frame?.width ?: image?.intrinsicWidth ?: return false
            val sourceHeight = frame?.height ?: image?.intrinsicHeight ?: return false
            if (sourceWidth <= 0 || sourceHeight <= 0) return false
            fitGuest(screen.width, screen.height, sourceWidth, sourceHeight) { x, y, w, h ->
                left = x.toFloat()
                top = y.toFloat()
                width = w.toFloat()
                height = h.toFloat()
            }
            if (width <= 0 || height <= 0) return false
            if (event.x !in left..left + width || event.y !in top..top + height) {
                pending = MotionEvent.obtain(event)
                return true
            }
        } else if (pending != null) {
            val down = checkNotNull(pending)
            val dx = event.x - down.x
            val dy = event.y - down.y
            val moved = dx * dx + dy * dy > slop * slop
            if (action == MotionEvent.ACTION_MOVE && !moved) return true
            pending = null
            try {
                if (action == MotionEvent.ACTION_UP && !moved) {
                    openControls()
                    return true
                }
                val edgeX = down.x.coerceIn(left, left + width)
                val edgeY = down.y.coerceIn(top, top + height)
                val inward = if (edgeX != down.x) (edgeX - down.x) * dx > 0 && abs(dx) >= abs(dy)
                    else (edgeY - down.y) * dy > 0 && abs(dy) >= abs(dx)
                if (!inward || !moved || event.pointerCount != 1) return true
                edgePointer = down.getPointerId(0)
                offsetX = down.x - edgeX
                offsetY = down.y - edgeY
                forward(down, arrived)
            } finally {
                down.recycle()
            }
        } else if (touchFrame == null && pointer == MotionEvent.INVALID_POINTER_ID) return true
        return forward(event, arrived)
    }

    private fun mappedX(event: MotionEvent, index: Int, id: Int): Float =
        ((event.getX(index) - left - (if (id == edgePointer) offsetX else 0f)) / width).coerceIn(0f, 1f)

    private fun mappedY(event: MotionEvent, index: Int, id: Int): Float =
        ((event.getY(index) - top - (if (id == edgePointer) offsetY else 0f)) / height).coerceIn(0f, 1f)

    private fun forward(event: MotionEvent, arrived: Long): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            touchFrame = frame?.takeIf { it.hasSharedTouch() }
            sharedTouchCancelled = false
        }
        if (action == MotionEvent.ACTION_UP && (touchFrame != null || pointer != MotionEvent.INVALID_POINTER_ID))
            lastGuestTap = event.eventTime
        touchFrame?.let { return sendSharedTouch(it, event, arrived) }
        val index = if (action == MotionEvent.ACTION_MOVE) event.findPointerIndex(pointer) else event.actionIndex
        if (index < 0) return true
        val id = event.getPointerId(index)
        val x = mappedX(event, index, id)
        val y = mappedY(event, index, id)
        val button = when (action) {
            MotionEvent.ACTION_DOWN -> {
                pointer = id
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (id != pointer) return true
                pointer = MotionEvent.INVALID_POINTER_ID
                false
            }
            MotionEvent.ACTION_MOVE -> {
                if (id != pointer) return true
                null
            }
            else -> return true
        }
        lastX = (x * 32767).toInt()
        lastY = (y * 32767).toInt()
        touch(lastX, lastY, button)
        if (arrived != 0L) ApkLatency.record("fallback $arrived")
        return true
    }

    private fun sendSharedTouch(frame: SharedScanout, event: MotionEvent, arrived: Long): Boolean {
        val action = event.actionMasked
        val index = event.actionIndex
        val changedId = event.getPointerId(index)
        if (!sharedTouchCancelled) {
            if (action == MotionEvent.ACTION_DOWN || (action == MotionEvent.ACTION_POINTER_DOWN &&
                event.getX(index) in left..left + width && event.getY(index) in top..top + height)) {
                val slot = touchIds.indexOf(MotionEvent.INVALID_POINTER_ID)
                if (slot >= 0) touchIds[slot] = changedId
            }
            var active = 0
            for (slot in touchIds.indices) {
                val id = touchIds[slot]
                if (id == MotionEvent.INVALID_POINTER_ID) continue
                val contact = event.findPointerIndex(id)
                if (contact >= 0) {
                    val x = mappedX(event, contact, id)
                    val y = mappedY(event, contact, id)
                    touchPositions[slot] = (x * 65535).toInt() or ((y * 65535).toInt() shl 16)
                }
                if (action == MotionEvent.ACTION_UP || (action == MotionEvent.ACTION_POINTER_UP && id == changedId)) {
                    if (id == edgePointer) edgePointer = MotionEvent.INVALID_POINTER_ID
                    touchIds[slot] = MotionEvent.INVALID_POINTER_ID
                } else {
                    active = active or (1 shl slot)
                }
            }
            sharedTouchCancelled = !frame.sendTouches(active, touchPositions, event.eventTime, arrived, action)
        }
        if (action == MotionEvent.ACTION_UP) {
            touchFrame = null
            touchIds.fill(MotionEvent.INVALID_POINTER_ID)
        }
        return true
    }

    fun release() {
        edgePointer = MotionEvent.INVALID_POINTER_ID
        pending?.recycle()
        pending = null
        lastGuestTap = -1
        touchFrame?.sendTouches(0, touchPositions)
        touchFrame = null
        touchIds.fill(MotionEvent.INVALID_POINTER_ID)
        if (pointer == MotionEvent.INVALID_POINTER_ID) return
        touch(lastX, lastY, false)
        pointer = MotionEvent.INVALID_POINTER_ID
    }
}
