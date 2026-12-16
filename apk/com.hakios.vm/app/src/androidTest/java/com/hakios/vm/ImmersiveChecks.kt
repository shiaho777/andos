package com.hakios.vm

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.ImageView
import android.widget.Button
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun Instrumentation.verifyImmersive() {
    val intent = Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val activity = startActivitySync(intent) as MainActivity
    val session = activity.guest
    val screen = session.getChildAt(0)
    val bars = WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
    val ring = ByteBuffer.allocateDirect(8192).order(ByteOrder.nativeOrder())
    val offset = 4096
    ring.putInt(offset, 0x484b5432)
    fun written() = ring.getInt(offset + 8)
    fun active(index: Int) = ring.getInt(offset + 16 + index * 52)
    fun position(index: Int) = ring.getInt(offset + 20 + index * 52)
    fun ui(block: () -> Unit) {
        var result: Result<Unit>? = null
        runOnMainSync { result = runCatching(block) }
        checkNotNull(result).getOrThrow()
    }
    fun await(label: String, condition: () -> Boolean) {
        repeat(100) {
            var ok = false
            ui { ok = condition() }
            if (ok) return
            SystemClock.sleep(40)
        }
        error(label)
    }
    fun press(label: String) {
        val matches = arrayListOf<View>()
        session.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT)
        val key = matches.filterIsInstance<Button>().single { it.isShown && it.text == label }
        check(key.performClick())
    }
    fun touch(action: Int, x: Float, y: Float) {
        val time = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(time, time, action, x, y, 0)
        try {
            check(session.dispatchTouchEvent(event))
        } finally {
            event.recycle()
        }
    }
    val ready = SessionStatus("iOS 已启动 · KVM + GPU", SessionPhase.READY)
    try {
        await("Launcher not visible") { activity.hasWindowFocus() && session.rootView.rootWindowInsets.isVisible(bars) }
        ui {
            session.enter()
            check(!session.interactive)
            activity.input.frame = SharedScanout(ByteBuffer.allocateDirect(4), 512, 512, 2048, ring, activity.cacheDir)
            session.update(ready)
        }
        await("Immersive window does not fill display") {
            val bounds = activity.windowManager.currentWindowMetrics.bounds
            val insets = screen.rootWindowInsets
            screen.width == bounds.width() && screen.height == bounds.height() &&
                !insets.isVisible(WindowInsets.Type.statusBars()) && !insets.isVisible(WindowInsets.Type.navigationBars())
        }
        ui {
            check(screen.systemGestureExclusionRects.single().contains(0, screen.height / 2))
            val x = screen.width / 2f
            val y = screen.height / 2f
            touch(MotionEvent.ACTION_DOWN, x, y)
            check(active(0) == 1 && position(0) == 0x7fff7fff)
            val props = Array(2) { MotionEvent.PointerProperties().apply { id = it } }
            val coords = Array(2) { i -> MotionEvent.PointerCoords().apply { this.x = x + i * 30; this.y = y } }
            val now = SystemClock.uptimeMillis()
            val second = MotionEvent.obtain(now, now, MotionEvent.ACTION_POINTER_DOWN or
                (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
            try {
                check(session.dispatchTouchEvent(second))
                check(active(1) == 3)
            } finally {
                second.recycle()
            }
            touch(MotionEvent.ACTION_CANCEL, x, y)
            check(written() == 3 && active(2) == 0)
            touch(MotionEvent.ACTION_DOWN, x, 2f)
            touch(MotionEvent.ACTION_MOVE, x, 202f)
            touch(MotionEvent.ACTION_UP, x, 302f)
            check(written() == 6 && active(3) == 1 && position(3) ushr 16 == 0)
            check(position(4) ushr 16 > 0 && active(5) == 0)
            touch(MotionEvent.ACTION_DOWN, x, 2f)
            touch(MotionEvent.ACTION_UP, x, 2f)
            check(written() == 6 && !session.interactive)
            press("主屏幕")
            check(session.interactive)
            touch(MotionEvent.ACTION_DOWN, x, y)
            check(active(6) == 1)
            check(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
            check(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP)))
        }
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("Android back did not open controls") { !session.interactive && session.isShown }
        ui {
            check(written() == 8 && active(7) == 0)
            check(screen.systemGestureExclusionRects.isEmpty())
            val x = screen.width / 2f
            val y = screen.height / 2f
            touch(MotionEvent.ACTION_UP, x, y)
            check(written() == 8)
            press("暂停")
            check(session.paused && !session.interactive)
            press("继续 iOS")
            check(!session.paused && session.interactive)
            touch(MotionEvent.ACTION_DOWN, 0f, y)
            touch(MotionEvent.ACTION_MOVE, x, y)
            touch(MotionEvent.ACTION_UP, x, y)
            check(written() == 11 && position(8) and 0xffff == 0 && position(9) and 0xffff == 32767)
            check(active(10) == 0)
            val events = mutableListOf<Triple<Int, Int, Boolean?>>()
            val fallback = GuestInput(screen, ImageView(activity), { px, py, down ->
                events.add(Triple(px, py, down))
            }, { error("Unexpected menu") })
            fallback.frame = SharedScanout(ByteBuffer.allocateDirect(4), 512, 512, 2048, null, activity.cacheDir)
            fun pointer(action: Int, px: Float, py: Float) {
                val time = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(time, time, action, px, py, 0)
                try {
                    check(fallback.send(event))
                } finally {
                    event.recycle()
                }
            }
            pointer(MotionEvent.ACTION_DOWN, x, y)
            pointer(MotionEvent.ACTION_MOVE, -1f, screen.height.toFloat())
            fallback.release()
            pointer(MotionEvent.ACTION_UP, x, y)
            check(events == listOf(Triple(16383, 16383, true), Triple(0, 32767, null), Triple(0, 32767, false)))
            session.back()
            press("锁屏")
            session.back()
            press("保存并退出")
            session.update(SessionStatus("正在保存", SessionPhase.SAVING))
            check(!session.interactive)
            session.update(SessionStatus("保存失败", SessionPhase.SAVE_FAILED))
            check(!session.interactive)
            press("返回 iOS")
            check(session.interactive)
            session.back()
            press("重试保存并退出")
            check(!session.interactive)
            session.leave()
            session.enter(GuestCpu.TCG)
            val timers = arrayListOf<View>()
            session.findViewsWithText(timers, "TCG 模拟启动", View.FIND_VIEWS_WITH_TEXT)
            val timer = timers.filterIsInstance<android.widget.Chronometer>().single()
            check(timer.isShown)
            session.update(SessionStatus("正在准备数据盘"))
            check(timer.isShown)
            session.update(SessionStatus("已启动", SessionPhase.READY))
            check(!timer.isShown)
            session.leave()
            session.enter(GuestCpu.TCG)
            check(timer.isShown)
            press("取消启动")
            check(!timer.isShown)
            session.update(ready)
            check(!session.interactive)
            session.leave()
        }
        await("System bars not restored") { !session.isShown && screen.rootWindowInsets.isVisible(bars) }
    } finally {
        ui { activity.finish() }
    }
}
