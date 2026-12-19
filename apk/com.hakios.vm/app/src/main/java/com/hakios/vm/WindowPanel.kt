package com.hakios.vm

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal class WindowPanel(private val activity: Activity, val app: WindowApp) {
    val startup = InstallRequest()
    private val velocity = VelocityTracker.obtain()
    private val inputs = WindowInputs()
    private var background = false
    private var expanded = false
    private val gesture = WindowGesture(app, ViewConfiguration.get(activity).scaledTouchSlop)
    private val dialog = object : Dialog(activity) {
        override fun cancel() {
            if (!closed && !background) inputs.offer(WindowState.BACK)
        }
    }
    private val editor = WindowEditor(activity, inputs)
    private val editing = LinearLayout(activity)
    private val done = Button(activity)
    private val image = ImageView(activity)
    private val zoom = object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var id = 0
        private var span = 0f
        private var last: WindowZoom? = null

        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            val anchor = app.mapTap(image.width, image.height, detector.focusX, detector.focusY) ?: return false
            span = detector.currentSpan
            if (!span.isFinite() || span < 1) return false
            id = if (id == Int.MAX_VALUE) 1 else id + 1
            last = WindowZoom(id, anchor, anchor, 1000, false)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val previous = last ?: return false
            val center = app.mapTap(image.width, image.height, detector.focusX, detector.focusY, clamp = true)
                ?: return false
            val ratio = detector.currentSpan / span
            if (!ratio.isFinite()) return false
            val scale = (ratio * 1000).roundToInt().coerceIn(1, 100_000)
            val next = previous.copy(center = center, scale = scale)
            if (next != previous) inputs.offer(next)
            last = next
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            finish()
        }

        fun finish() {
            last?.let { inputs.offer(it.copy(ended = true)) }
            last = null
        }
    }
    private val scaleDetector = ScaleGestureDetector(activity, zoom).apply {
        isQuickScaleEnabled = false
        isStylusScaleEnabled = false
    }
    private val bitmap by lazy { Bitmap.createBitmap(app.width, app.height, Bitmap.Config.ARGB_8888) }
    @Volatile var opened = false
        private set
    @Volatile var closed = false
        private set

    init {
        val metrics = activity.resources.displayMetrics
        val available = (metrics.widthPixels * .89f).toInt()
        val maxHeight = (metrics.heightPixels * .76f).toInt()
        val width = minOf(available, (370 * metrics.density).toInt(), maxHeight * app.width / app.height)
            .coerceAtLeast(minOf(available, (244 * metrics.density).toInt()))
        val height = (width * app.height / app.width).coerceIn(1, maxHeight.coerceAtLeast(1))
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 22 * metrics.density
                setColor(0xff102335.toInt())
            }
            clipToOutline = true
        }
        val config = ViewConfiguration.get(activity)
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        app.button?.let { button -> image.setOnClickListener { inputs.offer(button) } }
        image.setOnTouchListener { _, event ->
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) velocity.clear()
            velocity.addMovement(event)
            if (event.pointerCount > 1) gesture.cancel()?.let(inputs::offer)
            scaleDetector.onTouchEvent(event)
            val input = when {
                event.pointerCount != 1 -> null
                action == MotionEvent.ACTION_DOWN -> gesture.press(image.width, image.height, event.x, event.y)
                action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP -> {
                    val release = if (action == MotionEvent.ACTION_UP) {
                        velocity.computeCurrentVelocity(1000, config.scaledMaximumFlingVelocity.toFloat())
                        app.mapVelocity(image.width, image.height, velocity.xVelocity, velocity.yVelocity,
                            config.scaledMinimumFlingVelocity)
                    } else null
                    gesture.update(image.width, image.height, event.x, event.y, release,
                        event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout())
                }
                else -> gesture.cancel()
            }
            input?.let(inputs::offer)
            true
        }
        content.addView(image, LinearLayout.LayoutParams(width, height, 1f))
        editing.visibility = LinearLayout.GONE
        editing.addView(editor, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        done.text = "完成"
        done.setOnClickListener { editor.finish() }
        editing.addView(done, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
        content.addView(editing, width, (50 * metrics.density).toInt())
        val actions = LinearLayout(activity)
        fun action(label: String, weight: Float, clicked: (Button) -> Unit) {
            val button = Button(activity).apply {
                text = label
                isAllCaps = false
                gravity = Gravity.CENTER
                setTextColor(0xffb8d6ff.toInt())
                setBackgroundColor(0xff162d42.toInt())
                setOnClickListener { clicked(this) }
            }
            actions.addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight))
        }
        action("放大", 1f) { button ->
            gesture.cancel()?.let(inputs::offer)
            zoom.finish()
            expanded = !expanded
            button.text = if (expanded) "还原" else "放大"
            val span = if (expanded) LinearLayout.LayoutParams.MATCH_PARENT else width
            val frameHeight = if (expanded) 0 else height
            image.layoutParams = LinearLayout.LayoutParams(span, frameHeight, 1f)
            editing.layoutParams = editing.layoutParams.apply { this.width = span }
            actions.layoutParams = actions.layoutParams.apply { this.width = span }
            (content.background as GradientDrawable).cornerRadius = if (expanded) 0f else 22 * metrics.density
            dialog.window?.setLayout(span, if (expanded) LinearLayout.LayoutParams.MATCH_PARENT
                else LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        action("返回 HakiOS", 1.6f) { close() }
        content.addView(actions, width, (52 * metrics.density).toInt())
        image.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (!closed && (r - l != oldR - oldL || b - t != oldB - oldT)) {
                gesture.cancel()?.let(inputs::offer)
                zoom.finish()
            }
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setContentView(content)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.setOnDismissListener { close() }
    }

    fun setBackground(value: Boolean) {
        if (closed || background == value) return
        background = value
        if (value) {
            gesture.cancel()
            zoom.finish()
            inputs.suspendInput()
            velocity.clear()
            editor.sync(null, null)
            dialog.hide()
        }
        inputs.offer(if (value) WindowState.BACKGROUND else WindowState.FOREGROUND)
    }

    fun nextInput(delay: Long): WindowInput? = inputs.poll(delay)

    fun show(frame: ByteBuffer?, field: WindowField?, input: WindowInput?) {
        if (closed) return
        val copied = CountDownLatch(1)
        activity.runOnUiThread {
            try {
                if (closed || activity.isFinishing || activity.isDestroyed) {
                    close()
                    return@runOnUiThread
                }
                if (frame != null) display(frame)
                if (!background) {
                    if (!dialog.isShowing) dialog.show()
                    opened = true
                    editing.visibility = if (field == null) LinearLayout.GONE else LinearLayout.VISIBLE
                    done.visibility = if (field?.multiline == true) Button.VISIBLE else Button.GONE
                    val height = if (field?.multiline == true) 96 else 50
                    val pixels = (height * activity.resources.displayMetrics.density).toInt()
                    if (editing.layoutParams.height != pixels) {
                        editing.layoutParams = editing.layoutParams.apply { this.height = pixels }
                    }
                    editor.sync(field, input)
                }
            } finally {
                copied.countDown()
            }
        }
        check(copied.await(5, TimeUnit.SECONDS)) { "等待窗口显示超时。" }
    }

    private fun display(frame: ByteBuffer) {
        bitmap.copyPixelsFromBuffer(frame)
        if (image.drawable == null) image.setImageBitmap(bitmap) else image.invalidate()
        image.contentDescription = when (app) {
            WindowApp.ATLAS -> if (bitmap.getPixel(82, 694) and 0xffffff == 0xffbd86)
                "Atlas 路线，徒步中。结束徒步" else "Atlas 路线，待出发。开始徒步"
            WindowApp.ORBIT -> if (bitmap.getPixel(40, 40) and 0xffffff == 0x05756b)
                "Orbit，已入轨。返回发射台" else "Orbit，准备就绪。发射"
            else -> "${app.title} 应用窗口"
        }
    }

    fun close() {
        if (closed) return
        closed = true
        startup.cancel()
        inputs.offer(WindowState.CLOSE)
        image.setOnTouchListener(null)
        velocity.recycle()
        editor.sync(null, null)
        dialog.dismiss()
        image.setImageDrawable(null)
    }
}
