package com.hakios.vm

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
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

internal class WindowPanel(private val activity: Activity, val app: WindowApp) {
    private val velocity = VelocityTracker.obtain()
    private val inputs = WindowInputs()
    private val dialog = Dialog(activity)
    private val editor = WindowEditor(activity, inputs)
    private val image = ImageView(activity)
    private val bitmap by lazy { Bitmap.createBitmap(app.width, app.height, Bitmap.Config.ARGB_8888) }
    @Volatile var closed = false
        private set

    init {
        val metrics = activity.resources.displayMetrics
        val width = minOf((metrics.widthPixels * .89f).toInt(), (370 * metrics.density).toInt(),
            (metrics.heightPixels * .76f * app.width / app.height).toInt())
        val height = width * app.height / app.width
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 22 * metrics.density
                setColor(0xff102335.toInt())
            }
            clipToOutline = true
        }
        val config = ViewConfiguration.get(activity)
        val gesture = WindowGesture(app, config.scaledTouchSlop)
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        app.button?.let { button -> image.setOnClickListener { inputs.offer(button) } }
        image.setOnTouchListener { _, event ->
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) velocity.clear()
            velocity.addMovement(event)
            val input = when {
                event.pointerCount != 1 -> gesture.cancel()
                action == MotionEvent.ACTION_DOWN -> gesture.down(image.width, image.height, event.x, event.y)
                action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP -> {
                    val release = if (action == MotionEvent.ACTION_UP) {
                        velocity.computeCurrentVelocity(1000, config.scaledMaximumFlingVelocity.toFloat())
                        app.mapVelocity(image.width, image.height, velocity.xVelocity, velocity.yVelocity,
                            config.scaledMinimumFlingVelocity)
                    } else null
                    gesture.move(image.width, image.height, event.x, event.y, release,
                        event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout())
                }
                else -> gesture.cancel()
            }
            input?.let(inputs::offer)
            true
        }
        content.addView(image, LinearLayout.LayoutParams(width, height, 1f))
        content.addView(editor, width, (50 * metrics.density).toInt())
        content.addView(Button(activity).apply {
            text = "返回 HakiOS"
            isAllCaps = false
            gravity = Gravity.CENTER
            setTextColor(0xffb8d6ff.toInt())
            setBackgroundColor(0xff162d42.toInt())
            setOnClickListener { close() }
        }, width, (52 * metrics.density).toInt())
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(content)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.setOnDismissListener { close() }
    }

    fun nextInput(delay: Long): WindowInput? = if (closed) null else inputs.poll(delay)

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
                if (!dialog.isShowing) dialog.show()
                editor.sync(field, input)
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
        inputs.offer(WindowContact.CANCEL)
        image.setOnTouchListener(null)
        velocity.recycle()
        editor.sync(null, null)
        dialog.dismiss()
        image.setImageDrawable(null)
    }
}
