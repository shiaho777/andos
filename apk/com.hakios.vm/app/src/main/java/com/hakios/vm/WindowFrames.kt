package com.hakios.vm

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import java.util.zip.CRC32

internal class WindowFrames(private val app: WindowApp, private val process: Process, private val stream: WindowStream) {
    private fun receive(starting: WindowPanel? = null): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (true) {
            if (starting?.closed == true) throw java.io.InterruptedIOException()
            stream.poll()?.let { return it }
            check(process.isAlive) { "${app.title} 已退出，未收到第 ${stream.sequence + 1} 帧。" }
            check(SystemClock.elapsedRealtime() < deadline) { "等待 UIKit 画面超时。" }
            Thread.sleep(2)
        }
    }

    private fun request(input: WindowInput?): Boolean {
        val command = input?.command(app) ?: "refresh"
        process.outputStream.apply {
            write("$command\n".toByteArray())
            flush()
        }
        return receive()
    }

    private fun snapshot() = Bitmap.createBitmap(app.width, app.height, Bitmap.Config.ARGB_8888).apply {
        copyPixelsFromBuffer(stream.frame())
    }

    private fun verifySample(button: WindowTap) {
        val initial = snapshot()
        when (app) {
            WindowApp.ATLAS -> check(rgb(initial, 82, 694) == 0x86f5cb && rgb(initial, 340, 498) == 0x102335 &&
                pixels(initial, 42, 96, 438, 59).count { it == -1 } > 1200) { "Atlas 首帧缺少路线标题或按钮。" }
            WindowApp.ORBIT -> check(rgb(initial, 40, 40) == 0x5856d6 &&
                pixels(initial, 120, 680, 520, 115).count { it == -1 } > 2000 &&
                buttonInk(initial) > 1200) { "Orbit 首帧缺少标题或按钮。" }
        }
        check(!request(WindowTap(48, 410))) { "点按空白区域意外改变了应用状态。" }
        check(request(button)) { "UIKit 按钮无响应。" }
        val active = snapshot()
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
        check(request(button) && snapshot().sameAs(initial)) { "${app.title} 未恢复初始状态。" }
        Log.i("HakiOSUserspace", "${app.title} UIKit ${app.width}x${app.height} verified")
        check(!request(null)) { "静态窗口在刷新后发生了变化。" }
    }

    fun run(panel: WindowPanel?, verifyMotion: Boolean) {
        check(receive(panel))
        if (panel == null) app.button?.let { verifySample(it) }
        if (panel == null && !verifyMotion) return
        panel?.show(stream.frame(), stream.field, null)
        val start = SystemClock.elapsedRealtime()
        val pacer = WindowPacer(start)
        val hashes = mutableSetOf<Long>()
        if (verifyMotion) hashes.add(checksum())
        var taps = 0
        var moves = 0
        var suspended = false
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val delay = when {
                suspended -> 5_000L
                panel != null -> pacer.frameDelay(now)
                else -> pacer.delay(now) ?: break
            }
            if (verifyMotion && now - start >= 10_000) break
            val input = if (panel == null) {
                Thread.sleep(delay)
                null
            } else panel.nextInput(delay)
            val at = SystemClock.elapsedRealtime()
            if (input == WindowState.CLOSE) break
            if (suspended && input != WindowState.FOREGROUND) {
                check(process.isAlive) { "应用在后台退出。" }
                continue
            }
            if (input == WindowState.BACKGROUND) suspended = true
            if (input == WindowState.FOREGROUND) suspended = false
            if (input is WindowTap) taps++
            if (input is WindowDrag || input is WindowZoom) moves++
            val previous = stream.field
            val changed = request(input)
            if (stream.exitRequested) {
                check(input == WindowState.BACK) { "意外的 UIKit 退出请求。" }
                break
            }
            pacer.requested(at, input != null, changed, stream.animating)
            if (changed && verifyMotion) hashes.add(checksum())
            if (suspended) continue
            if (input == WindowState.FOREGROUND || changed || previous != stream.field ||
                input is WindowEdit || input is WindowDone || input is WindowTap && stream.field != null) {
                panel?.show(if (changed) stream.frame() else null, stream.field, input)
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - start
        val distinct = if (verifyMotion) " distinct=${hashes.size}" else ""
        Log.i("HakiOSUserspace", "${app.bundle} stream frames=${stream.sequence} changes=${stream.revision} " +
            "taps=$taps moves=$moves elapsedMs=$elapsed$distinct")
        if (verifyMotion) {
            check(taps == 0 && moves == 0 && hashes.size >= 3) { "未检测到至少三个不同的无触摸画面。" }
        }
    }

    private fun checksum() = CRC32().apply { update(stream.frame()) }.value

    private fun buttonInk(frame: Bitmap) =
        pixels(frame, 185, 832, 380, 104).count { it == 0xff000000.toInt() }

    private fun rgb(bitmap: Bitmap, x: Int, y: Int) = bitmap.getPixel(x, y) and 0xffffff

    private fun pixels(frame: Bitmap, x: Int, y: Int, width: Int, height: Int) =
        IntArray(width * height).also { frame.getPixels(it, 0, width, x, y, width, height) }
}
