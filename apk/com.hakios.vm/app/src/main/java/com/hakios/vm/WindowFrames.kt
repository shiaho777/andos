package com.hakios.vm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import java.io.File

internal class WindowFrames(private val app: WindowApp, private val process: Process, private val directory: File) {
    private var sequence = 0

    private fun receive(): Bitmap {
        val file = directory.resolve("frame-${sequence++}.png")
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!file.isFile) {
            check(process.isAlive) { "${app.title} 已退出，未收到第 $sequence 帧。" }
            check(SystemClock.elapsedRealtime() < deadline) { "等待 UIKit 画面超时。" }
            Thread.sleep(12)
        }
        try {
            require(file.length() in 1..(app.width * app.height * 4L + 131072)) { "${app.title} 图像大小无效。" }
            val bytes = file.readBytes()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outMimeType == "image/png" && bounds.outWidth == app.width && bounds.outHeight == app.height) {
                "${app.title} 图像格式或分辨率有误。"
            }
            return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "无法解码 UIKit 画面。" }
        } finally {
            check(file.delete()) { "无法回收 ${app.title} 画面。" }
        }
    }

    private fun send(tap: WindowTap): Bitmap {
        require(tap.x in 0 until app.width && tap.y in 0 until app.height)
        process.outputStream.apply {
            write("${tap.x} ${tap.y}\n".toByteArray())
            flush()
        }
        return receive()
    }

    private fun verifySample(initial: Bitmap, button: WindowTap): Bitmap {
        when (app) {
            WindowApp.ATLAS -> check(rgb(initial, 82, 694) == 0x86f5cb && rgb(initial, 340, 498) == 0x102335 &&
                pixels(initial, 42, 96, 438, 59).count { it == -1 } > 1200) { "Atlas 首帧缺少路线标题或按钮。" }
            WindowApp.ORBIT -> check(rgb(initial, 40, 40) == 0x5856d6 &&
                pixels(initial, 120, 680, 520, 115).count { it == -1 } > 2000 &&
                buttonInk(initial) > 1200) { "Orbit 首帧缺少标题或按钮。" }
        }
        check(send(WindowTap(48, 410)).sameAs(initial)) { "点按空白区域意外改变了应用状态。" }
        val active = send(button)
        when (app) {
            WindowApp.ATLAS -> {
                val before = pixels(initial, 525, 32, 107, 48)
                val after = pixels(active, 525, 32, 107, 48)
                check(rgb(active, 82, 694) == 0xffbd86 && after.count { it == 0xfff2fafc.toInt() } > 180 &&
                    after.indices.count { before[it] != after[it] } > 180) { "Atlas 按钮或状态文字没有响应。" }
            }
            WindowApp.ORBIT -> check(rgb(active, 40, 40) == 0x05756b && buttonInk(active) in 400..1150) {
                "Orbit 没有切换背景和按钮文字。"
            }
        }
        val restored = send(button)
        check(restored.sameAs(initial)) { "${app.title} 未恢复初始状态。" }
        Log.i("HakiOSUserspace", "${app.title} UIKit ${app.width}x${app.height} verified")
        return restored
    }

    fun run(panel: WindowPanel?) {
        val initial = receive()
        val first = app.button?.let { verifySample(initial, it) } ?: initial
        if (panel == null) return
        panel.show(first)
        while (true) {
            val tap = panel.nextTap { process.isAlive } ?: break
            panel.show(send(tap))
        }
    }

    private fun buttonInk(frame: Bitmap) =
        pixels(frame, 185, 832, 380, 104).count { it == 0xff000000.toInt() }

    private fun rgb(bitmap: Bitmap, x: Int, y: Int) = bitmap.getPixel(x, y) and 0xffffff

    private fun pixels(frame: Bitmap, x: Int, y: Int, width: Int, height: Int) =
        IntArray(width * height).also { frame.getPixels(it, 0, width, x, y, width, height) }
}
