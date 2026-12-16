package com.hakios.vm

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.math.abs

internal fun Instrumentation.verifyMetalBoard(widgetCpu: GuestCpu?, ipaId: String?, install: Boolean, uninstall: Boolean, launchOrbit: Boolean,
                                             luma: Boolean = false, pause: Boolean = false, interrupt: MetalLossCheck? = null,
                                             openAfterInstall: Boolean = false, updateOrbit: Boolean = false, refresh: Boolean = false) {
    val ipa = ipaId?.let { id ->
        val library = IpaLibrary(targetContext.noBackupFilesDir.resolve("ipa"))
        val item = library.items().single { it.info?.id == id }
        if (launchOrbit || openAfterInstall) require(item.info?.version == "2.1") { "请用 build_orbit.py 生成并导入 Orbit 2.1。" }
        library.select(item, install) { false }.copy(openAfterInstall = openAfterInstall)
    }
    val scratch = Files.createTempDirectory(targetContext.cacheDir.toPath(), "test-board-").toFile()
    try {
        if (luma) {
            val manifest = targetContext.assets.open("reims/build.json").bufferedReader().use { it.readText() }
            val digest = org.json.JSONObject(manifest).getJSONObject("sha256").getString("springboard.bin")
            check(context.assets.open("luma-source.sha256").bufferedReader().use { it.readText() } == digest) {
                "Luma 测试镜像与主 APK 版本不一致。"
            }
            context.assets.open("luma.bin").use { source ->
                scratch.resolve("luma.bin").outputStream().use { source.copyTo(it) }
            }
        }
        if (interrupt != null) {
            val launcher = QemuLauncher(targetContext)
            bootBoard(null, null, scratch, null, luma = true, interrupt = interrupt, launcher = launcher)
            val saved = interrupt.saved(scratch)
            launcher.prepare()
            bootBoard(null, null, scratch, saved.info.id, recovery = interrupt.recovery, mode = interrupt.selected, launcher = launcher)
            val restored = interrupt.saved(scratch)
            interrupt.saveCheck?.finish(restored)
            check(restored.generation > saved.generation && restored.container == saved.container)
            Log.i("HakiOSMetal", "Luma restored and saved again, generation ${saved.generation} -> ${restored.generation}")
            return
        }
        if (updateOrbit) {
            verifyOrbitUpdate(scratch, checkNotNull(ipa))
            return
        }
        bootBoard(widgetCpu, ipa, scratch, null, launchOrbit = openAfterInstall, luma = luma, pause = pause, refresh = refresh)
        if (install) {
            val cache = targetContext.cacheDir
            cache.resolve("springboard.png").copyTo(cache.resolve("installed.png"), overwrite = true)
            cache.resolve("qemu/guest.log").copyTo(cache.resolve("installed.log"), overwrite = true)
            bootBoard(widgetCpu, null, scratch, checkNotNull(ipa).id, launchOrbit)
            if (uninstall || launchOrbit) {
                cache.resolve("springboard.png").copyTo(cache.resolve("restored.png"), overwrite = true)
                cache.resolve("qemu/guest.log").copyTo(cache.resolve("restored.log"), overwrite = true)
                val disk = scratch.listFiles()!!.single { it.extension == "state" }
                val image = disk.nameWithoutExtension.removePrefix("ios-v2-")
                fun saved() = SavedApps.read(disk, image) { false }.single { it.info.id == ipa.id }
                if (launchOrbit) {
                    bootBoard(widgetCpu, saved().request(AppOperation.OPEN), scratch, null, true)
                    cache.resolve("qemu/guest.log").copyTo(cache.resolve("scheduled.log"), overwrite = true)
                }
                if (uninstall) {
                    bootBoard(widgetCpu, saved().request(AppOperation.REMOVE), scratch, null)
                    check(SavedApps.read(disk, image) { false }.none { it.info.id == ipa.id })
                }
                val library = IpaLibrary(targetContext.noBackupFilesDir.resolve("ipa"))
                check(library.select(library.items().single { it.info?.id == ipa.id }) { false }.sha256 == ipa.sha256)
            }
        }
    } finally {
        scratch.deleteRecursively()
    }
}

private fun Instrumentation.verifyOrbitUpdate(scratch: File, selected: IpaSelection) {
    val cache = targetContext.cacheDir
    val previous = IpaLibrary(scratch.resolve("previous"))
    cache.resolve("orbit-2.0.ipa").inputStream().use { input ->
        previous.prepare(input, InstallRequest()).use {
            require(it.info.id == selected.id && it.info.release == "2.0" && it.info.build == "2")
            it.save()
        }
    }
    val initial = previous.select(previous.items().single(), true) { false }.copy(openAfterInstall = true)
    bootBoard(null, initial, scratch, null, launchOrbit = true, testLibrary = previous)
    cache.resolve("qemu/guest.log").copyTo(cache.resolve("before-update.log"), overwrite = true)
    val disk = scratch.listFiles()!!.single { it.extension == "state" }
    val image = disk.nameWithoutExtension.removePrefix("ios-v2-")
    fun inventory() = AppInventory(image, SavedApps.read(disk, image) { false })
    fun checkDocument(app: SavedApp) {
        val expected = "Orbit 2.0\n".toByteArray()
        val data = ByteArrayOutputStream()
        val request = InstallRequest()
        SavedApps.documents(disk, app, scratch, request).use {
            check(it.count == 1 && it.bytes == expected.size.toLong())
            it.writeTo(data, request)
        }
        ZipInputStream(data.toByteArray().inputStream()).use {
            check(it.nextEntry?.name == "Documents/Orbit.txt")
            check(it.readBytes().contentEquals(expected))
            check(it.nextEntry == null)
        }
        Log.i("HakiOSMetal", "Orbit document verified, version=${app.info.version} generation=${app.generation}")
    }
    val before = inventory()
    val old = checkNotNull(before.find(selected.id))
    check(old.info.release == "2.0" && old.info.build == "2")
    checkDocument(old)
    val local = IpaLibrary(targetContext.noBackupFilesDir.resolve("ipa"))
    val file = local.items().single { it.info?.id == selected.id }
    val info = checkNotNull(file.info)
    check(info.release == "2.1" && info.build == "3")
    val plan = before.plan(info)
    check(plan.kind == InstallKind.UPDATE)
    val intent = Intent().putInstallPlan(plan)
    val update = local.select(file, true) { false }.copy(openAfterInstall = true, plan = intent.installPlan())
    check(update == selected.copy(plan = plan))
    bootBoard(null, update, scratch, null, launchOrbit = true)
    cache.resolve("qemu/guest.log").copyTo(cache.resolve("installed.log"), overwrite = true)
    cache.resolve("springboard.png").copyTo(cache.resolve("installed.png"), overwrite = true)
    val updated = checkNotNull(inventory().find(selected.id))
    check(updated.info == info && updated.generation > old.generation)
    checkDocument(updated)
    bootBoard(null, null, scratch, selected.id)
    val restored = checkNotNull(inventory().find(selected.id))
    check(restored.info == info && restored.container == updated.container && restored.generation > updated.generation)
    checkDocument(restored)
    Log.i("HakiOSMetal", "Orbit ${old.info.versionText} -> ${restored.info.versionText}, generations " +
        "${old.generation} -> ${updated.generation} -> ${restored.generation}")
}

internal fun Instrumentation.verifyDocumentImport() {
    val launcher = QemuLauncher(targetContext)
    val app = checkNotNull(launcher.installedApps { false }.find("org.hakios.orbit")) {
        "请先安装 Orbit 并保存 iOS 数据。"
    }
    val original = QemuState.path(targetContext.noBackupFilesDir.resolve("ios"), app.image)
    val scratch = Files.createTempDirectory(targetContext.cacheDir.toPath(), "test-board-documents-").toFile()
    val disk = QemuState.path(scratch, app.image)
    val note = "Documents/Orbit.txt"
    val nested = "Documents/归档/空文件"
    fun checkContents(saved: SavedApp, text: String) {
        val data = ByteArrayOutputStream()
        SavedApps.documents(disk, saved, scratch, InstallRequest()).use { it.writeTo(data, InstallRequest()) }
        val names = mutableSetOf<String>()
        ZipInputStream(data.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == note || entry.name == nested) {
                    check(names.add(entry.name))
                    val expected = if (entry.name == note) text else ""
                    check(zip.readBytes().contentEquals(expected.toByteArray()))
                }
            }
        }
        check(names == setOf(note, nested))
        Log.i("HakiOSMetal", "Orbit imported documents verified generation=${saved.generation}")
    }
    try {
        val head = SavedApps.documentTarget(original, app, InstallRequest()).first
        RandomAccessFile(disk, "rw").use { output ->
            output.setLength(QemuState.DISK_BYTES)
            RandomAccessFile(original, "r").use { input ->
                input.seek(head.offset - SavedApps.BLOCK)
                output.seek(input.filePointer)
                val bytes = ByteArray(65536)
                var left = SavedApps.BLOCK + head.size
                while (left > 0) {
                    val n = minOf(left, bytes.size.toLong()).toInt()
                    input.readFully(bytes, 0, n)
                    output.write(bytes, 0, n)
                    left -= n
                }
            }
        }
        fun saved() = SavedApps.read(disk, app.image) { false }.single { it.info.id == app.info.id }
        check(saved() == app)
        for (text in listOf("First import", "Orbit 文档更新")) {
            val data = ByteArrayOutputStream()
            ZipOutputStream(data).use { zip ->
                zip.putNextEntry(ZipEntry(note))
                zip.write(text.toByteArray())
                zip.putNextEntry(ZipEntry(nested))
            }
            DocumentImport.prepare(disk, saved(), scratch, data.toByteArray().inputStream(), InstallRequest()).use {
                check(it.count == 2 && (text == "First import" || it.replaced == 2))
                it.save(disk, InstallRequest())
            }
            checkContents(saved(), text)
        }
        check(saved() == app.copy(generation = app.generation + 2))
        bootBoard(null, null, scratch, app.info.id)
        val restored = saved()
        check(restored.generation > app.generation + 2 && restored.container == app.container)
        checkContents(restored, "Orbit 文档更新")
        check(SavedApps.documentTarget(original, app, InstallRequest()).first == head)
    } finally {
        scratch.deleteRecursively()
    }
}

private fun Instrumentation.bootBoard(widgetCpu: GuestCpu?, ipa: AppAction?, scratch: File, verify: String?, launchOrbit: Boolean = false,
                                      luma: Boolean = false, pause: Boolean = false, interrupt: MetalLossCheck? = null,
                                      recovery: MetalSessionLost? = null, mode: RenderMode = RenderMode.METAL,
                                      launcher: QemuLauncher = QemuLauncher(targetContext), testLibrary: IpaLibrary? = null,
                                      refresh: Boolean = false) {
    val intent = Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val activity = startActivitySync(intent) as MainActivity
    val orbit = if (launchOrbit) OrbitCheck(launcher, targetContext.cacheDir, ipa != null) else null
    val stream = if (luma && interrupt == null) LumaCheck(launcher, targetContext.cacheDir, pause) else null
    val onPause: ((Boolean, Process, MetalVm) -> Unit)? = when {
        interrupt != null -> { paused, vm, metal -> interrupt.disconnect(paused, vm, metal, launcher, scratch) }
        pause -> { paused, _, _ -> checkNotNull(stream).pauseChanged(paused) }
        else -> null
    }
    val capture = targetContext.cacheDir.resolve("springboard.png")
    capture.delete()
    val ready = AtomicBoolean()
    var output: PanelScanout? = null
    var switch: MetalRefreshCheck? = null
    var snapshot: Bitmap? = null
    var frames = 0
    var widgetFrames = 0
    val widgets = widgetCpu != null
    val widgetPixels = if (widgets) IntArray(563 * 300) else null
    val timeout = thread {
        try {
            if (stream != null) {
                stream.waitForResult(ready)
                return@thread
            }
            Thread.sleep(if (widgets) 1_200_000 else 900_000)
            launcher.stop()
        } catch (_: InterruptedException) {
            return@thread
        }
    }
    try {
        val result = launcher.testMetalBoard(widgetCpu, ipa, scratch, verify, luma, onPause, recovery, mode, testLibrary, { status ->
            Log.i("HakiOSMetal", status.text)
            if (status.phase == SessionPhase.READY) {
                check(mode.label in status.text)
                if (ipa is IpaSelection && ipa.openAfterInstall) check("iOS 已接受打开请求" in status.text)
                ready.set(true)
            }
        }) { frame ->
            runOnMainSync {
                output?.pause()
                if (frame == null) return@runOnMainSync
                val view = object : ImageView(activity) {
                    override fun setImageBitmap(bitmap: Bitmap?) {
                        super.setImageBitmap(bitmap)
                        if (bitmap == null || snapshot != null) return
                        frames++
                        if (interrupt != null) {
                            if (ready.get() && interrupt.capture(bitmap)) {
                                snapshot = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                                launcher.checkpointAndPause()
                            }
                            return
                        }
                        if (stream != null) {
                            if (stream.observe(bitmap, frame)) snapshot = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                            return
                        }
                        if (!ready.get()) return
                        if (widgetPixels != null) {
                            widgetFrames = if (hasWidgetContent(bitmap, widgetPixels)) widgetFrames + 1 else 0
                            if (widgetFrames < 3) return
                        }
                        if (orbit != null) {
                            if (!orbit.inspect(bitmap)) return
                        } else if (frames < 3 || !hasIcons(bitmap)) return
                        snapshot = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                        if (widgets) Log.i("HakiOSMetal", "Weather and Calendar content visible at frame $frames")
                        if (refresh) {
                            switch = MetalRefreshCheck(this, frame, checkNotNull(output), launcher).also { it.run() }
                        } else launcher.closeAfterSave()
                    }
                }
                activity.setContentView(view)
                output = PanelScanout(mode, frame, view, launcher::setScanout).also { it.resume() }
            }
        }
        runOnMainSync { output?.pause() }
        stream?.verify()
        if (refresh) checkNotNull(switch).verify()
        val image = checkNotNull(snapshot) {
            if (orbit != null) "Orbit 测试停在 ${orbit.step}。$result"
            else if (widgets && ready.get()) "未检测到连续三帧完整小组件，请检查 guest.log 中的扩展启动记录。$result" else result
        }
        capture.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        Log.i("HakiOSMetal", "SpringBoard ${image.width}x${image.height}, $frames frames, $result")
        check(result == "已保存 iOS 数据") { result }
        val serial = targetContext.cacheDir.resolve("qemu/guest.log")
        if (orbit != null) {
            check(serial.useLines { it.any { line -> "Successfully spawned Orbit[" in line && "UIKitApplication:org.hakios.orbit[" in line } })
            check(serial.useLines { it.none { line -> "userabort: Orbit[" in line } })
        }
        if (ipa is SavedAppAction) {
            val expected = when (ipa.operation) {
                AppOperation.OPEN -> "apk-install: open-requested ${ipa.id} result=10"
                AppOperation.REMOVE -> "apk-install: removed ${ipa.id} result=8"
            }
            check(serial.useLines { it.any { line -> line == expected } })
            check(serial.useLines { it.none { line -> line.startsWith("apk-ipa: received ") } })
        }
        if (ipa is IpaSelection) {
            val verified = serial.useLines { lines ->
                lines.any { it.startsWith("apk-ipa: received ") && it.endsWith("sha256=" + ipa.sha256) }
            }
            check(verified) { "iOS 接收的 IPA 摘要不匹配。" }
            if (ipa.install) {
                val expected = if (ipa.openAfterInstall) "apk-install: registered-open-requested ${ipa.id} result=11"
                    else "apk-install: registered ${ipa.id} result=1"
                check(serial.useLines { lines -> lines.count { it == expected } == 1 }) { "未确认 iOS 应用操作。" }
            }
        }
        if (mode == RenderMode.SOFTWARE) {
            val args = serial.useLines { lines -> lines.first { it.startsWith("cmdline: ") }.split(' ') }
            check("fb_hz=30" in args && args.none { it.startsWith("hk_reims=") } && "gl=1" !in args && "apk_gpu_events=1" !in args)
            if (BuildConfig.GUEST_GPU) {
                check("gl=0" in args && "apk_gpu_events=0" in args)
                check(serial.useLines { lines -> lines.any { "gl=0: CoreAnimation keeps its software renderer" in it } })
            }
        }
        if (verify != null) {
            check(serial.useLines { lines ->
                lines.filter { it.startsWith("apk-install: ") }.toList() == listOf("apk-install: restored $verify")
            })
            check(serial.useLines { it.none { line -> line.startsWith("apk-ipa: received ") } })
        }
        if (widgets) {
            var createdSurface = false
            val aborts = listOf("userabort: chronod[", "userabort: WeatherWidget[", "userabort: CalendarWidget",
                "userabort: sleepd[", "userabort: geod[", "userabort: navd[")
            targetContext.cacheDir.resolve("qemu/guest.log").forEachLine { line ->
                if ("MiniIOSurface: chronod[" in line) createdSurface = true
                check(aborts.none { it in line }) { "小组件进程异常退出。\n${line.take(512)}" }
            }
            check(createdSurface) {
                "未确认小组件服务正常绘制，请检查 guest.log 和系统盘中的 RenderBox 着色器。"
            }
        }
    } catch (loss: MetalSessionLost) {
        if (interrupt == null) throw loss
        runOnMainSync { output?.pause() }
        interrupt.retry(this, activity, loss, checkNotNull(snapshot), launcher.readiness().renderMode(false))
    } finally {
        timeout.interrupt()
        runOnMainSync {
            switch?.stop()
            orbit?.stop()
            stream?.stop()
            output?.pause()
            activity.finish()
        }
    }
}

private fun hasWidgetContent(bitmap: Bitmap, pixels: IntArray): Boolean {
    if (bitmap.width != 563 || bitmap.height != 1218) return false
    bitmap.getPixels(pixels, 0, 563, 0, 50, 563, 300)
    val top = (0..80).firstOrNull { y ->
        val pixel = pixels[y * 563 + 415]
        minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) > 230
    } ?: return false
    var sky = 0
    var weatherText = 0
    var weekday = 0
    var date = 0
    var agenda = 0
    var agendaEnd = 0
    for (y in 33 until 187 step 2) {
        for (x in 68 until 233 step 2) {
            val pixel = pixels[(top + y) * 563 + x]
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            if (b - r > 55 && b - g > 20) sky++
            if (y in 71..149 && r > 145 && g > 155 && b > 170) weatherText++
        }
    }
    if (sky < 4500 || weatherText < 55) return false
    for (y in 17 until 185 step 2) {
        for (x in 316 until 466 step 2) {
            val pixel = pixels[(top + y) * 563 + x]
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            if (y < 51 && r > 165 && r - g > 75 && r - b > 55) weekday++
            if (y in 51..101 && maxOf(r, g, b) < 110) date++
            if (y >= 115 && r in 90..212 && abs(r - g) < 18) {
                agenda++
                if (x >= 432) agendaEnd++
            }
        }
    }
    return weekday >= 18 && date >= 20 && agenda >= 75 && agendaEnd >= 12
}

private fun hasIcons(bitmap: Bitmap): Boolean {
    val colors = mutableSetOf<Int>()
    var colored = 0
    for (y in 0 until bitmap.height step 6) {
        for (x in 0 until bitmap.width step 6) {
            val pixel = bitmap.getPixel(x, y)
            val green = Color.green(pixel)
            if (abs(Color.red(pixel) - green) + abs(green - Color.blue(pixel)) > 24) {
                colored++
                colors.add(pixel)
            }
        }
    }
    return colored * 36 > bitmap.width * bitmap.height / 30 && colors.size > 128
}
