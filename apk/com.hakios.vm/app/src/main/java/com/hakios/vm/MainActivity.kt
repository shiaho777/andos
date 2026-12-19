package com.hakios.vm

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.provider.Settings
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import java.io.FileNotFoundException
import java.io.IOException
import java.util.zip.ZipException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal fun Activity.showBootChoice(tcg: Boolean, normal: RenderMode, metalApp: String?, shortcut: IpaInfo? = null,
                                     suggested: Boolean = false, launch: (RenderMode, GuestCpu) -> Unit): AlertDialog {
    val metal = BuildConfig.METAL_BOARD
    val cpu = if (tcg) GuestCpu.TCG else GuestCpu.KVM
    val widgets = if (tcg && metal) CheckBox(this).apply {
        id = android.R.id.checkbox
        text = "仅本次 Metal 启动使用慢速时钟"
    } else null
    val details = buildString {
        if (shortcut != null) {
            append("${shortcut.id} · ${shortcut.versionText}\n桌面就绪后将请求打开该应用。\n\n")
        }
        if (metalApp != null) {
            append(if (suggested) "$metalApp 包含 Metal 着色器或链接了 Metal 框架。" else "$metalApp 需要 Metal。")
            append(if (metal) "建议选择「Metal 启动」。" else "当前版本不含 Metal 启动镜像，建议换用支持 Metal 的版本。")
            append("使用${normal.label}可能出现黑屏或闪退。\n\n")
        }
        if (tcg) append("TCG 会模拟 CPU 来运行完整 iOS。启动可能需要数分钟，操作会有延迟，耗电和发热也会增加。\n\n")
        if (metal) {
            append("Metal 需要兼容的 Vulkan 设备和系统镜像。建议先运行高级选项里的 Metal 自检。")
            if (tcg) append("若天气和日历一直空白，可试用慢速时钟。iOS 计时和动画会降至 1/3 速，时间可能不准。")
            append("\n\n")
        } else if (metalApp == null) append("此版本使用软件渲染。\n\n")
        if (shortcut != null) append("将使用当前镜像的 iOS 数据盘。退出时请选择「保存并退出」。")
        else append("本次将沿用当前镜像的 iOS 数据盘和待办应用操作。退出时请选择「保存并退出」。")
    }
    val ordinary = if (normal == RenderMode.SOFTWARE) "软件启动" else "普通启动"
    fun startMetal() = launch(RenderMode.METAL, if (widgets?.isChecked == true) GuestCpu.TCG_WIDGETS else cpu)
    return AlertDialog.Builder(this)
        .setTitle(when {
            shortcut != null -> "启动 iOS 并打开「${shortcut.name}」？"
            metalApp != null -> if (suggested) "建议使用 Metal" else "应用需要 Metal"
            else -> "使用 TCG 模拟启动 iOS？"
        })
        .setMessage(details)
        .apply {
            if (widgets != null) setView(widgets)
            if (metal && metalApp != null) {
                setPositiveButton("Metal 启动") { _, _ -> startMetal() }
                setNeutralButton(ordinary) { _, _ -> launch(normal, cpu) }
            } else {
                setPositiveButton(if (metalApp == null) ordinary else "仍然启动") { _, _ -> launch(normal, cpu) }
                if (metal) setNeutralButton("Metal 启动") { _, _ -> startMetal() }
            }
        }
        .setNegativeButton("取消", null)
        .show()
}

internal fun Activity.showMetalRecovery(loss: MetalSessionLost, normal: RenderMode, restart: (RenderMode) -> Unit): AlertDialog {
    require(normal != RenderMode.METAL)
    val software = if (normal == RenderMode.GPU) CheckBox(this).apply {
        id = android.R.id.checkbox
        text = "仅本次普通启动使用软件渲染"
    } else null
    return AlertDialog.Builder(this)
        .setTitle("Metal 连接中断")
        .setMessage("${loss.message}\n\niOS 已停止。重新启动将使用原数据盘中最近一次有效的存档。未保存的更改可能丢失，应用操作不会自动重试。")
        .apply { if (software != null) setView(software) }
        .setPositiveButton("重试 Metal") { _, _ -> restart(RenderMode.METAL) }
        .setNeutralButton(if (software == null) "软件启动" else "普通启动") { _, _ ->
            restart(if (software?.isChecked == true) RenderMode.SOFTWARE else normal)
        }
        .setNegativeButton("取消", null)
        .show()
}

class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var launcher: QemuLauncher
    private lateinit var setup: SetupView
    private data class Selection(val uri: Uri, val name: String, val info: ImageInfo)
    private var selection: Selection? = null
    private var request: InstallRequest? = null
    private var unregisterBack: (() -> Unit)? = null
    private lateinit var display: ImageView
    private lateinit var screen: FrameLayout
    private var panelDisplay: PanelScanout? = null
    private var started = false
    private var gpuDisplay: GpuScanoutView? = null
    internal lateinit var guest: GuestSession
        private set
    internal lateinit var input: GuestInput
        private set
    private var running = false
    private var showingIos = false
    private val importing get() = request != null
    private var checking = false
    private var userspaceScan: InstallRequest? = null
    private var userspacePanel: WindowPanel? = null
    private var bootDialog: AlertDialog? = null
    private var readiness: LaunchReadiness? = null
    private val pendingFrame = AtomicReference<Bitmap?>()
    private val frameScheduled = AtomicBoolean(false)
    private val renderFrame = Runnable {
        frameScheduled.set(false)
        pendingFrame.getAndSet(null)?.let { if (!isDestroyed && running && panelDisplay == null) display.setImageBitmap(it) }
    }
    private val imageRequest = 101
    private val ipaRequest = 102
    private var ipaToSend: AppAction? = null
    private var launchOnReturn: AppAction? = null
    private var shortcutCheck: InstallRequest? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launcher = QemuLauncher(applicationContext) {
            runOnUiThread {
                val tap = input.lastGuestTap
                input.lastGuestTap = -1
                if (tap >= 0 && SystemClock.uptimeMillis() - tap in 0..3000 &&
                    guest.interactive && !isFinishing && !isDestroyed && hasWindowFocus()) {
                    if (!openAndroidWifiSettings(this)) {
                        Toast.makeText(this, "无法打开 Android Wi-Fi 设置", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        setup = SetupView(this)
        display = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        screen = FrameLayout(this).apply {
            addView(this@MainActivity.display, FrameLayout.LayoutParams(-1, -1))
        }
        input = GuestInput(screen, display, launcher::touch) { guest.back() }
        guest = GuestSession(this, setup, screen, input::release, launcher::button,
            { paused ->
                if (paused) panelDisplay?.pause() else if (started) panelDisplay?.resume()
                launcher.setPaused(paused)
            }, launcher::stopAndSave)
        setContentView(FrameLayout(this).apply {
            addView(setup)
            addView(guest)
        })
        updateControls()

        setup.choose.setOnClickListener { chooseImage() }
        setup.apps.setOnClickListener {
            startActivityForResult(Intent(this, IpaActivity::class.java)
                .putExtra("hasSystem", readiness?.imageBytes != null), ipaRequest)
        }
        setup.cancelIpa.setOnClickListener {
            ipaToSend = null
            launchOnReturn = null
            setup.status("已取消本次操作。")
            updateControls()
        }
        setup.secondary.setOnClickListener { if (selection != null) cancelInstall() else chooseImage() }
        setup.install.setOnClickListener { selection?.let { install(it) } }
        setup.cancel.setOnClickListener { cancelCurrent() }
        setup.forceSoftware.setOnCheckedChangeListener { _, _ -> updateControls() }
        setup.start.setOnClickListener { startIos() }
        setup.test.setOnClickListener { boot(false) }
        setup.compatibility.setOnClickListener { refreshReadiness(true) }
        setup.metalBoard.setOnClickListener { boot(true, mode = RenderMode.METAL) }
        setup.userspace.setOnClickListener { chooseUserspaceApp() }
        setup.metal.setOnClickListener { probeMetal(false) }
        setup.guestMetal.setOnClickListener { probeMetal(true) }
        setup.avf.setOnClickListener { probeAvf() }
        screen.setOnTouchListener { _, event -> if (guest.interactive) input.send(event) else true }
    }

    @Deprecated("Android 12 back dispatch")
    override fun onBackPressed() {
        when {
            guest.visibility == View.VISIBLE -> guest.back()
            selection != null || importing || userspacePanel != null || userspaceScan != null -> cancelCurrent()
            else -> super.onBackPressed()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::guest.isInitialized && guest.volume(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        started = true
        userspacePanel?.setBackground(false)
        if (!guest.paused) panelDisplay?.resume()
        gpuDisplay?.onResume()
        if (running && showingIos) launcher.setPaused(guest.paused)
    }

    override fun onResume() {
        super.onResume()
        val shortcut = AppShortcut.take()
        if (shortcut != null) openShortcut(shortcut)
        else if (!running && !importing) refreshReadiness()
    }

    private fun startIos() {
        val state = readiness ?: return
        if (!started || isDestroyed || isFinishing || !setup.start.isEnabled || bootDialog != null) return
        val pending = ipaToSend
        val metalApp = pending?.metalAppId
        if (!state.useTcg && metalApp == null) {
            boot(true)
            return
        }
        val normal = state.renderMode(setup.forceSoftware.isChecked)
        bootDialog = showBootChoice(state.useTcg, normal, metalApp, suggested = pending?.metalSuggested == true) { mode, cpu ->
            if (started && !isDestroyed && !isFinishing && !running && !importing && pending === ipaToSend) {
                boot(true, mode = mode, cpu = cpu)
            }
        }.apply { setOnDismissListener { bootDialog = null } }
    }

    private fun openShortcut(id: String) {
        val active = userspacePanel?.app
        if (active != null && !active.sample && AppShortcut.key(active) == id) return
        if (running || importing || checking || selection != null || bootDialog != null || ipaToSend != null) {
            val text = if (ipaToSend != null && !running) "已保留待办应用操作，请先完成或取消。" else "请先完成当前操作，再打开桌面快捷方式。"
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            if (!running && !importing && !checking) refreshReadiness()
            return
        }
        if (AppShortcut.isUserspace(id)) {
            chooseUserspaceApp(id)
            return
        }
        val request = InstallRequest()
        shortcutCheck = request
        checking = true
        setup.status("正在核对桌面快捷方式、系统镜像和最新存档…")
        updateControls()
        executor.execute {
            val result = runCatching {
                val state = launcher.readiness()
                check(state.iosIssue == null) { state.iosIssue.orEmpty() }
                request.checkActive()
                val app = AppShortcut.resolve(id, launcher.installedApps { request.cancelled })
                state to app
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                checking = false
                shortcutCheck = null
                if (request.cancelled || !started) {
                    setup.status("已取消打开快捷方式。")
                    refreshReadiness()
                    return@runOnUiThread
                }
                result.onSuccess { (state, app) ->
                    readiness = state
                    setup.status("")
                    updateControls()
                    val action = app.request(AppOperation.OPEN)
                    val normal = state.renderMode(setup.forceSoftware.isChecked)
                    bootDialog = showBootChoice(state.useTcg, normal, action.metalAppId, app.info, action.metalSuggested) { mode, cpu ->
                        if (started && !isDestroyed && !isFinishing && !running && !importing && ipaToSend == null) {
                            ipaToSend = action
                            boot(true, mode = mode, cpu = cpu)
                        }
                    }.apply { setOnDismissListener { bootDialog = null } }
                }.onFailure {
                    setup.status(it.message ?: "无法打开快捷方式，请重新选择应用。", true)
                    refreshReadiness()
                }
            }
        }
    }

    private fun refreshReadiness(showDetails: Boolean = false) {
        if (checking) return
        checking = true
        updateControls()
        executor.execute {
            val result = runCatching { launcher.readiness() }
            runOnUiThread {
                if (!isDestroyed) {
                    checking = false
                    readiness = result.getOrNull()
                    result.onSuccess {
                        if (showDetails) {
                            setup.status(launcher.compatibility(it))
                        }
                    }.onFailure {
                        Log.w("HakiOS", "Launch readiness check failed", it)
                        setup.status("兼容性自检失败 · ${it.message ?: it.javaClass.simpleName}", true)
                    }
                    updateControls()
                    val action = launchOnReturn
                    launchOnReturn = null
                    if (action != null && action === ipaToSend && started && !isFinishing) {
                        if (setup.start.isEnabled) startIos()
                        else readiness?.iosIssue?.let { setup.status("启动条件未满足，已保留应用操作。$it", true) }
                    }
                }
            }
        }
    }

    private fun updateControls() {
        val idle = !running && !importing && !checking
        setup.update(readiness, idle, checking, selection?.info, selection?.name, importing, request?.cancelled == true, ipaToSend)
        val launching = userspacePanel != null || userspaceScan != null
        setup.cancel.text = if (launching) "取消启动" else "取消安装"
        if (launching) {
            setup.cancel.visibility = View.VISIBLE
            setup.cancel.isEnabled = userspacePanel?.closed != true && userspaceScan?.cancelled != true
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (selection == null && !importing && !launching) {
                unregisterBack?.invoke()
                unregisterBack = null
            } else if (unregisterBack == null) {
                val callback = OnBackInvokedCallback { cancelCurrent() }
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                unregisterBack = { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback) }
            }
        }
    }

    private fun chooseImage() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), imageRequest)
        } catch (_: ActivityNotFoundException) {
            setup.status("没有找到系统文件选择器。", true)
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (result != RESULT_OK || importing || running) return
        if (code == ipaRequest) {
            launchOnReturn = null
            if (data?.hasExtra("batchCount") == true) {
                val batch = data.installBatch() ?: return
                ipaToSend = batch
                if (data.getBooleanExtra("startNow", false)) launchOnReturn = batch
                val open = batch.openTarget?.let { "全部安装后请求打开 ${it.id}。" }.orEmpty()
                setup.status("下次启动时将依次处理 ${batch.items.size} 个应用。${open}请保存并退出。")
                updateControls()
                return
            }
            val id = data?.getStringExtra("ipaId") ?: return
            val requiresMetal = data.getBooleanExtra("requiresMetal", false)
            val prefersMetal = data.getBooleanExtra("prefersMetal", false)
            val container = data.getStringExtra("appContainer")
            if (container != null) {
                val operation = AppOperation.entries.singleOrNull { it.name == data.getStringExtra("appOperation") } ?: return
                ipaToSend = SavedAppAction(id, data.getStringExtra("appImage") ?: return,
                    data.getLongExtra("appGeneration", -1L), container, operation, requiresMetal, prefersMetal)
                if (operation == AppOperation.OPEN && data.getBooleanExtra("startNow", false)) launchOnReturn = ipaToSend
                setup.status(if (operation == AppOperation.OPEN) "下次启动 iOS 后会自动请求打开该应用。"
                    else "下次启动时会卸载该应用及其数据。卸载后请保存并退出。")
                updateControls()
                return
            }
            val digest = data.getStringExtra("ipaDigest") ?: return
            if (BuildConfig.USERSPACE && data.getBooleanExtra("userspace", false)) {
                val app = WindowCatalog.load(this).singleOrNull { it.bundle == id } ?: return
                runUserspace(app, IpaSelection(id, digest))
                return
            }
            val bytes = data.getLongExtra("installBytes", 0L).takeIf { it > 0 }
            val open = bytes != null && data.getBooleanExtra("openAfterInstall", false)
            val plan = if (bytes != null) data.installPlan() ?: return else null
            ipaToSend = IpaSelection(id, digest, bytes, open, plan, requiresMetal, prefersMetal)
            if (open && data.getBooleanExtra("startNow", false)) launchOnReturn = ipaToSend
            setup.status(when {
                plan != null -> {
                    val next = if (open) "，并在 iOS 桌面就绪后请求打开" else ""
                    "下次启动时会在 iOS 中${plan.kind.label}$next。请保存并退出以保留更改。"
                }
                else -> "下次启动时会将 IPA 传入 iOS 临时目录，退出后清除。此操作不会安装应用。"
            })
            updateControls()
            return
        }
        if (code != imageRequest) return
        val uri = data?.data ?: return
        val job = beginInstall()
        executor.execute {
            val inspection = runCatching {
                val name = runCatching {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull() ?: uri.lastPathSegment ?: "system.apfs"
                job.checkActive()
                Selection(uri, name, launcher.inspectImage(uri))
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                request = null
                if (job.cancelled) setup.status("已取消选择。")
                else inspection.onSuccess { selection = it }.onFailure { showImportError(it) }
                refreshReadiness()
            }
        }
    }

    private fun beginInstall(): InstallRequest {
        val job = InstallRequest()
        request = job
        setup.status("")
        updateControls()
        return job
    }

    private fun cancelCurrent() {
        if (userspacePanel == null && userspaceScan == null) {
            cancelInstall()
            return
        }
        userspaceScan?.cancel()
        userspacePanel?.close()
        setup.status("正在取消启动…")
        updateControls()
    }

    private fun cancelInstall() {
        request?.cancel()
        if (!importing) {
            selection = null
            setup.status("")
        }
        updateControls()
    }

    private fun install(selected: Selection) {
        val job = beginInstall()
        setup.report(InstallProgress(0, selected.info.bytes, false))
        executor.execute {
            var lastUpdate = 0L
            val result = runCatching {
                launcher.importSystemImage(selected.uri, selected.info, job) { value ->
                    val now = SystemClock.elapsedRealtime()
                    if (value.copied == 0L || now - lastUpdate >= 120) {
                        lastUpdate = now
                        runOnUiThread {
                            if (!isDestroyed && request === job && !job.cancelled) setup.report(value)
                        }
                    }
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                request = null
                if (job.cancelled) {
                    selection = null
                    setup.status("已取消安装，原有镜像和数据保持不变。")
                } else result.onSuccess {
                    selection = null
                    ipaToSend = null
                    setup.status("写入校验通过 · SHA-256\n$it")
                }.onFailure { showImportError(it) }
                refreshReadiness()
            }
        }
    }

    private fun showImportError(error: Throwable) {
        Log.w("HakiOS", "System image import failed", error)
        val reason = when {
            error is SecurityException -> "没有读取所选文件的权限，请重新选择。"
            generateSequence(error) { it.cause }.filterIsInstance<ErrnoException>()
                .any { it.errno == OsConstants.ENOSPC || it.errno == OsConstants.EDQUOT } -> "存储空间不足，请释放空间后重试。"
            error is FileNotFoundException -> "无法打开所选文件，请重新选择。"
            error is ZipException -> "压缩包损坏或格式不支持，请重新选择。"
            error is IOException -> "文件读写失败，请检查所选文件和可用空间。"
            else -> error.localizedMessage ?: "无法读取系统镜像。"
        }
        setup.status(reason, true)
    }

    private fun boot(ios: Boolean, decision: LegacyDecision? = null,
                     mode: RenderMode = checkNotNull(readiness).renderMode(setup.forceSoftware.isChecked),
                     recovery: MetalSessionLost? = null, cpu: GuestCpu = GuestCpu.KVM) {
        input.lastGuestTap = -1
        launcher.prepare()
        running = true
        showingIos = ios
        updateControls()
        if (ios) guest.enter(cpu) else setup.status("正在启动 XNU…")
        display.setImageDrawable(null)
        if (ios && mode == RenderMode.GPU && gpuDisplay == null) {
            gpuDisplay = GpuScanoutView(this).apply {
                visibility = View.INVISIBLE
                screen.addView(this, FrameLayout.LayoutParams(-1, -1))
            }
        }
        val onScanout: (SharedScanout?) -> Unit = { frame ->
            runOnUiThread {
                if (!isDestroyed && running) {
                    val ready: (String?) -> Unit = { failure ->
                        input.frame = if (failure == null) frame else null
                        launcher.setScanout(failure)
                    }
                    if (frame == null) input.frame = null
                    if (mode != RenderMode.GPU) {
                        panelDisplay?.pause()
                        panelDisplay = frame?.let { PanelScanout(mode, it, display, ready) }
                        if (started && !guest.paused) panelDisplay?.resume()
                    } else {
                        gpuDisplay?.attach(frame, ready)
                    }
                }
            }
        }
        val refreshRate = screen.display?.refreshRate
        val ipa = if (ios && recovery == null) ipaToSend else null
        executor.execute {
            val result = try {
                launcher.run(ios, mode, refreshRate, { status ->
                    runOnUiThread {
                        if (!isDestroyed && running) {
                            if (ios) guest.update(status) else setup.status(status.text)
                            if ((ipa is SavedAppAction || ipa is InstallBatch || ipa is IpaSelection && ipa.install) && status.phase == SessionPhase.READY) {
                                android.widget.Toast.makeText(this, status.text.substringAfterLast('\n'), android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }, { frame ->
                    pendingFrame.set(frame)
                    if (frameScheduled.compareAndSet(false, true)) display.postOnAnimation(renderFrame)
                }, onScanout, decision, ipa, recovery, cpu)
            } catch (failure: MetalStartFailure) {
                Log.w("HakiOSMetal", "Vulkan host did not start", failure)
                finishRun(failure.message ?: "Metal 初始化失败。", recovery = recovery, cpu = cpu,
                    unavailable = mode == RenderMode.METAL && ios)
                return@execute
            } catch (loss: MetalSessionLost) {
                Log.w("HakiOSMetal", "Metal session interrupted", loss)
                finishRun("Metal 连接中断，iOS 已停止。未保存的更改可能丢失。", recovery = loss, cpu = cpu)
                return@execute
            } catch (legacy: LegacyStateFound) {
                finishRun("请选择如何处理旧版数据盘。", legacy.sha256, mode, cpu = cpu)
                return@execute
            } catch (error: Exception) {
                "启动失败：${error.message}"
            }
            finishRun(result)
        }
    }

    private fun confirmUserspace(app: WindowApp) {
        if (app.sample) {
            runUserspace(app)
            return
        }
        bootDialog = AlertDialog.Builder(this)
            .setTitle("运行已登记的开发应用？")
            .setMessage(app.trustMessage)
            .setNegativeButton("取消", null)
            .setPositiveButton("核对并运行") { _, _ ->
                if (started && !checking && !isFinishing && !isDestroyed)
                    runUserspace(app, IpaSelection(app.bundle, requireNotNull(app.digest)))
            }.show().apply { setOnDismissListener { if (bootDialog === this) bootDialog = null } }
    }

    private fun chooseUserspaceApp(shortcut: String? = null) {
        if (checking || !started) return
        val scan = InstallRequest()
        userspaceScan = scan
        checking = true
        updateControls()
        setup.status("正在核对无 KVM 应用包…")
        executor.execute {
            val result = runCatching {
                val state = if (shortcut != null) launcher.readiness() else null
                val apps = WindowCatalog.available(applicationContext, scan, shortcut)
                state to apps
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                userspaceScan = null
                checking = false
                updateControls()
                if (scan.cancelled || !started || isFinishing) {
                    setup.status("已取消应用包核对。")
                    return@runOnUiThread
                }
                val (state, apps) = result.getOrElse {
                    setup.status("无法读取应用清单 · ${it.message.orEmpty()}", true)
                    return@runOnUiThread
                }
                if (shortcut != null) {
                    readiness = state
                    updateControls()
                    val match = apps.singleOrNull()
                    if (match == null) setup.status("快捷方式对应的无 KVM 版本已删除或变更，请重新添加。", true)
                    else if (state?.imageBytes == null) setup.status("请先导入对应的系统镜像。", true)
                    else {
                        setup.status("")
                        confirmUserspace(match)
                    }
                    return@runOnUiThread
                }
                val count = apps.count { !it.sample }
                setup.status(if (count == 0) "可运行内置示例。导入已登记的开发版 IPA 后也可在这里启动。"
                    else "已核对 $count 个开发应用。")
                AlertDialog.Builder(this)
                    .setTitle("选择无 KVM 应用")
                    .setItems(apps.map { "${it.title} · ${it.label}" }.toTypedArray()) { _, index ->
                        confirmUserspace(apps[index])
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun runUserspace(app: WindowApp, selected: IpaSelection? = null) {
        val panel = WindowPanel(this, app)
        userspacePanel = panel
        checking = true
        updateControls()
        executor.execute {
            val result = runCatching {
                launcher.verifyUserspace(panel, selected) { text ->
                    runOnUiThread { if (!isDestroyed && !panel.closed) setup.status(text) }
                }.getValue(app)
            }
            runOnUiThread {
                val cancelled = panel.closed && !panel.opened
                panel.close()
                userspacePanel = null
                if (isDestroyed) return@runOnUiThread
                checking = false
                if (cancelled) {
                    setup.status("已取消启动。")
                    updateControls()
                    return@runOnUiThread
                }
                result.onSuccess { summary ->
                    val title = if (selected == null) app.title else "导入的 ${app.title}"
                    setup.status("$title 已退出。\n$summary")
                }.onFailure {
                    Log.w("HakiOSUserspace", "Userspace launch failed", it)
                    setup.status("应用运行失败 · ${it.message ?: it.javaClass.simpleName}", true)
                }
                updateControls()
            }
        }
    }

    private fun probeMetal(inGuest: Boolean) {
        checking = true
        updateControls()
        val label = if (inGuest) "iOS Metal 自检" else "Metal → Vulkan 宿主自检"
        if (inGuest) launcher.prepare()
        setup.status(if (inGuest) "正在启动只读 iOS 环境，检查计算、绘制和双图层显示…" else "正在检查 Metal → Vulkan 计算和绘制…")
        executor.execute {
            var preview: Bitmap? = null
            val result = runCatching {
                if (inGuest) {
                    val mode = launcher.verifyMetalGuest { preview = it }
                    "iOS Metal 自检通过（$mode）。计算、绘制和双图层合成均匹配。下图来自 iOS 帧缓冲。"
                } else {
                    MetalHost.verify(applicationContext)
                    "Metal → Vulkan 宿主自检通过。1,024 个计算结果和 1,024 个像素均匹配。"
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                checking = false
                result.onSuccess {
                    setup.status("$it\n常规 iOS 启动仍使用原有渲染模式。", preview = preview)
                }.onFailure {
                    Log.w("HakiOS", "${label}失败", it)
                    setup.status("${label}失败，原有渲染模式仍可使用。\n${it.message.orEmpty()}", true)
                }
                updateControls()
            }
        }
    }

    private fun probeAvf() {
        running = true
        updateControls()
        executor.execute {
            val result = VmTry.run(applicationContext) { status ->
                runOnUiThread { if (!isDestroyed) setup.status(status) }
            }
            finishRun(result)
        }
    }

    private fun finishRun(result: String, legacyImage: String? = null, mode: RenderMode? = null,
                          recovery: MetalSessionLost? = null, cpu: GuestCpu = GuestCpu.KVM,
                          unavailable: Boolean = false) {
        runOnUiThread {
            if (!isDestroyed) {
                if (showingIos && legacyImage == null && !unavailable) ipaToSend = null
                running = false
                showingIos = false
                guest.leave()
                pendingFrame.set(null)
                input.frame = null
                panelDisplay?.pause()
                panelDisplay = null
                gpuDisplay?.attach(null)
                display.setImageDrawable(null)
                setup.status(result, recovery != null || unavailable)
                if (unavailable && !isFinishing) {
                    updateControls()
                    val normal = if (cpu.emulated) RenderMode.SOFTWARE else
                        readiness?.renderMode(setup.forceSoftware.isChecked) ?: RenderMode.SOFTWARE
                    val retained = ipaToSend
                    val fallback = if (normal == RenderMode.GPU) "普通启动" else "软件启动"
                    val details = buildString {
                        append("$result\n\niOS 尚未启动。")
                        if (retained != null) append("已保留待办应用操作，继续启动时将重新核对存档和应用包。")
                        if (retained?.opensMetalApp == true) append("该应用使用 Metal，其他模式可能无法正常显示。")
                        if (recovery != null) append("继续将使用最近一次有效存档，不会重试之前的应用操作。")
                    }
                    bootDialog = AlertDialog.Builder(this)
                        .setTitle("无法启动 Metal")
                        .setMessage(details)
                        .setPositiveButton(fallback) { _, _ ->
                            if (started && !isDestroyed && !isFinishing && !running && !importing && ipaToSend === retained)
                                boot(true, mode = normal, recovery = recovery, cpu = cpu.forRenderer(normal))
                        }
                        .setNegativeButton("返回", null)
                        .setOnDismissListener { bootDialog = null }
                        .show()
                } else if (recovery != null && !isFinishing) {
                    updateControls()
                    val normal = if (cpu.emulated) RenderMode.SOFTWARE else
                        readiness?.renderMode(setup.forceSoftware.isChecked) ?: RenderMode.SOFTWARE
                    bootDialog = showMetalRecovery(recovery, normal) { selected ->
                        if (isDestroyed || isFinishing || running || importing) return@showMetalRecovery
                        boot(true, mode = selected, recovery = recovery, cpu = cpu.forRenderer(selected))
                    }
                    bootDialog?.setOnDismissListener { bootDialog = null }
                } else if (legacyImage == null || isFinishing) {
                    refreshReadiness()
                } else {
                    updateControls()
                    AlertDialog.Builder(this)
                        .setTitle("发现旧版 iOS 数据盘")
                        .setMessage("旧版仅记录了镜像 UUID 和大小，无法确认数据属于当前镜像（SHA-256 前 12 位 ${legacyImage.take(12)}）。仅在确认匹配时复制。两种选择都会保留旧盘。")
                        .setPositiveButton("复制旧数据") { _, _ -> boot(true, LegacyDecision(legacyImage, true), checkNotNull(mode), cpu = cpu) }
                        .setNegativeButton("使用新盘") { _, _ -> boot(true, LegacyDecision(legacyImage, false), checkNotNull(mode), cpu = cpu) }
                        .setNeutralButton("取消") { _, _ -> setup.status("已取消启动，旧盘未改动。") }
                        .setOnCancelListener { setup.status("已取消启动，旧盘未改动。") }
                        .show()
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) guest.hideBars() else input.release()
    }

    override fun onStop() {
        shortcutCheck?.cancel()
        userspaceScan?.cancel()
        userspacePanel?.setBackground(true)
        started = false
        launchOnReturn = null
        panelDisplay?.pause()
        gpuDisplay?.onPause()
        if (running && showingIos) {
            input.release()
            launcher.checkpointAndPause()
        }
        super.onStop()
    }

    override fun onDestroy() {
        bootDialog?.dismiss()
        userspacePanel?.close()
        request?.cancel()
        unregisterBack?.invoke()
        panelDisplay?.pause()
        gpuDisplay?.attach(null)
        display.removeCallbacks(renderFrame)
        if (running && showingIos) {
            launcher.closeAfterSave()
            executor.shutdown()
        } else {
            launcher.stop()
            if (userspacePanel != null) executor.shutdown() else executor.shutdownNow()
        }
        super.onDestroy()
    }
}


internal fun openAndroidWifiSettings(activity: Activity): Boolean {
    for (action in listOf(Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS)) {
        try {
            activity.startActivity(Intent(action))
            return true
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
        }
    }
    return false
}
