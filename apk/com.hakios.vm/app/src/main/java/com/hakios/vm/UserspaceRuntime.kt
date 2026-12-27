package com.hakios.vm

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.util.UUID
import java.util.concurrent.TimeUnit

internal object UserspaceRuntime {
    private const val TAG = "HakiOSUserspace"
    private const val WINDOW = "/Library/HakiOS/HakiOSWindow.dylib"

    internal fun identity(version: String, build: String, app: WindowApp): String {
        check(version == "16.5" && build == "20F66") { "此运行时需要 iOS 16.5（20F66）。" }
        return """
            machine=iPhone10,3
            board=D22AP
            target_type=D22
            os_version=$version
            os_build=$build
            kern_version=Darwin Kernel Version 22.5.0: HakiOS xnu-8796.121.2/RELEASE_ARM64_T8015
            panel_width=${app.width}
            panel_height=${app.height}
            panel_ppi=326
        """.trimIndent() + "\n"
    }

    fun verify(context: Context, disk: File, panel: WindowPanel?, selected: IpaSelection?,
               verifyMotion: Boolean, progress: (String) -> Unit): Map<WindowApp, String> {
        check(BuildConfig.USERSPACE) { "此构建未包含用户空间运行时。" }
        val catalog = WindowCatalog.load(context)
        val imported = selected?.let { choice ->
            requireNotNull(catalog.singleOrNull { it.bundle == choice.id }) { "当前构建未登记该应用。" }
        }
        if (selected != null && imported != null && !imported.sample) imported.verifyDeveloper(selected)
        require(!verifyMotion || panel == null && imported != null && !imported.sample) {
            "动态画面测试需要指定一个已登记的开发应用。"
        }
        val apps = when {
            panel != null -> {
                require(panel.app in catalog && (panel.app == imported || imported == null && panel.app.sample))
                listOf(panel.app)
            }
            imported != null && !imported.sample -> listOf(imported)
            else -> WindowApp.samples
        }
        val kernel = File(context.applicationInfo.nativeLibraryDir, "libhakios_userspace.so")
        check(kernel.canExecute()) { "需要 ARM64 用户空间运行时。" }
        val storage = UserspaceStorage(context.noBackupFilesDir)
        val persistent = imported?.takeIf { panel != null && !it.sample }
        val index = context.assets.open("userspace/index.json").bufferedReader().use { JSONObject(it.readText()) }
        val identities = apps.associateWith { identity(index.optString("systemVersion"), index.optString("systemBuild"), it) }
        check(index.optString("windowFormat") == BuildConfig.WINDOW_FORMAT &&
            index.optString("windowInput") == BuildConfig.WINDOW_INPUT &&
            index.optString("windowDefaults") == BuildConfig.WINDOW_DEFAULTS) {
            "窗口运行库版本不匹配，请使用 tools/userspace/build.py 重新构建。"
        }
        progress("正在核对用户空间运行时与系统镜像…")
        val startup = panel?.startup ?: InstallRequest()
        val cancelled = { startup.cancelled }
        check(kernel.inputStream().use { IpaTransfer.hash(it, cancelled).hex() } == index.getString("kernel")) {
            "用户空间运行时与构建记录不匹配。"
        }
        val image = SystemImage(disk, cancelled = cancelled)
        check(image.sha256 == index.getString("image")) { "与构建时的镜像不匹配，请使用相同的 system.apfs。" }
        val libraries = UserspaceLibraries(context.cacheDir.resolve("userspace-libraries"), index.getJSONArray("files"), cancelled)
        val work = storage.start(persistent)
        val root = work.resolve("root")
        try {
            check(root.resolve("private/var/tmp").mkdirs() && root.resolve("usr/bin").mkdirs())
            if (panel == null) context.assets.open("userspace/probe").use { input ->
                root.resolve("usr/bin/probe").outputStream().use { input.copyTo(it) }
            }
            val window = root.resolve(WINDOW.removePrefix("/"))
            check(window.parentFile!!.mkdirs())
            context.assets.open("userspace/HakiOSWindow.dylib").use { input ->
                window.outputStream().use { input.copyTo(it) }
            }
            check(window.inputStream().use { IpaTransfer.hash(it) { false }.hex() } == index.getString("window")) {
                "UIKit 窗口运行库与构建记录不匹配。"
            }
            val library = IpaLibrary(work.resolve("packages"))
            val store = IpaLibrary(context.noBackupFilesDir.resolve("ipa"))
            val executables = apps.associateWith { app ->
                val choice = selected?.takeIf { it.id == app.bundle }
                if (choice != null) progress("正在核对导入的 ${app.title}…")
                val executable = if (!app.sample) {
                    library.unpackDeveloper(root, store, requireNotNull(choice), app, startup)
                } else {
                    val digest = index.getString(app.title.lowercase())
                    context.assets.open("userspace/${app.title}.ipa").use { input ->
                        library.prepare(input, startup).use { pending ->
                            if (choice == null) pending.unpackForUserspace(root, app.bundle, digest, startup)
                            else pending.unpackImported(root, store, choice, digest, startup)
                        }
                    }
                }
                if (choice != null) Log.i(TAG, "Imported ${choice.id} verified ${choice.sha256}")
                executable
            }
            libraries.install(disk, root, progress)
            startup.checkActive()
            image.checkUnchanged()
            val config = root.resolve("System/Library/Caches/idroid/identity").toPath()
            Files.createDirectories(config.parent)
            fun configure(app: WindowApp) {
                Files.write(config, identities.getValue(app).toByteArray(), WRITE, CREATE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)
            }
            if (panel == null) {
                configure(apps.first())
                progress("正在验证动态链接、系统版本、文件锁和线程通信…")
                val token = UUID.randomUUID().toString()
                execute(kernel, work, root, "/usr/bin/probe", token,
                    listOf("dyld + libSystem OK", "TASK_DYLD_INFO OK", "iOS 16.5 sysctl OK",
                        "BSD record lock OK", "BSD file roundtrip OK", "pthread + Mach IPC OK $token"))
            }
            return executables.mapValues { (app, executable) ->
                configure(app)
                progress("正在启动 ${app.title} 的 UIKit 窗口…")
                val request = UUID.randomUUID().toString()
                val expected = buildList {
                    if (panel == null && app == WindowApp.ATLAS) {
                        add("NSBundle + JSON OK")
                        add("Objective-C + NSOperationQueue OK")
                        add("Foundation report OK $request")
                    }
                    add("UIKit window ${app.bundle} ${app.viewport} OK $request")
                    repeat(if (panel == null && app.sample) 4 else 1) { add("UIKit frame $it OK") }
                    add("UIKit shutdown OK $request")
                }
                storage.prepareHome(root)
                if (app == WindowApp.ATLAS && panel == null) {
                    progress("正在验证跨进程偏好设置…")
                    for (step in listOf("write", "read", "reset")) {
                        val argument = "defaults-$step:$request"
                        execute(kernel, work, root, executable, argument, listOf("NSUserDefaults OK $argument"), app.viewport)
                    }
                }
                WindowStream(root.resolve("private/var/tmp/window.rgba"), app, extended = true).use { stream ->
                    execute(kernel, work, root, executable, request, expected, app.viewport) { process ->
                        WindowFrames(app, process, stream).run(panel, verifyMotion)
                        progress("正在退出 ${app.title}…")
                    }
                }
                val size = "${app.width / 2} × ${app.height / 2} 点"
                when {
                    persistent != null -> "应用写入主目录的文件已保留。"
                    panel != null -> size
                    app == WindowApp.ATLAS -> atlasReport(root, request)
                    app == WindowApp.ORBIT -> "$size · 已验证入轨和返回"
                    else -> "$size · 已验证首帧和退出"
                }
            }
        } finally {
            try {
                libraries.release()
            } finally {
                storage.finish(persistent)
            }
        }
    }

    private fun atlasReport(root: File, request: String): String {
        val file = root.resolve("private/var/tmp/Atlas/report.json")
        check(file.isFile && file.length() in 1..4096) { "未收到 Atlas 运行结果。" }
        val report = JSONObject(file.readText())
        val route = report.getString("route")
        val meters = report.getInt("meters")
        check(report.getString("request") == request && report.getString("bundle") == "org.hakios.atlas" &&
            route == "江湾 → 竹林 → 山顶" && meters == 4150) { "Atlas 运行结果与本次请求不符。" }
        return "$route · $meters 米"
    }

    private fun execute(kernel: File, work: File, root: File, executable: String, token: String,
                        expected: List<String>, viewport: String? = null, interact: ((Process) -> Unit)? = null) {
        val name = executable.substringAfterLast('/')
        val log = work.resolve("probe.log")
        val command = mutableListOf(kernel.absolutePath, "--root", root.absolutePath, "--panel-port", "0")
        if (viewport != null) {
            command.addAll(listOf("-e", "HAKIOS_VIEWPORT=$viewport", "-e", "DYLD_INSERT_LIBRARIES=$WINDOW",
                "-e", "CFFIXED_USER_HOME=${UserspaceStorage.HOME}"))
        }
        val process = ProcessBuilder(command + listOf(executable, token))
            .directory(work).redirectErrorStream(true).redirectOutput(log).start()
        try {
            process.outputStream.use { interact?.invoke(process) }
            check(process.waitFor(30, TimeUnit.SECONDS)) { "$name 运行超时。" }
            val matched = log.useLines { lines ->
                lines.filter { it in expected }.take(expected.size + 1).toList()
            }
            matched.forEach { Log.i(TAG, it) }
            check(process.exitValue() == 0) { "$name 运行失败（退出码 ${process.exitValue()}）。" }
            check(matched == expected) { "$name 返回的验证结果不完整或顺序有误。" }
        } catch (error: Exception) {
            if (!process.isAlive) {
                val code = process.exitValue()
                Log.w(TAG, "ikernel exit=$code")
                val reason = exitReason(code, probe = viewport == null)
                if (reason != null) throw IllegalStateException(reason, error)
            }
            throw error
        } finally {
            if (process.isAlive && !process.waitFor(1, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
            }
        }
    }

    internal fun exitReason(code: Int, probe: Boolean): String? = when {
        code == 137 -> "进程被强制结束，请检查 Android 可用内存。"
        code == 139 -> "进程访问了无效内存，请检查应用与运行时的兼容性。"
        probe -> when (code) {
            2, 8 -> "无法读取 dyld 映像信息，请核对系统库与运行时版本。"
            3 -> "无法完成 BSD 文件读写测试。"
            in 4..7 -> "线程或 Mach 端口通信测试失败。"
            9 -> "运行时上报的机型或系统版本与 iOS 16.5（20F66）不符。"
            10, 11 -> "无法锁定或释放测试文件。"
            else -> null
        }
        else -> when (code) {
            25 -> "无法创建 UIKit 应用，请检查入口类、委托和窗口尺寸。"
            26 -> "无法设置 UIApplicationDelegate。"
            27, 28 -> "应用委托拒绝了本次启动。"
            29 -> "应用没有可显示的主窗口或根控制器。"
            34 -> "无法读写应用偏好设置，请检查存储空间或文件是否损坏。"
            35 -> "无法建立窗口场景，请检查 SceneDelegate 和场景配置。"
            else -> null
        }
    }
}
