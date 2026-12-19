package com.hakios.vm

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import java.security.MessageDigest

internal object AppShortcut {
    private const val PREFIX = "ios-"
    private val valid = Regex("ios-[0-9a-f]{64}")

    fun isUserspace(id: String) = id.matches(Regex("uikit-[0-9a-f]{64}"))

    fun key(app: WindowApp): String {
        val bytes = "${app.bundle}\u0000${requireNotNull(app.digest)}".toByteArray()
        return "uikit-" + MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    }

    fun key(app: SavedApp): String {
        val bytes = "${app.image}\u0000${app.info.id}".toByteArray()
        return PREFIX + MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    }

    fun resolve(id: String, inventory: AppInventory): SavedApp {
        require(valid.matches(id)) { "快捷方式无效，请重新添加。" }
        val app = checkNotNull(inventory.apps.singleOrNull { key(it) == id }) {
            "当前镜像中找不到原应用，请检查是否已更换系统镜像或卸载应用。"
        }
        check(app.image == inventory.image && !app.info.id.startsWith("com.apple.", true) &&
            inventory.find(app.info.id) == app && app.generation > 0) { "快捷方式无法确认目标应用。" }
        return app
    }

    internal fun iconBitmap(app: SavedApp, size: Int, artwork: Bitmap?) =
        iconBitmap(app.info.id, app.info.name, size, artwork)

    private fun iconBitmap(bundle: String, title: String, size: Int, artwork: Bitmap?): Bitmap {
        val side = size.coerceIn(108, 432)
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val span = side.toFloat()
        val hue = Math.floorMod(bundle.hashCode(), 360).toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, span, span,
            Color.HSVToColor(floatArrayOf(hue, 0.66f, 0.84f)),
            Color.HSVToColor(floatArrayOf((hue + 38) % 360, 0.85f, 0.42f)), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, span, span, paint)
        if (artwork != null) {
            val scale = span * 2f / (3f * artwork.width)
            val transform = Matrix().apply {
                setScale(scale, scale)
                postTranslate(span / 6, span / 6)
            }
            paint.shader = BitmapShader(artwork, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(transform)
            }
            paint.isFilterBitmap = true
            canvas.drawRect(0f, 0f, span, span, paint)
            return bitmap
        }
        paint.shader = null
        paint.color = Color.WHITE
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = span * 0.48f
        val mark = title.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() ?: 'H'
        canvas.drawText(mark.toString(), span / 2, (span - paint.ascent() - paint.descent()) / 2, paint)
        return bitmap
    }

    fun describe(context: Context, app: SavedApp, size: Int, artwork: Bitmap? = null): ShortcutInfo {
        val label = app.info.name.trim().ifEmpty { app.info.id }
        return describe(context, key(app), label, "在 iOS 中打开「$label」", iconBitmap(app, size, artwork))
    }

    private fun describe(context: Context, id: String, label: String, description: String, icon: Bitmap) =
        ShortcutInfo.Builder(context, id)
            .setActivity(ComponentName(context, MainActivity::class.java))
            .setShortLabel(label)
            .setLongLabel(description)
            .setIcon(Icon.createWithAdaptiveBitmap(icon))
            .setIntent(Intent(context, AppShortcutActivity::class.java)
                .setAction(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_SHORTCUT_ID, id))
            .build()

    fun pin(activity: Activity, app: SavedApp, artwork: Bitmap?) =
        pin(activity, app.info.name) { size -> describe(activity, app, size, artwork) }

    fun pin(activity: Activity, app: WindowApp, artwork: Bitmap?) = pin(activity, app.title) { size ->
        val icon = iconBitmap(app.bundle, app.title, size, artwork)
        describe(activity, key(app), app.title, "无 KVM · 打开「${app.title}」", icon)
    }

    private fun pin(activity: Activity, title: String, build: (Int) -> ShortcutInfo): String {
        val manager = activity.getSystemService(ShortcutManager::class.java)
        check(manager?.isRequestPinShortcutSupported == true) { "当前桌面不支持添加快捷方式。" }
        val info = build(manager.iconMaxWidth)
        if (manager.pinnedShortcuts.any { it.id == info.id }) {
            check(manager.updateShortcuts(listOf(info))) { "快捷方式更新过于频繁，请稍后再试。" }
            return "「$title」已添加到桌面，已更新快捷方式。"
        }
        check(manager.requestPinShortcut(info, null)) { "桌面未接受请求，请稍后再试。" }
        return "请在 Android 桌面确认添加「$title」。"
    }

    private var pending: String? = null
    private var expires = 0L

    fun enqueue(id: String) {
        require(valid.matches(id) || isUserspace(id))
        pending = id
        expires = SystemClock.elapsedRealtime() + 10000
    }

    fun peek() = pending?.takeIf { SystemClock.elapsedRealtime() <= expires }

    fun take() = peek().also { pending = null }
}

class AppShortcutActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        try {
            if (state != null || intent.action != Intent.ACTION_VIEW) return
            val id = intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID) ?: return
            val manager = getSystemService(ShortcutManager::class.java)
            check(manager.pinnedShortcuts.any { it.id == id && it.isEnabled })
            val home = ComponentName(this, MainActivity::class.java)
            val task = getSystemService(ActivityManager::class.java).appTasks.firstOrNull {
                it.taskInfo.baseActivity == home
            }
            if (task == null) {
                AppShortcut.enqueue(id)
                startActivity(Intent.makeMainActivity(home).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                val top = task.taskInfo.topActivity
                if (top == home || top == ComponentName(this, IpaActivity::class.java)) {
                    AppShortcut.enqueue(id)
                } else {
                    Toast.makeText(this, "请先完成当前操作，再点击桌面快捷方式。", Toast.LENGTH_LONG).show()
                }
                task.moveToFront()
            }
        } catch (_: RuntimeException) {
            AppShortcut.take()
            Toast.makeText(this, "快捷方式不可用，请从应用列表重新添加。", Toast.LENGTH_LONG).show()
        } finally {
            finish()
        }
    }
}
