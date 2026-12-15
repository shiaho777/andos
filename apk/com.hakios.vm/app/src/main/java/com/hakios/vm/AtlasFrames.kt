package com.hakios.vm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import java.io.File

internal data class AtlasTap(val x: Int, val y: Int)

internal class AtlasFrames(private val process: Process, private val directory: File) {
    private var sequence = 0

    private fun receive(): Bitmap {
        val file = directory.resolve("frame-${sequence++}.png")
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!file.isFile) {
            check(process.isAlive) { "Atlas 已退出，未收到第 $sequence 帧。" }
            check(SystemClock.elapsedRealtime() < deadline) { "等待 UIKit 画面超时。" }
            Thread.sleep(12)
        }
        try {
            require(file.length() in 1..2_000_000) { "Atlas 图像大小无效。" }
            val bytes = file.readBytes()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outMimeType == "image/png" && bounds.outWidth == WIDTH && bounds.outHeight == HEIGHT) {
                "Atlas 图像格式或分辨率有误。"
            }
            return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "无法解码 UIKit 画面。" }
        } finally {
            check(file.delete()) { "无法回收 Atlas 画面。" }
        }
    }

    private fun send(tap: AtlasTap): Bitmap {
        require(tap.x in 0 until WIDTH && tap.y in 0 until HEIGHT)
        process.outputStream.apply {
            write("${tap.x} ${tap.y}\n".toByteArray())
            flush()
        }
        return receive()
    }

    fun run(panel: AtlasPanel?) {
        val initial = receive()
        check(rgb(initial, 82, 694) == 0x86f5cb && rgb(initial, 340, 498) == 0x102335 &&
            pixels(initial, 42, 96, 438, 59).count { it == 0xffffffff.toInt() } > 1200) { "UIKit 首帧缺少路线标题或按钮。" }
        check(send(AtlasTap(48, 410)).sameAs(initial)) { "点按地图意外改变了路线状态。" }
        val active = send(BUTTON)
        val before = pixels(initial, 525, 32, 107, 48)
        val after = pixels(active, 525, 32, 107, 48)
        check(rgb(active, 82, 694) == 0xffbd86 && after.count { it == 0xfff2fafc.toInt() } > 180 &&
            after.indices.count { before[it] != after[it] } > 180) { "UIKit 按钮或状态文字没有响应。" }
        val restored = send(BUTTON)
        check(restored.sameAs(initial)) { "Atlas 未恢复初始状态。" }
        Log.i("HakiOSUserspace", "UIKit 672x784 verified: map, start, finish")
        if (panel != null) {
            panel.show(restored)
            while (true) {
                val tap = panel.nextTap() ?: break
                panel.show(send(tap))
            }
        }
    }

    companion object {
        const val WIDTH = 672
        const val HEIGHT = 784
        val BUTTON = AtlasTap(336, 694)

        fun mapTap(width: Int, height: Int, x: Float, y: Float): AtlasTap? {
            if (width <= 0 || height <= 0) return null
            val scale = minOf(width.toFloat() / WIDTH, height.toFloat() / HEIGHT)
            val u = (x - (width - WIDTH * scale) / 2) / scale
            val v = (y - (height - HEIGHT * scale) / 2) / scale
            return if (u >= 0 && u < WIDTH && v >= 0 && v < HEIGHT) AtlasTap(u.toInt(), v.toInt()) else null
        }

        private fun rgb(bitmap: Bitmap, x: Int, y: Int) = bitmap.getPixel(x, y) and 0xffffff

        private fun pixels(frame: Bitmap, x: Int, y: Int, width: Int, height: Int) =
            IntArray(width * height).also { frame.getPixels(it, 0, width, x, y, width, height) }
    }
}
