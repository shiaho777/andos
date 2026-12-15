package com.hakios.vm

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.Window
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal class AtlasPanel(private val activity: Activity) {
    private val taps = ArrayBlockingQueue<AtlasTap>(8)
    private val dialog = Dialog(activity)
    private val image = ImageView(activity)
    @Volatile private var closed = false

    init {
        val metrics = activity.resources.displayMetrics
        val width = minOf((metrics.widthPixels * .89f).toInt(), (370 * metrics.density).toInt(),
            (metrics.heightPixels * .63f).toInt())
        val height = width * AtlasFrames.HEIGHT / AtlasFrames.WIDTH
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 22 * metrics.density
                setColor(0xff102335.toInt())
            }
            clipToOutline = true
        }
        val gesture = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                AtlasFrames.mapTap(image.width, image.height, e.x, e.y)?.let { taps.offer(it) }
                return true
            }
        })
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        image.setOnClickListener { taps.offer(AtlasFrames.BUTTON) }
        image.setOnTouchListener { _, event ->
            gesture.onTouchEvent(event)
            true
        }
        content.addView(image, width, height)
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
        dialog.setOnDismissListener { close() }
    }

    fun nextTap(): AtlasTap? {
        if (closed) return null
        val tap = taps.poll(120, TimeUnit.SECONDS)
        return if (closed) null else tap
    }

    fun show(bitmap: Bitmap) = activity.runOnUiThread {
        if (!closed && !activity.isFinishing && !activity.isDestroyed) {
            image.setImageBitmap(bitmap)
            val active = bitmap.getPixel(82, 694) and 0xffffff == 0xffbd86
            image.contentDescription = if (active) "Atlas 路线，徒步中。结束徒步" else "Atlas 路线，待出发。开始徒步"
            if (!dialog.isShowing) dialog.show()
        } else close()
    }

    fun close() {
        if (closed) return
        closed = true
        taps.offer(AtlasFrames.BUTTON)
        dialog.dismiss()
        image.setImageDrawable(null)
    }
}
