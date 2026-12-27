package com.hakios.vm

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

internal class SetupView(private val activity: Activity) : ScrollView(activity) {
    private val primary = 0xffb8d6ff.toInt()
    private val muted = 0xffaebbd0.toInt()
    private val green = 0xff88e1c2.toInt()
    private val amber = 0xffffcc8a.toInt()
    private val panel = 0xff191f2b.toInt()
    private val column = vertical()
    private val steps = LinearLayout(context)
    private val title = label(26f, Color.WHITE, true)
    private val guide = label(15f, muted)
    private val file = label(16f, Color.WHITE, true)
    private val details = label(14f, muted)
    private val meter = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    private val progress = label(14f, primary)
    private val notice = label(14f, amber)
    private val device = vertical()
    private val virtualization = field("硬件虚拟化")
    private val graphics = field("图形输出")
    private val storage = field("可用空间")
    private val controls = vertical()
    private val advanced = action("高级选项  ﹀")
    val choose = action("选择镜像文件", true)
    val install = action("确认安装", true)
    val start = action(context.getString(R.string.start_ios), true)
    val apps = action("管理 IPA 应用包")
    val cancelIpa = action("取消传入")
    val secondary = action("更换镜像")
    val cancel = action("取消安装")
    val test = action(context.getString(R.string.xnu_self_test))
    val compatibility = action("兼容性自检")
    val userspace = action("无 KVM · 运行应用（实验）")
    private val desktop = action("无 KVM · 启动 iOS 桌面（实验）")
    val metal = action("Metal → Vulkan 宿主自检").apply { if (!BuildConfig.METAL_HOST) visibility = GONE }
    val metalBoard = action("使用 Metal 启动 iOS（实验）").apply { if (!BuildConfig.METAL_BOARD) visibility = GONE }
    val guestMetal = action("iOS Metal 计算与显示自检").apply { if (!BuildConfig.METAL_GUEST) visibility = GONE }
    private val metalPreview = ImageView(context).apply {
        contentDescription = "iOS Metal 双图层合成结果"
        visibility = GONE
    }
    val avf = action(context.getString(R.string.avf_probe))
    val forceSoftware = CheckBox(context).apply {
        text = "使用软件渲染（较慢）"
        setTextColor(Color.WHITE)
        buttonTintList = ColorStateList.valueOf(primary)
    }
    val message = label(14f, muted).apply { setTextIsSelectable(true) }

    init {
        setBackgroundColor(0xff0d111a.toInt())
        isFillViewport = true
        addView(column)
        column.setPadding(dp(22), dp(22), dp(22), dp(28))
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(object : View(context) {
            private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
            private val layer = Path().apply {
                moveTo(21f, 2f)
                lineTo(41f, 12f)
                lineTo(21f, 22f)
                lineTo(1f, 12f)
                close()
            }
            override fun onDraw(canvas: Canvas) {
                canvas.scale(width / 42f, height / 42f)
                for (i in 2 downTo 0) {
                    canvas.save()
                    canvas.translate(0f, i * 9f)
                    ink.color = when (i) {
                        2 -> 0xff3863bf.toInt()
                        1 -> 0xff74aaff.toInt()
                        else -> 0xffc1e2ff.toInt()
                    }
                    canvas.drawPath(layer, ink)
                    canvas.restore()
                }
            }
        }, dp(42), dp(42))
        val brand = vertical().apply {
            addView(label(21f, Color.WHITE, true).apply { text = "HakiOS" })
            addView(label(13f, muted).apply { text = "iOS 16.5  ·  iPhone X" })
        }
        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        header.addView(action("帮助").apply {
            setOnClickListener {
                AlertDialog.Builder(activity).setTitle("准备系统镜像")
                    .setMessage("在电脑上按项目说明运行 make fetch 和 make images，将 userland/system.apfs 传到手机。也可以用 GZIP 压缩，或制作仅含 system.apfs 的 ZIP。\n\n应用会在手机上解压并校验镜像。原始 IPSW 和 DMG 不能直接安装。IPA 请从「管理 IPA 应用包」导入。请使用你有权使用的文件。\n\n安装后优先使用 KVM。没有 KVM 时，支持 TCG 的运行时提供模拟启动，速度较慢。")
                    .setPositiveButton("知道了", null).show()
            }
        })
        column.addView(header)
        for (text in listOf("选择镜像", "确认安装", "完成")) {
            steps.addView(label(13f, muted, true).apply {
                this.text = text
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        steps.background = shape(panel, 14)
        steps.setPadding(dp(4), dp(4), dp(4), dp(4))
        column.addView(steps, row(28))
        column.addView(title, row(26))
        column.addView(guide, row(8))
        file.ellipsize = TextUtils.TruncateAt.MIDDLE
        file.maxLines = 1
        column.addView(file, row(16))
        column.addView(details, row(4))
        meter.max = 1000
        meter.progressTintList = ColorStateList.valueOf(primary)
        column.addView(meter, row(14))
        column.addView(progress, row(6))
        desktop.setOnClickListener {
            val intent = desktopIntent()
            if (intent == null || runCatching { activity.startActivity(intent) }.isFailure) {
                status("无法打开 HakiOS Desktop，请检查应用是否已启用且与主程序签名一致。", true)
            }
        }
        for (button in listOf(choose, install, start, desktop, userspace, secondary, cancel, apps, cancelIpa)) column.addView(button, row(12))
        column.addView(notice, row(12))
        column.addView(message, row(12))
        column.addView(metalPreview, row(12).apply { height = dp(180) })
        column.addView(label(14f, muted, true).apply { text = "设备检查" }, row(26))
        device.background = shape(panel, 18)
        device.setPadding(dp(16), dp(6), dp(16), dp(6))
        column.addView(device, row(10))
        column.addView(advanced, row(12))
        advanced.setOnClickListener {
            controls.visibility = if (controls.visibility == VISIBLE) GONE else VISIBLE
            advanced.text = if (controls.visibility == VISIBLE) "收起高级选项" else "高级选项  ﹀"
            if (controls.visibility == VISIBLE) post { fullScroll(FOCUS_DOWN) }
        }
        controls.visibility = GONE
        for (view in listOf(forceSoftware, compatibility, metalBoard, metal, guestMetal, test, avf)) controls.addView(view, row(8))
        column.addView(controls)
        message.visibility = GONE
    }

    private fun vertical() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(n: Int) = (resources.displayMetrics.density * n + .5f).toInt()
    private fun row(gap: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) }
    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        setTextColor(color)
        textSize = size
        setLineSpacing(0f, 1.12f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun field(name: String): TextView {
        val line = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
        }
        line.addView(label(14f, muted).apply { text = name }, LinearLayout.LayoutParams(0, -2, 1f))
        val value = label(14f, Color.WHITE, true).apply { gravity = Gravity.END }
        line.addView(value, LinearLayout.LayoutParams(0, -2, 1f))
        device.addView(line)
        return value
    }

    private fun action(name: String, prominent: Boolean = false) = Button(context).apply {
        text = name
        textSize = if (prominent) 16f else 14f
        minWidth = 0
        minHeight = dp(if (prominent) 54 else 48)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        isAllCaps = false
        setTextColor(if (prominent) 0xff0d2443.toInt() else primary)
        background = RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape(if (prominent) primary else panel, 15), null)
    }

    fun status(text: String, error: Boolean = false, preview: Bitmap? = null) {
        metalPreview.setImageBitmap(preview)
        metalPreview.visibility = if (preview == null) GONE else VISIBLE
        message.text = text
        message.setTextColor(if (error) amber else muted)
        message.visibility = if (text.isBlank()) GONE else VISIBLE
        if (preview == null) scrollTo(0, 0) else post {
            val top = if (notice.visibility == VISIBLE) notice.top else message.top
            smoothScrollTo(0, top - dp(8))
        }
    }

    private fun desktopIntent(): Intent? {
        val target = "com.hakios.desktop"
        val pm = activity.packageManager
        if (pm.checkSignatures(activity.packageName, target) != PackageManager.SIGNATURE_MATCH) return null
        return pm.getLaunchIntentForPackage(target)
    }

    fun update(state: LaunchReadiness?, idle: Boolean, checking: Boolean, selection: ImageInfo?,
               filename: String?, busy: Boolean, cancelling: Boolean, ipa: AppAction? = null) {
        val hasImage = state?.imageBytes != null
        val ready = hasImage && selection == null && !busy
        val reviewing = selection != null && !busy
        val enough = selection == null || selection.bytes <= (state?.freeBytes ?: 0)
        val stage = if (ready) 2 else if (selection != null) 1 else 0
        for (index in 0..2) {
            val item = steps.getChildAt(index) as TextView
            item.background = if (index == stage) shape(0xff304565.toInt(), 11) else null
            item.setTextColor(when {
                index == stage -> Color.WHITE
                index < stage -> green
                else -> muted
            })
            item.isSelected = index == stage
        }
        title.text = when {
            cancelling -> "正在取消"
            busy && selection == null -> "正在检查镜像"
            busy -> "正在安装"
            reviewing -> if (hasImage) "替换系统镜像" else "确认系统镜像"
            ready -> "系统已安装"
            checking -> "正在检查设备"
            else -> "安装 iOS"
        }
        guide.text = when {
            cancelling -> "正在清理临时文件。"
            busy -> "请保持应用运行，完成后会自动校验。"
            reviewing && hasImage -> "安装成功后会替换当前镜像。原有用户数据盘将保留，重新安装相同镜像即可继续使用。"
            reviewing -> "安装到应用的私有存储，源文件将保留。"
            ready -> "system.apfs  ·  ${size(checkNotNull(state?.imageBytes))}"
            else -> "选择 HakiOS 构建的 system.apfs，或它的 ZIP、GZIP 压缩包。"
        }
        file.visibility = if (filename != null) VISIBLE else GONE
        file.text = filename
        details.visibility = if (selection != null) VISIBLE else GONE
        details.text = selection?.let { "${it.format}  ·  安装需要 ${size(it.bytes)}" }
        meter.visibility = if (busy) VISIBLE else GONE
        meter.isIndeterminate = selection == null || cancelling
        progress.visibility = if (busy && selection != null && !cancelling) VISIBLE else GONE
        choose.visibility = if (!ready && selection == null && !busy) VISIBLE else GONE
        choose.isEnabled = idle && state != null && (state.runtimeAvailable || BuildConfig.USERSPACE)
        install.visibility = if (reviewing) VISIBLE else GONE
        install.isEnabled = idle && enough
        install.text = if (hasImage) "确认替换" else "开始安装"
        userspace.visibility = if (BuildConfig.USERSPACE && ready) VISIBLE else GONE
        userspace.isEnabled = idle && ready
        desktop.visibility = if (!busy && !reviewing && desktopIntent() != null) VISIBLE else GONE
        desktop.isEnabled = idle
        start.visibility = if (ready && (!BuildConfig.USERSPACE || state?.runtimeAvailable == true)) VISIBLE else GONE
        val tcg = state?.useTcg == true
        val metalApp = ready && state?.iosIssue == null && ipa?.opensMetalApp == true
        start.text = if (tcg) "模拟启动 iOS · TCG" else context.getString(R.string.start_ios)
        start.isEnabled = ready && idle && state != null && state.iosIssue == null
        secondary.visibility = if (ready || reviewing) VISIBLE else GONE
        secondary.isEnabled = idle
        secondary.text = if (ready) "更换镜像" else "返回"
        cancel.visibility = if (busy) VISIBLE else GONE
        cancel.isEnabled = !cancelling
        apps.visibility = if (busy || reviewing) GONE else VISIBLE
        apps.isEnabled = idle
        cancelIpa.visibility = if (ready && ipa != null) VISIBLE else GONE
        cancelIpa.isEnabled = idle
        if (ipa != null) cancelIpa.text = when (ipa) {
            is InstallBatch -> {
                val next = ipa.openTarget?.let { "，完成后打开 ${it.id}" }.orEmpty()
                "待批量安装 · ${ipa.items.size} 个应用$next\n点此取消整批"
            }
            is SavedAppAction -> "待${ipa.operation.label} · ${ipa.id}\n点此取消${ipa.operation.label}"
            is IpaSelection -> {
                val verb = if (ipa.install) ipa.plan?.kind?.label ?: "安装" else "传入"
                val action = if (ipa.openAfterInstall) "${verb}并打开" else verb
                "待$action · ${ipa.id}\n点此取消$action"
            }
        }
        notice.text = when {
            !enough -> "存储空间不足，请释放空间后重试。"
            state == null && !checking -> "未能检查设备，请在高级选项中重新自检。"
            metalApp && ipa?.metalSuggested == true -> if (BuildConfig.METAL_BOARD)
                "应用包含 Metal 着色器或框架依赖，建议选择「Metal 启动」。"
                else "应用可能使用 Metal。当前版本仅支持普通启动，部分画面可能无法显示。"
            metalApp -> if (BuildConfig.METAL_BOARD)
                "待打开的应用需要 Metal。启动时请选择「Metal 启动」。"
                else "待打开的应用需要 Metal。当前版本不含 Metal 启动镜像，可能无法正常显示。"
            desktop.visibility == VISIBLE && state?.kvmIssue != null ->
                if (ready && BuildConfig.USERSPACE) "桌面组件单独管理系统和数据。运行已登记的开发应用，请选择「无 KVM · 运行应用（实验）」。"
                else "桌面组件可以独立打开。此处选择的系统镜像仅供主程序使用。"
            tcg && ready -> "当前无法使用 KVM。TCG 通过软件模拟 CPU，启动可能需要数分钟，运行时耗电较高。"
            tcg -> "安装后可使用 TCG 模拟启动 iOS，速度较慢。"
            BuildConfig.USERSPACE && state != null && (!state.runtimeAvailable || state.kvmIssue != null) ->
                if (ready) "可运行内置示例和已登记的开发应用。桌面实验需要另装 HakiOS Desktop。"
                else "请选择与此版本配套的 system.apfs。安装后可在无 KVM 模式下运行 UIKit 应用。"
            state?.runtimeAvailable == false -> state.xnuIssue
            state?.kvmIssue != null -> if (ready) "启动 iOS 需要 KVM。请在高级选项中查看自检结果。"
                else "这台设备暂时无法使用 KVM，可以安装镜像，但无法启动 iOS。"
            state != null && state.renderMode(false) == RenderMode.SOFTWARE -> "图形自检未找到可用的硬件加速，将使用软件渲染。"
            else -> null
        }
        notice.visibility = if (notice.text.isNullOrBlank() || busy) GONE else VISIBLE
        virtualization.text = when {
            state == null -> "—"
            state.kvmIssue == null -> "KVM 可用"
            tcg -> "无 KVM · 可用 TCG"
            else -> "KVM 不可用"
        }
        virtualization.setTextColor(if (state == null) muted else if (state.kvmIssue == null) green else amber)
        graphics.text = if ((tcg || metalApp) && BuildConfig.METAL_BOARD) "启动时选择" else state?.renderMode(forceSoftware.isChecked)?.label ?: "—"
        storage.text = state?.let { size(it.freeBytes) } ?: "—"
        forceSoftware.visibility = if (state?.renderMode(false) == RenderMode.GPU) VISIBLE else GONE
        forceSoftware.isEnabled = idle
        test.isEnabled = idle && state != null && state.xnuIssue == null && !reviewing
        compatibility.isEnabled = idle
        metalBoard.visibility = if (BuildConfig.METAL_BOARD && !tcg) VISIBLE else GONE
        metalBoard.isEnabled = BuildConfig.METAL_BOARD && !tcg && start.isEnabled
        metal.isEnabled = idle && !reviewing
        guestMetal.isEnabled = idle && ready && state?.runtimeAvailable == true
        avf.isEnabled = idle && state != null && state.avfIssue == null && !reviewing
        for (button in listOf(choose, install, start, desktop, userspace, secondary, cancel, apps, compatibility, metalBoard, metal, guestMetal, test, avf)) {
            button.alpha = if (button.isEnabled) 1f else .48f
        }
    }

    fun report(value: InstallProgress) {
        val fraction = value.copied.toDouble() / value.total
        val fractionTotal = (if (value.verifying) 0.5 else 0.0) + fraction * 0.5
        meter.progress = (fractionTotal * meter.max).toInt()
        val stage = if (value.verifying) "校验 SHA-256" else "写入镜像"
        progress.text = "总进度 ${(fractionTotal * 100).toInt()}%  ·  $stage\n${size(value.copied)} / ${size(value.total)}"
    }

    private fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
}
