package com.hakios.vm

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.os.SystemClock
import android.provider.Settings
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.system.ErrnoException
import android.system.OsConstants
import android.text.format.Formatter
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var launcher: QemuLauncher
    private lateinit var message: TextView
    private lateinit var requirements: TextView
    private lateinit var display: ImageView
    private lateinit var screen: FrameLayout
    private lateinit var forceSoftware: CheckBox
    private var softwareDisplay: SoftwareScanout? = null
    private var started = false
    private var gpuDisplay: GpuScanoutView? = null
    internal lateinit var guest: GuestSession
        private set
    internal lateinit var input: GuestInput
        private set
    private lateinit var start: Button
    private lateinit var importImage: Button
    private lateinit var test: Button
    private lateinit var compatibility: Button
    private lateinit var avf: Button
    private var running = false
    private var showingIos = false
    private var importing = false
    private var checking = false
    private var readiness: LaunchReadiness? = null
    private val pendingFrame = AtomicReference<Bitmap?>()
    private val frameScheduled = AtomicBoolean(false)
    private val renderFrame = Runnable {
        frameScheduled.set(false)
        pendingFrame.getAndSet(null)?.let { if (!isDestroyed && running && softwareDisplay == null) display.setImageBitmap(it) }
    }
    private val imageRequest = 101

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
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (12 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val controls = LinearLayout(this)
        importImage = Button(this).apply { text = "导入镜像" }
        start = Button(this).apply { setText(R.string.start_ios) }
        controls.addView(importImage, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(start, LinearLayout.LayoutParams(0, -2, 1f))
        test = Button(this).apply { setText(R.string.xnu_self_test) }
        compatibility = Button(this).apply { text = "兼容性自检" }
        avf = Button(this).apply { setText(R.string.avf_probe) }
        message = TextView(this).apply {
            textSize = 15f
            setTextIsSelectable(true)
            maxLines = 9
            movementMethod = android.text.method.ScrollingMovementMethod.getInstance()
        }
        requirements = TextView(this).apply { textSize = 15f }
        display = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        screen = FrameLayout(this).apply {
            addView(this@MainActivity.display, FrameLayout.LayoutParams(-1, -1))
        }
        forceSoftware = CheckBox(this).apply {
            text = "使用软件渲染（较慢）"
            setOnCheckedChangeListener { _, _ -> updateControls() }
        }
        column.addView(controls)
        column.addView(test)
        column.addView(compatibility)
        column.addView(avf)
        column.addView(forceSoftware)
        column.addView(requirements)
        column.addView(message)
        val setup = ScrollView(this).apply { addView(column) }
        input = GuestInput(screen, display, launcher::touch) { guest.back() }
        guest = GuestSession(this, setup, screen, input::release, launcher::button,
            { paused ->
                if (paused) softwareDisplay?.pause() else if (started) softwareDisplay?.resume()
                launcher.setPaused(paused)
            }, launcher::stopAndSave)
        setContentView(FrameLayout(this).apply {
            addView(setup)
            addView(guest)
        })
        updateControls()

        importImage.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), imageRequest)
        }
        start.setOnClickListener { boot(true) }
        test.setOnClickListener { boot(false) }
        compatibility.setOnClickListener { refreshReadiness(true) }
        avf.setOnClickListener { probeAvf() }
        screen.setOnTouchListener { _, event -> if (guest.interactive) input.send(event) else true }
    }

    @Deprecated("Android 12 back dispatch")
    override fun onBackPressed() {
        if (guest.visibility == View.VISIBLE) guest.back() else super.onBackPressed()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::guest.isInitialized && guest.volume(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        started = true
        if (!guest.paused) softwareDisplay?.resume()
        gpuDisplay?.onResume()
        if (running && showingIos) launcher.setPaused(guest.paused)
    }

    override fun onResume() {
        super.onResume()
        if (!running && !importing) refreshReadiness()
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
                            message.text = launcher.compatibility(it)
                            message.scrollTo(0, 0)
                        }
                    }.onFailure {
                        Log.w("HakiOS", "Launch readiness check failed", it)
                        message.text = "兼容性自检失败 · ${it.message ?: it.javaClass.simpleName}"
                    }
                    updateControls()
                }
            }
        }
    }

    private fun updateControls() {
        val idle = !running && !importing && !checking
        val state = readiness
        val launchStatus = when {
            checking -> "正在检查启动条件…"
            state == null -> "尚未取得启动条件，请运行兼容性自检。"
            else -> state.iosIssue ?: "启动条件已就绪。"
        }
        val autoSoftware = state?.renderMode(false) == RenderMode.SOFTWARE
        forceSoftware.visibility = if (autoSoftware) View.GONE else View.VISIBLE
        forceSoftware.isEnabled = idle && state != null
        val rendering = when {
            checking || state == null || !state.runtimeAvailable -> null
            autoSoftware -> "${state.gpu.issue.orEmpty()} 自动使用软件渲染，最高 30 帧/秒。"
            forceSoftware.isChecked -> "软件渲染，最高 30 帧/秒。"
            else -> "GPU 硬件加速"
        }
        requirements.text = listOfNotNull(launchStatus, rendering, state?.avfIssue).joinToString("\n")
        importImage.isEnabled = idle && state?.runtimeAvailable == true
        test.isEnabled = idle && state != null && state.xnuIssue == null
        compatibility.isEnabled = idle
        avf.isEnabled = idle && state != null && state.avfIssue == null
        start.isEnabled = idle && state != null && state.iosIssue == null
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request != imageRequest || result != RESULT_OK) return
        val uri = data?.data ?: return
        importing = true
        updateControls()
        message.text = "正在导入系统镜像…"
        executor.execute {
            val resultText = try {
                launcher.importSystemImage(uri) { copied, total ->
                    runOnUiThread {
                        if (!isDestroyed && importing) {
                            message.text = getString(R.string.image_import_progress,
                                Formatter.formatFileSize(this, copied), Formatter.formatFileSize(this, total))
                        }
                    }
                }
                "系统镜像已导入。"
            } catch (error: Exception) {
                Log.w("HakiOS", "System image import failed", error)
                val reason = when {
                    error is SecurityException -> "没有读取所选文件的权限，请重新选择。"
                    generateSequence<Throwable>(error) { it.cause }.filterIsInstance<ErrnoException>()
                        .any { it.errno == OsConstants.ENOSPC || it.errno == OsConstants.EDQUOT } -> "存储空间不足。"
                    error is FileNotFoundException -> "无法打开所选文件，请检查文件是否仍然可用。"
                    error is IOException -> "文件读写失败，请检查所选文件和可用空间。"
                    else -> error.localizedMessage ?: "无法读取系统镜像。"
                }
                "导入失败：$reason"
            }
            runOnUiThread {
                if (!isDestroyed) {
                    importing = false
                    message.text = resultText
                    refreshReadiness()
                }
            }
        }
    }

    private fun boot(ios: Boolean, decision: LegacyDecision? = null) {
        input.lastGuestTap = -1
        launcher.prepare()
        running = true
        showingIos = ios
        updateControls()
        if (ios) guest.enter() else message.text = "正在启动 XNU…"
        display.setImageDrawable(null)
        val mode = checkNotNull(readiness).renderMode(forceSoftware.isChecked)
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
                    if (mode == RenderMode.SOFTWARE) {
                        softwareDisplay?.pause()
                        softwareDisplay = frame?.let { SoftwareScanout(it, display, ready) }
                        if (started) softwareDisplay?.resume()
                    } else {
                        gpuDisplay?.attach(frame, ready)
                    }
                }
            }
        }
        val refreshRate = screen.display?.refreshRate
        executor.execute {
            val result = try {
                launcher.run(ios, mode, refreshRate, { status ->
                    runOnUiThread {
                        if (!isDestroyed && running) {
                            if (ios) guest.update(status) else message.text = status.text
                        }
                    }
                }, { frame ->
                    pendingFrame.set(frame)
                    if (frameScheduled.compareAndSet(false, true)) display.postOnAnimation(renderFrame)
                }, onScanout, decision)
            } catch (legacy: LegacyStateFound) {
                finishRun("请选择如何处理旧版数据盘。", legacy.sha256)
                return@execute
            } catch (error: Exception) {
                "启动失败：${error.message}"
            }
            finishRun(result)
        }
    }

    private fun probeAvf() {
        running = true
        updateControls()
        executor.execute {
            val result = VmTry.run(applicationContext) { status ->
                runOnUiThread { if (!isDestroyed) message.text = status }
            }
            finishRun(result)
        }
    }

    private fun finishRun(result: String, legacyImage: String? = null) {
        runOnUiThread {
            if (!isDestroyed) {
                running = false
                showingIos = false
                guest.leave()
                pendingFrame.set(null)
                input.frame = null
                softwareDisplay?.pause()
                softwareDisplay = null
                gpuDisplay?.attach(null)
                display.setImageDrawable(null)
                message.text = result
                if (legacyImage == null || isFinishing) {
                    refreshReadiness()
                } else {
                    updateControls()
                    AlertDialog.Builder(this)
                        .setTitle("发现旧版 iOS 数据盘")
                        .setMessage("旧版仅记录了镜像 UUID 和大小，无法确认数据属于当前镜像（SHA-256 前 12 位 ${legacyImage.take(12)}）。仅在确认匹配时复制。两种选择都会保留旧盘。")
                        .setPositiveButton("复制旧数据") { _, _ -> boot(true, LegacyDecision(legacyImage, true)) }
                        .setNegativeButton("使用新盘") { _, _ -> boot(true, LegacyDecision(legacyImage, false)) }
                        .setNeutralButton("取消") { _, _ -> message.text = "已取消启动，旧盘未改动。" }
                        .setOnCancelListener { message.text = "已取消启动，旧盘未改动。" }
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
        started = false
        softwareDisplay?.pause()
        gpuDisplay?.onPause()
        if (running && showingIos) {
            input.release()
            launcher.checkpointAndPause()
        }
        super.onStop()
    }

    override fun onDestroy() {
        softwareDisplay?.pause()
        gpuDisplay?.attach(null)
        display.removeCallbacks(renderFrame)
        if (running && showingIos) {
            launcher.closeAfterSave()
            executor.shutdown()
        } else {
            launcher.stop()
            executor.shutdownNow()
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
