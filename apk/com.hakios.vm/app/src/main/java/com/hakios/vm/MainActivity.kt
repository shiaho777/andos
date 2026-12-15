package com.hakios.vm

import android.app.Activity
import android.app.ActivityManager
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
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
    private var gpuDisplay: GpuScanoutView? = null
    private var gpuFrame: SharedScanout? = null
    private lateinit var start: Button
    private lateinit var importImage: Button
    private lateinit var test: Button
    private lateinit var compatibility: Button
    private lateinit var avf: Button
    private lateinit var guestControls: LinearLayout
    private lateinit var pause: Button
    private var running = false
    private var showingIos = false
    private var importing = false
    private var checking = false
    private var readiness: LaunchReadiness? = null
    private var manuallyPaused = false
    private var guestStatus = ""
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var lastGuestTap = -1L
    private var lastX = 0
    private var lastY = 0
    private var touchFrame: SharedScanout? = null
    private var sharedTouchCancelled = false
    private val touchIds = IntArray(10) { MotionEvent.INVALID_POINTER_ID }
    private val touchPositions = IntArray(touchIds.size)
    private val pendingFrame = AtomicReference<Bitmap?>()
    private val frameScheduled = AtomicBoolean(false)
    private val renderFrame = Runnable {
        frameScheduled.set(false)
        pendingFrame.getAndSet(null)?.let { if (!isDestroyed && running) display.setImageBitmap(it) }
    }
    private val imageRequest = 101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launcher = QemuLauncher(applicationContext) {
            runOnUiThread {
                val tap = lastGuestTap
                lastGuestTap = -1
                if (tap >= 0 && SystemClock.uptimeMillis() - tap in 0..3000 &&
                    running && showingIos && !manuallyPaused && !isFinishing && !isDestroyed && hasWindowFocus()) {
                    if (!openAndroidWifiSettings(this)) message.text = "无法打开 Android Wi-Fi 设置"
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
        pause = Button(this)
        controls.addView(pause, LinearLayout.LayoutParams(0, -2, 1f))
        test = Button(this).apply { setText(R.string.xnu_self_test) }
        compatibility = Button(this).apply { text = "兼容性自检" }
        avf = Button(this).apply { setText(R.string.avf_probe) }
        guestControls = LinearLayout(this)
        for ((label, key) in listOf("主屏幕" to "h", "锁屏" to "l")) {
            guestControls.addView(Button(this).apply {
                text = label
                setOnClickListener { launcher.button(key) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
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
            val configuration = getSystemService(ActivityManager::class.java).deviceConfigurationInfo
            if (configuration.reqGlEsVersion >= 0x30000) {
                val gpu = GpuScanoutView(this@MainActivity).apply { visibility = View.INVISIBLE }
                gpuDisplay = gpu
                addView(gpu, FrameLayout.LayoutParams(-1, -1))
            }
        }
        column.addView(controls)
        column.addView(test)
        column.addView(compatibility)
        column.addView(avf)
        column.addView(requirements)
        column.addView(guestControls)
        column.addView(message)
        column.addView(screen, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(column)
        updateControls()

        importImage.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), imageRequest)
        }
        start.setOnClickListener {
            if (running) {
                releaseTouch()
                launcher.stopAndSave()
            } else boot(true)
        }
        test.setOnClickListener { boot(false) }
        compatibility.setOnClickListener { refreshReadiness(true) }
        avf.setOnClickListener { probeAvf() }
        pause.setOnClickListener {
            releaseTouch()
            manuallyPaused = !manuallyPaused
            launcher.setPaused(manuallyPaused)
            message.text = if (manuallyPaused) "iOS 已暂停" else guestStatus
            updateControls()
        }
        screen.setOnTouchListener { _, event -> sendTouch(event) }
    }

    override fun onStart() {
        super.onStart()
        gpuDisplay?.onResume()
        if (running && showingIos) launcher.setPaused(manuallyPaused)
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
        val guest = running && showingIos
        val state = readiness
        val setupVisibility = if (guest) View.GONE else View.VISIBLE
        importImage.visibility = setupVisibility
        test.visibility = setupVisibility
        compatibility.visibility = setupVisibility
        avf.visibility = setupVisibility
        requirements.visibility = setupVisibility
        val launchStatus = when {
            checking -> "正在检查启动条件…"
            state == null -> "尚未取得启动条件，请运行兼容性自检。"
            else -> state.iosIssue ?: "启动条件已就绪。"
        }
        requirements.text = listOfNotNull(launchStatus, state?.avfIssue).joinToString("\n")
        pause.visibility = if (guest) View.VISIBLE else View.GONE
        pause.text = if (manuallyPaused) "继续 iOS" else "暂停 iOS"
        guestControls.visibility = if (guest) View.VISIBLE else View.GONE
        for (index in 0 until guestControls.childCount) {
            guestControls.getChildAt(index).isEnabled = guest && !manuallyPaused
        }
        if (guest && !manuallyPaused) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        importImage.isEnabled = idle && state?.runtimeAvailable == true
        test.isEnabled = idle && state != null && state.xnuIssue == null
        compatibility.isEnabled = idle
        avf.isEnabled = idle && state != null && state.avfIssue == null
        start.setText(if (guest) R.string.stop_ios else R.string.start_ios)
        start.isEnabled = guest ||
            (idle && state != null && state.iosIssue == null && gpuDisplay != null)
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
        lastGuestTap = -1
        launcher.prepare()
        running = true
        showingIos = ios
        manuallyPaused = false
        guestStatus = "正在启动 iOS…"
        updateControls()
        message.text = if (ios) guestStatus else "正在启动 XNU…"
        display.setImageDrawable(null)
        val onScanout: ((SharedScanout?) -> Unit)? = gpuDisplay?.let { gpu ->
            { frame ->
                runOnUiThread {
                    if (!isDestroyed && running) {
                        if (frame == null) gpuFrame = null
                        gpu.attach(frame) { failure ->
                            gpuFrame = if (failure == null) frame else null
                            launcher.setGpuScanout(failure)
                        }
                    }
                }
            }
        }
        val refreshRate = gpuDisplay?.display?.refreshRate
        executor.execute {
            val result = try {
                launcher.run(ios, refreshRate, { status ->
                    runOnUiThread {
                        if (!isDestroyed && running) {
                            guestStatus = status
                            if (!manuallyPaused) message.text = status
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
                manuallyPaused = false
                pointer = MotionEvent.INVALID_POINTER_ID
                touchFrame = null
                touchIds.fill(MotionEvent.INVALID_POINTER_ID)
                pendingFrame.set(null)
                gpuFrame = null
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

    private fun sendTouch(event: MotionEvent): Boolean {
        if (!running || !showingIos || manuallyPaused) return false
        val arrived = if (BuildConfig.APK_LATENCY) System.nanoTime() else 0L
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            releaseTouch()
            return true
        }
        val action = event.actionMasked
        val frame = if (action == MotionEvent.ACTION_DOWN) gpuFrame else touchFrame ?: gpuFrame
        val image = display.drawable
        val sourceWidth = frame?.width ?: image?.intrinsicWidth ?: return false
        val sourceHeight = frame?.height ?: image?.intrinsicHeight ?: return false
        val factor = minOf(screen.width.toFloat() / sourceWidth, screen.height.toFloat() / sourceHeight)
        val width = sourceWidth * factor
        val height = sourceHeight * factor
        if (width <= 0 || height <= 0) return false
        val left = (screen.width - width) / 2
        val top = (screen.height - height) / 2
        if (action == MotionEvent.ACTION_DOWN) {
            releaseTouch()
            if (event.x !in left..left + width || event.y !in top..top + height) return false
            touchFrame = frame?.takeIf { it.hasSharedTouch() }
            sharedTouchCancelled = false
        }
        if (action == MotionEvent.ACTION_UP && (touchFrame != null || pointer != MotionEvent.INVALID_POINTER_ID))
            lastGuestTap = event.eventTime
        touchFrame?.let { return sendSharedTouch(it, event, left, top, width, height, arrived) }
        val index = if (action == MotionEvent.ACTION_MOVE) event.findPointerIndex(pointer) else event.actionIndex
        if (index < 0) return true
        val id = event.getPointerId(index)
        val x = (event.getX(index) - left) / width
        val y = (event.getY(index) - top) / height
        val button = when (action) {
            MotionEvent.ACTION_DOWN -> {
                pointer = id
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (id != pointer) return true
                pointer = MotionEvent.INVALID_POINTER_ID
                false
            }
            MotionEvent.ACTION_MOVE -> {
                if (id != pointer) return true
                null
            }
            else -> return true
        }
        lastX = (x * 32767).toInt()
        lastY = (y * 32767).toInt()
        launcher.touch(lastX, lastY, button)
        if (arrived != 0L) ApkLatency.record("fallback $arrived")
        return true
    }

    private fun sendSharedTouch(frame: SharedScanout, event: MotionEvent, left: Float, top: Float,
                                width: Float, height: Float, arrived: Long): Boolean {
        val action = event.actionMasked
        val index = event.actionIndex
        val changedId = event.getPointerId(index)
        if (!sharedTouchCancelled) {
            if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) &&
                event.getX(index) in left..left + width && event.getY(index) in top..top + height) {
                val slot = touchIds.indexOf(MotionEvent.INVALID_POINTER_ID)
                if (slot >= 0) touchIds[slot] = changedId
            }
            var active = 0
            for (slot in touchIds.indices) {
                val id = touchIds[slot]
                if (id == MotionEvent.INVALID_POINTER_ID) continue
                val contact = event.findPointerIndex(id)
                if (contact >= 0) {
                    val x = ((event.getX(contact) - left) / width).coerceIn(0f, 1f)
                    val y = ((event.getY(contact) - top) / height).coerceIn(0f, 1f)
                    touchPositions[slot] = (x * 65535).toInt() or ((y * 65535).toInt() shl 16)
                }
                if (action == MotionEvent.ACTION_UP || (action == MotionEvent.ACTION_POINTER_UP && id == changedId)) {
                    touchIds[slot] = MotionEvent.INVALID_POINTER_ID
                } else {
                    active = active or (1 shl slot)
                }
            }
            sharedTouchCancelled = !frame.sendTouches(active, touchPositions, event.eventTime, arrived, action)
        }
        if (action == MotionEvent.ACTION_UP) {
            touchFrame = null
            touchIds.fill(MotionEvent.INVALID_POINTER_ID)
        }
        return true
    }

    private fun releaseTouch() {
        touchFrame?.sendTouches(0, touchPositions)
        touchFrame = null
        touchIds.fill(MotionEvent.INVALID_POINTER_ID)
        if (pointer == MotionEvent.INVALID_POINTER_ID) return
        launcher.touch(lastX, lastY, false)
        pointer = MotionEvent.INVALID_POINTER_ID
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) lastGuestTap = -1
    }

    override fun onStop() {
        gpuDisplay?.onPause()
        if (running && showingIos) {
            releaseTouch()
            launcher.checkpointAndPause()
        }
        super.onStop()
    }

    override fun onDestroy() {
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
