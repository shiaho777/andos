package com.hakios.vm

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.ClipData
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

private fun verifyIpaInputs() {
    val a = Uri.parse("content://provider/orbit")
    val b = Uri.parse("content://provider/luma")
    val clip = ClipData.newRawUri("Orbit", a).apply { addItem(ClipData.Item(b)) }
    check(Intent().setData(a).ipaUris() == listOf(a))
    check(Intent().setData(a).apply { clipData = clip }.ipaUris() == listOf(a, b))
    check(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, a).ipaUris() == listOf(a))
    check(Intent(Intent.ACTION_SEND_MULTIPLE).apply { clipData = clip }.ipaUris() == listOf(a, b))
    fun share(files: List<Uri>) = Intent(Intent.ACTION_SEND_MULTIPLE)
        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files)).apply { clipData = clip }
    check(share(listOf(b, a)).ipaUris() == listOf(b, a))
    val invalid = listOf(share(emptyList()), share(listOf(a, a)), share(listOf(a, Uri.parse("file:///tmp/luma"))),
        share(List(17) { Uri.parse("content://provider/$it") }),
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(Intent())),
        Intent().apply { clipData = ClipData.newPlainText("file", "not a URI") })
    for (input in invalid) check(runCatching { input.ipaUris() }.exceptionOrNull() is IllegalArgumentException)
}

internal fun Instrumentation.verifyLauncherChecks() {
    verifyIpaInputs()
    verifyBackupCipher()
    val context = targetContext
    val ready = LaunchReadiness(true, null, 0x30000, 4096, 16384, "AVF unavailable", GpuReport("Adreno", "GLES 3"))
    check(ready.xnuIssue == null && ready.iosIssue == null)
    check(ready.copy(runtimeAvailable = false).xnuIssue != null)
    check(ready.copy(kvmIssue = "KVM unavailable").iosIssue?.contains("KVM unavailable") == true)
    check(ready.copy(imageBytes = null).iosIssue != null && ready.copy(imageBytes = null).xnuIssue == null)
    check(ready.copy(gles = 0x20000).renderMode(false) == RenderMode.SOFTWARE)
    val failed = ready.copy(gpu = GpuReport("Adreno", "GLES 3", "像素回读失败"))
    check(failed.xnuIssue == null && failed.iosIssue == null && failed.renderMode(false) == RenderMode.SOFTWARE)
    check(ready.copy(gpu = GpuReport("ANGLE (SwiftShader)", "GLES 3")).renderMode(false) == RenderMode.SOFTWARE)

    val directory = Files.createTempDirectory(context.cacheDir.toPath(), "launcher-check-").toFile()
    val isolated = object : ContextWrapper(context) {
        override fun getFilesDir(): File = directory
        override fun getExternalFilesDir(type: String?): File? = null
    }
    try {
        val launcher = QemuLauncher(isolated)
        val source = File(directory, "input.apfs")
        val installed = File(directory, "system.apfs")
        val pending = File(directory, "system.apfs.part")
        val uri = Uri.fromFile(source)
        val headerFixture = ByteArray(8192)
        ByteBuffer.wrap(headerFixture).order(ByteOrder.LITTLE_ENDIAN).apply {
            position(32)
            put("NXSB".toByteArray())
            putInt(4096)
            putLong(2)
            putLong(0, ImageInstaller.checksum(headerFixture.copyOf(4096)))
        }
        source.writeBytes(headerFixture)
        launcher.importSystemImage(uri)
        check(installed.readBytes().contentEquals(headerFixture))
        fun expectFailure(bytes: ByteArray, reason: String) {
            source.writeBytes(bytes)
            val failure = runCatching { launcher.importSystemImage(uri) }.exceptionOrNull()
            check(failure?.message?.contains(reason) == true) { "Expected $reason, got $failure" }
            check(!pending.exists() && installed.readBytes().contentEquals(headerFixture))
        }
        expectFailure(ByteArray(0), "文件头不完整")
        expectFailure(ByteArray(6), "文件头不完整")
        expectFailure(ByteArray(48), "请选择 APFS")
        expectFailure(headerFixture.copyOf(48), "长度不完整")
        expectFailure(headerFixture + 0.toByte(), "超出 APFS 声明长度")
        val invalid = headerFixture.copyOf(48)
        ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putLong(40, Long.MAX_VALUE)
        expectFailure(invalid, "APFS 镜像参数无效")
        pending.writeBytes(headerFixture.copyOf(256))
        val actual = launcher.readiness()
        check(actual.imageBytes == 8192L)
        check(launcher.compatibility(actual).contains(actual.gpu.description()))
        if (BuildConfig.USERSPACE) {
            val error = runCatching { launcher.verifyUserspace {} }.exceptionOrNull()
            check(error?.message?.contains("与构建时的镜像不匹配") == true) { "Unexpected userspace check: $error" }
        }
        if (BuildConfig.GUEST_GPU && actual.gles >= 0x30000) {
            check(actual.gpu.failure == null) { actual.gpu.description() }
            val repeated = launcher.readiness()
            check(repeated.gpu == actual.gpu) { repeated.gpu.description() }
            check(android.opengl.EGL14.eglGetCurrentContext() == android.opengl.EGL14.EGL_NO_CONTEXT)
            check((actual.gpu.issue != null) == softwareRenderer(actual.gpu.renderer))
            val expected = if (actual.useTcg || softwareRenderer(actual.gpu.renderer)) RenderMode.SOFTWARE else RenderMode.GPU
            check(actual.renderMode(false) == expected)
            android.util.Log.i("HakiOSReplay", "Selected $expected · GPU probe: ${actual.gpu.description()}")
        }
        check(!pending.exists() && installed.readBytes().contentEquals(headerFixture))
        val disks = File(directory, "disks")
        val firstImage = SystemImage(installed)
        val first = QemuState(disks, firstImage)
        RandomAccessFile(first.disk, "rw").use {
            it.seek(4096)
            it.write(37)
        }
        source.writeBytes(headerFixture.copyOf().apply { this[lastIndex] = 1 })
        launcher.importSystemImage(uri)
        val secondImage = SystemImage(installed)
        check(firstImage.legacyName == secondImage.legacyName)
        val second = QemuState(disks, secondImage)
        check(first.disk != second.disk)
        val loss = MetalSessionLost(first, MetalDisconnected("测试连接已关闭。"))
        check(runCatching { loss.reopen(disks, secondImage) }.exceptionOrNull() is IllegalStateException)
        fun readData(state: QemuState) = RandomAccessFile(state.disk, "r").use {
            it.seek(4096)
            it.readUnsignedByte()
        }
        check(readData(second) == 0)
        source.writeBytes(headerFixture)
        launcher.importSystemImage(uri)
        check(readData(loss.reopen(disks, SystemImage(installed))) == 37)
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = startActivitySync(intent)
        try {
            val tcg = ready.copy(kvmIssue = "No KVM", tcgAvailable = true)
            runOnMainSync {
                val setup = SetupView(activity)
                fun show(state: LaunchReadiness, idle: Boolean = true) =
                    setup.update(state, idle, false, null, null, false, false)
                val noQemu = ready.copy(runtimeAvailable = false, kvmIssue = "No KVM")
                show(noQemu.copy(imageBytes = null))
                check(setup.choose.isEnabled == BuildConfig.USERSPACE)
                show(noQemu.copy(imageBytes = null), false)
                check(!setup.choose.isEnabled)
                show(noQemu)
                check(!setup.start.isEnabled && !setup.test.isEnabled)
                if (BuildConfig.USERSPACE) {
                    check(setup.userspace.visibility == android.view.View.VISIBLE && setup.userspace.isEnabled)
                    check(setup.start.visibility == android.view.View.GONE)
                }
                show(tcg)
                check(setup.start.isEnabled && "TCG" in setup.start.text)
                check(!setup.test.isEnabled && !setup.metalBoard.isEnabled && setup.forceSoftware.visibility == android.view.View.GONE)
                show(tcg, false)
                check(!setup.start.isEnabled)
                show(tcg.copy(imageBytes = null))
                check(!setup.start.isEnabled)
                show(tcg.copy(tcgAvailable = false))
                check(!setup.start.isEnabled)
                show(ready)
                check(setup.start.isEnabled && "TCG" !in setup.start.text && setup.test.isEnabled)
                check(setup.metalBoard.isEnabled == BuildConfig.METAL_BOARD)
                val install = IpaSelection("org.hakios.luma", "a".repeat(64), 100L, true, requiresMetal = true)
                val plan = InstallPlan("image", InstallKind.INSTALL, null, 0, null, null)
                val luma = install.copy(openAfterInstall = false, plan = plan)
                val orbit = IpaSelection("org.hakios.orbit", "b".repeat(64), 200L,
                    plan = InstallPlan("image", InstallKind.UPDATE, "uuid", 7, "2.0", "2"))
                val batch = InstallBatch(listOf(luma, orbit))
                val encoded = batch.resultIntent()
                val decoded = checkNotNull(encoded.installBatch())
                check(decoded.items == batch.items && !decoded.opensMetalApp)
                encoded.removeExtra("batch1")
                check(encoded.installBatch() == null)
                setup.update(tcg, true, false, null, null, false, false, decoded)
                check(setup.cancelIpa.isEnabled && "2 个应用" in setup.cancelIpa.text && setup.start.isEnabled)
                for (state in listOf(ready, tcg)) {
                    for (action in listOf(install, install.copy(openAfterInstall = false), install.copy(requiresMetal = false))) {
                        setup.update(state, true, false, null, null, false, false, action)
                        val messages = ArrayList<android.view.View>()
                        setup.findViewsWithText(messages, "待打开的应用需要 Metal", android.view.View.FIND_VIEWS_WITH_TEXT)
                        check(messages.isNotEmpty() == action.opensMetalApp)
                        check(setup.start.isEnabled)
                    }
                }
            }
            fun simulate(button: Int, expected: RenderMode?, checked: Boolean = false, cpu: GuestCpu = GuestCpu.TCG) {
                val choices = mutableListOf<Pair<RenderMode, GuestCpu>>()
                runOnMainSync {
                    val dialog = activity.showBootChoice(true, RenderMode.SOFTWARE, null) { mode, selected -> choices.add(mode to selected) }
                    val clock = dialog.findViewById<android.widget.CheckBox>(android.R.id.checkbox)
                    check((clock != null) == BuildConfig.METAL_BOARD)
                    check(clock?.isChecked != true)
                    if (checked) checkNotNull(clock).performClick()
                    check((dialog.getButton(AlertDialog.BUTTON_NEUTRAL).visibility == android.view.View.VISIBLE) ==
                        BuildConfig.METAL_BOARD)
                    dialog.getButton(button).performClick()
                }
                waitForIdleSync()
                check(choices == listOfNotNull(expected?.let { it to cpu }))
            }
            simulate(AlertDialog.BUTTON_NEGATIVE, null)
            simulate(AlertDialog.BUTTON_POSITIVE, RenderMode.SOFTWARE)
            if (BuildConfig.METAL_BOARD) {
                simulate(AlertDialog.BUTTON_NEGATIVE, null, true)
                simulate(AlertDialog.BUTTON_POSITIVE, RenderMode.SOFTWARE, true)
                simulate(AlertDialog.BUTTON_NEUTRAL, RenderMode.METAL, true, GuestCpu.TCG_WIDGETS)
                simulate(AlertDialog.BUTTON_NEUTRAL, RenderMode.METAL)
            }
            val shortcutApp = SavedApp(IpaInfo("org.hakios.sample", "样例", "2.4", "16.0", "6"),
                "b".repeat(64), 3, "container")
            val shortcutChoices = mutableListOf<Pair<RenderMode, GuestCpu>>()
            runOnMainSync {
                val art = Bitmap.createBitmap(60, 60, Bitmap.Config.ARGB_8888)
                art.eraseColor(Color.BLUE)
                for (y in 20..39) for (x in 20..39) art.setPixel(x, y, Color.YELLOW)
                val stream = java.io.ByteArrayOutputStream()
                check(art.compress(Bitmap.CompressFormat.PNG, 100, stream))
                val png = stream.toByteArray()
                val decoded = checkNotNull(AppIcon.decode(png))
                check(AppIcon.decode(png.copyOf(png.size - 1)) == null)
                val canvas = AppShortcut.iconBitmap(shortcutApp, 180, decoded)
                check(canvas.width == 180 && canvas.height == 180)
                check(canvas.getPixel(0, 0) == Color.BLUE && canvas.getPixel(179, 179) == Color.BLUE)
                check(canvas.getPixel(90, 90) == Color.YELLOW && canvas.getPixel(65, 90) == Color.BLUE)
                val shortcut = AppShortcut.describe(activity, shortcutApp, 128, decoded)
                check(!canvas.sameAs(AppShortcut.iconBitmap(shortcutApp, 180, null)))
                check(shortcut.shortLabel == "样例" && shortcut.id == AppShortcut.key(shortcutApp))
                val tap = checkNotNull(shortcut.intent)
                check(tap.component?.className == AppShortcutActivity::class.java.name && tap.action == Intent.ACTION_VIEW)
                check(tap.getStringExtra(Intent.EXTRA_SHORTCUT_ID) == shortcut.id && tap.extras?.size() == 1)
                check(!activity.packageManager.getActivityInfo(checkNotNull(tap.component), 0).exported)
                AppShortcut.enqueue(shortcut.id)
                check(AppShortcut.peek() == shortcut.id && AppShortcut.take() == shortcut.id && AppShortcut.take() == null)
                val dialog = activity.showBootChoice(false, RenderMode.GPU, null, shortcutApp.info) { mode, cpu ->
                    shortcutChoices.add(mode to cpu)
                }
                val text = dialog.findViewById<android.widget.TextView>(android.R.id.message).text.toString()
                check(shortcutApp.info.id in text && shortcutApp.info.versionText in text && "TCG" !in text)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            waitForIdleSync()
            check(shortcutChoices == listOf(RenderMode.GPU to GuestCpu.KVM))
            fun metalApp(tcgBoot: Boolean, normal: RenderMode, button: Int, expected: RenderMode?, slow: Boolean = false) {
                val choices = mutableListOf<Pair<RenderMode, GuestCpu>>()
                runOnMainSync {
                    val dialog = activity.showBootChoice(tcgBoot, normal, "org.hakios.luma") { mode, cpu ->
                        choices.add(mode to cpu)
                    }
                    val text = dialog.findViewById<android.widget.TextView>(android.R.id.message).text.toString()
                    check("org.hakios.luma 需要 Metal" in text)
                    check(("当前版本不含" in text) != BuildConfig.METAL_BOARD)
                    val clock = dialog.findViewById<android.widget.CheckBox>(android.R.id.checkbox)
                    check((clock != null) == (tcgBoot && BuildConfig.METAL_BOARD))
                    if (slow) checkNotNull(clock).performClick()
                    val preferred = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    check(preferred.text == if (BuildConfig.METAL_BOARD) "Metal 启动" else "仍然启动")
                    dialog.getButton(button).performClick()
                }
                waitForIdleSync()
                val cpu = when {
                    !tcgBoot -> GuestCpu.KVM
                    slow && expected == RenderMode.METAL -> GuestCpu.TCG_WIDGETS
                    else -> GuestCpu.TCG
                }
                check(choices == listOfNotNull(expected?.let { it to cpu }))
            }
            for ((tcgBoot, normal) in listOf(true to RenderMode.SOFTWARE, false to RenderMode.GPU, false to RenderMode.SOFTWARE)) {
                metalApp(tcgBoot, normal, AlertDialog.BUTTON_NEGATIVE, null)
                metalApp(tcgBoot, normal, AlertDialog.BUTTON_POSITIVE, if (BuildConfig.METAL_BOARD) RenderMode.METAL else normal)
                if (BuildConfig.METAL_BOARD) metalApp(tcgBoot, normal, AlertDialog.BUTTON_NEUTRAL, normal, tcgBoot)
            }
            if (BuildConfig.METAL_BOARD) metalApp(true, RenderMode.SOFTWARE, AlertDialog.BUTTON_POSITIVE, RenderMode.METAL, true)
            android.util.Log.i("HakiOSReplay", "Metal app launch choices verified; board=${BuildConfig.METAL_BOARD}")
            android.util.Log.i("HakiOSReplay", "TCG desktop choices verified; runtime=${actual.runtimeAvailable} tcg=${actual.useTcg}")
            fun choose(normal: RenderMode, button: Int, force: Boolean, expected: RenderMode?) {
                val choices = mutableListOf<RenderMode>()
                runOnMainSync {
                    val dialog = activity.showMetalRecovery(loss, normal) { choices.add(it) }
                    val toggle = dialog.findViewById<android.widget.CheckBox>(android.R.id.checkbox)
                    check((toggle != null) == (normal == RenderMode.GPU))
                    check(toggle?.isChecked != true)
                    if (force) checkNotNull(toggle).performClick()
                    dialog.getButton(button).performClick()
                }
                waitForIdleSync()
                check(choices == listOfNotNull(expected))
            }
            for (normal in listOf(RenderMode.GPU, RenderMode.SOFTWARE)) {
                choose(normal, AlertDialog.BUTTON_NEGATIVE, false, null)
                choose(normal, AlertDialog.BUTTON_NEUTRAL, false, normal)
                choose(normal, AlertDialog.BUTTON_POSITIVE, false, RenderMode.METAL)
            }
            choose(RenderMode.GPU, AlertDialog.BUTTON_POSITIVE, true, RenderMode.METAL)
            choose(RenderMode.GPU, AlertDialog.BUTTON_NEUTRAL, true, RenderMode.SOFTWARE)
            choose(RenderMode.GPU, AlertDialog.BUTTON_NEUTRAL, false, RenderMode.GPU)
            android.util.Log.i("HakiOSReplay", "Verified Metal recovery cancellation, one-time software boot, GPU boot and Metal retry")
        } finally {
            runOnMainSync { activity.finish() }
        }
    } finally {
        directory.deleteRecursively()
    }
}
