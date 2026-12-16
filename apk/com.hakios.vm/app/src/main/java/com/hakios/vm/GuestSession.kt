package com.hakios.vm

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

internal enum class SessionPhase { STARTING, READY, SAVING, SAVE_FAILED, PANIC }

internal data class SessionStatus(val text: String, val phase: SessionPhase = SessionPhase.STARTING)

internal class GuestSession(
    private val activity: Activity,
    private val setup: View,
    private val screen: FrameLayout,
    private val release: () -> Unit,
    private val button: (String) -> Unit,
    private val setPaused: (Boolean) -> Unit,
    private val stop: () -> Unit
) : FrameLayout(activity) {
    private val window = activity.window
    private val bars = WindowInsets.Type.systemBars()
    private val originalCutout = window.attributes.layoutInDisplayCutoutMode
    private var originalBehavior = WindowInsetsController.BEHAVIOR_DEFAULT
    private var unregisterBack: (() -> Unit)? = null
    private var status = SessionStatus("")
    private var menu = false
    private var stopping = false
    private val overlay = FrameLayout(context)
    private val card = LinearLayout(context)
    private val title = label(22f, Color.WHITE)
    private val detail = label(15f, 0xffc5cbd6.toInt())
    private val hint = label(14f, 0xffa9b4c6.toInt())
    private val elapsed = Chronometer(context).apply {
        textSize = 14f
        setTextColor(0xffa9b4c6.toInt())
        visibility = GONE
    }
    private val spinner = ProgressBar(context)
    private val actions = LinearLayout(context)
    private val home = action("主屏幕") { sendKey("h") }
    private val lock = action("锁屏") { sendKey("l") }
    private val pause = action("暂停") {
        paused = !paused
        setPaused(paused)
        menu = paused
        render()
    }
    private val exit = action("保存并退出") {
        stopping = true
        render()
        stop()
    }
    private val dismiss = action("返回 iOS") { back() }
    var paused = false
        private set
    private val ready get() = status.phase == SessionPhase.READY || status.phase == SessionPhase.SAVE_FAILED
    val interactive get() = visibility == VISIBLE && ready && !menu && !paused && !stopping

    init {
        visibility = GONE
        setBackgroundColor(Color.BLACK)
        addView(screen, LayoutParams(-1, -1))
        addView(overlay, LayoutParams(-1, -1))
        overlay.setBackgroundColor(0x90000000.toInt())
        overlay.setOnClickListener { if (menu) back() }
        overlay.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsetsIgnoringVisibility(bars or WindowInsets.Type.displayCutout())
            view.setPadding(safe.left + dp(16), safe.top + dp(16), safe.right + dp(16), safe.bottom + dp(16))
            insets
        }
        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.background = surface(0xff191e28.toInt(), 26)
        card.setPadding(dp(20), dp(22), dp(20), dp(20))
        val scroll = ScrollView(context).apply { addView(card) }
        overlay.addView(scroll, LayoutParams(-1, -2, Gravity.BOTTOM))
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(spinner, dp(24), dp(24))
        card.addView(header)
        card.addView(detail, row(6))
        card.addView(elapsed, row(10))
        card.addView(hint, row(10))
        card.addView(actions, row(20))
        for (key in listOf(home, lock, pause)) {
            actions.addView(key, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (key != home) marginStart = dp(8)
            })
        }
        exit.setTextColor(0xffffb5af.toInt())
        card.addView(exit, row(10))
        dismiss.background = keySurface(0xffbad8ff.toInt())
        dismiss.setTextColor(0xff102039.toInt())
        card.addView(dismiss, row(10))
        screen.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) {
                release()
                updateEdge()
            }
        }
    }

    private fun dp(size: Int) = (size * resources.displayMetrics.density + 0.5f).toInt()

    private fun row(gap: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) }

    private fun surface(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(size: Float, color: Int) = TextView(context).apply {
        textSize = size
        setTextColor(color)
    }

    private fun keySurface(color: Int) =
        RippleDrawable(ColorStateList.valueOf(0x44ffffff), surface(color, 15), null)

    private fun action(label: String, click: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        minWidth = 0
        minHeight = dp(50)
        background = keySurface(0xff303846.toInt())
        setPadding(dp(4), dp(8), dp(4), dp(8))
        setTextColor(Color.WHITE)
        setOnClickListener { click() }
    }

    fun enter(cpu: GuestCpu = GuestCpu.KVM) {
        setup.visibility = GONE
        visibility = VISIBLE
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        originalBehavior = window.insetsController?.systemBarsBehavior ?: WindowInsetsController.BEHAVIOR_DEFAULT
        hideBars()
        if (Build.VERSION.SDK_INT >= 33) {
            val dispatcher = activity.onBackInvokedDispatcher
            val callback = OnBackInvokedCallback { back() }
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            unregisterBack = { dispatcher.unregisterOnBackInvokedCallback(callback) }
        }
        if (cpu.emulated) {
            elapsed.format = "${cpu.label} 模拟启动 · 已等待 %s"
            elapsed.base = SystemClock.elapsedRealtime()
            elapsed.visibility = VISIBLE
            elapsed.start()
        }
        update(SessionStatus("正在启动 iOS…"))
    }

    fun hideBars() {
        if (visibility != VISIBLE) return
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(bars)
        }
    }

    fun leave() {
        if (visibility != VISIBLE) return
        release()
        unregisterBack?.invoke()
        unregisterBack = null
        menu = false
        stopping = false
        paused = false
        visibility = GONE
        hideElapsed()
        keepScreenOn = false
        updateEdge()
        setup.visibility = VISIBLE
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = originalCutout }
        window.setDecorFitsSystemWindows(true)
        window.insetsController?.apply {
            systemBarsBehavior = originalBehavior
            show(bars)
        }
    }

    private fun hideElapsed() {
        elapsed.stop()
        elapsed.visibility = GONE
    }

    fun update(next: SessionStatus) {
        status = next
        if (next.phase == SessionPhase.SAVE_FAILED) {
            stopping = false
            menu = true
        }
        render()
    }

    fun back() {
        if (!ready || stopping || paused) return
        menu = !menu
        render()
    }

    fun volume(event: KeyEvent): Boolean {
        if (!interactive) return false
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> "up"
            KeyEvent.KEYCODE_VOLUME_DOWN -> "down"
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) button(key)
        return true
    }

    private fun sendKey(code: String) {
        button(code)
        back()
    }

    private fun updateEdge() {
        val height = minOf(dp(200), screen.height)
        val top = (screen.height - height) / 2
        screen.systemGestureExclusionRects = if (interactive && height > 0)
            listOf(Rect(0, top, dp(24), top + height)) else emptyList()
    }

    private fun render() {
        if (stopping || status.phase != SessionPhase.STARTING) hideElapsed()
        keepScreenOn = !paused || stopping
        updateEdge()
        overlay.visibility = if (interactive) GONE else VISIBLE
        screen.importantForAccessibility = if (interactive) IMPORTANT_FOR_ACCESSIBILITY_AUTO else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (interactive) return
        release()
        val controls = ready && !stopping
        title.text = when {
            status.phase == SessionPhase.PANIC -> "iOS 已中断"
            stopping || status.phase == SessionPhase.SAVING -> "正在退出"
            !ready -> "启动 iOS"
            paused -> "iOS 已暂停"
            else -> "会话控制"
        }
        detail.text = if (stopping && status.phase != SessionPhase.SAVING && status.phase != SessionPhase.PANIC)
            "正在处理退出请求…" else status.text
        hint.text = "按 Android 返回键或轻点黑边可打开此面板。从左侧边缘中段右滑可在 iOS 内返回。"
        hint.visibility = if (controls || (!stopping && status.phase == SessionPhase.STARTING && elapsed.visibility == GONE)) VISIBLE else GONE
        spinner.visibility = if (controls) GONE else VISIBLE
        actions.visibility = if (controls) VISIBLE else GONE
        home.visibility = if (paused) GONE else VISIBLE
        lock.visibility = home.visibility
        pause.text = if (paused) "继续 iOS" else "暂停"
        dismiss.visibility = if (controls && !paused) VISIBLE else GONE
        exit.visibility = if (controls || (!stopping && status.phase == SessionPhase.STARTING)) VISIBLE else GONE
        exit.text = when {
            !ready -> "取消启动"
            status.phase == SessionPhase.SAVE_FAILED -> "重试保存并退出"
            else -> "保存并退出"
        }
    }
}
