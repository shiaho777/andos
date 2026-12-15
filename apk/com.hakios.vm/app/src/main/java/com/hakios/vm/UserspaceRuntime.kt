package com.hakios.vm

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.TimeUnit

internal object UserspaceRuntime {
    private const val TAG = "HakiOSUserspace"
    private const val WINDOW = "/Library/HakiOS/HakiOSWindow.dylib"
    private const val CACHE = "System/Cryptexes/OS/System/Library/Caches/com.apple.dyld/"
    private val cacheFile = Regex("""dyld_shared_cache_arm64(?:\.\d+(?:\.dyld(?:data|linkedit))?)?""")

    private val fonts = setOf(
        "System/Library/Fonts/CoreUI/SFUI.ttf",
        "System/Library/Fonts/Core/Helvetica.ttc",
        "System/Library/Fonts/LanguageSupport/PingFang.ttc"
    )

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
        val work = storage.start(persistent)
        val index = context.assets.open("userspace/index.json").bufferedReader().use { JSONObject(it.readText()) }
        check(index.optString("windowFormat") == "rgba-v2" && index.optString("windowInput") == "input-v3" &&
            index.optString("windowDefaults") == "plist-v1") {
            "窗口运行库版本过旧，请使用 tools/userspace/build.py 重新构建。"
        }
        progress("正在核对用户空间运行时与系统镜像…")
        val image = SystemImage(disk)
        check(image.sha256 == index.getString("image")) { "与构建时的镜像不匹配，请使用相同的 system.apfs。" }
        val files = index.getJSONArray("files")
        check((0 until files.length()).map { files.getJSONObject(it).getString("name") }.containsAll(fonts)) {
            "运行时缺少 UIKit 字体索引，请使用新版 tools/userspace/build.py 重新构建。"
        }
        val bytes = (0 until files.length()).sumOf { files.getJSONObject(it).getLong("size") }
        check(context.noBackupFilesDir.usableSpace >= bytes + (128L shl 20)) { "用户空间自检需要约 2.7 GiB 临时空间。" }
        val root = work.resolve("root")
        try {
            check(root.resolve("private/var/tmp").mkdirs() && root.resolve("usr/bin").mkdirs())
            context.assets.open("userspace/probe").use { input ->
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
                    library.unpackDeveloper(root, store, requireNotNull(choice), app)
                } else {
                    val digest = index.getString(app.title.lowercase())
                    context.assets.open("userspace/${app.title}.ipa").use { input ->
                        library.prepare(input, InstallRequest()).use { pending ->
                            if (choice == null) pending.unpackForUserspace(root, app.bundle, digest)
                            else pending.unpackImported(root, store, choice, digest)
                        }
                    }
                }
                if (choice != null) Log.i(TAG, "Imported ${choice.id} verified ${choice.sha256}")
                executable
            }
            check(context.noBackupFilesDir.usableSpace >= bytes + (128L shl 20)) {
                "解压应用后空间不足，请再留出约 2.7 GiB。"
            }
            RandomAccessFile(disk, "r").use { source ->
                UserspaceCache(source).use { cache ->
                    for (i in 0 until files.length()) {
                        progress("准备 iOS 16.5 系统库和字体 · ${i + 1}/${files.length()}")
                        val info = files.getJSONObject(i)
                        val name = info.getString("name")
                        require(name == "usr/lib/dyld" || name in fonts ||
                            name.startsWith(CACHE) && cacheFile.matches(name.removePrefix(CACHE)))
                        val file = root.resolve(name)
                        file.parentFile!!.mkdirs()
                        val reads = info.getJSONArray("reads")
                        cache.unpack(file, info.getLong("offset"), info.getLong("length"), info.getInt("size"),
                            info.getString("sha256"), IntArray(reads.length()) { reads.getInt(it) })
                        val slides = info.getJSONArray("slides")
                        if (slides.length() > 0) RandomAccessFile(file, "rw").use { mapped ->
                            for (j in 0 until slides.length()) {
                                val slide = slides.getJSONArray(j)
                                cache.rebase(mapped, slide.getLong(0), slide.getLong(1), slide.getInt(2))
                            }
                        }
                    }
                }
            }
            image.checkUnchanged()
            progress("正在运行 ARM64 程序，验证动态链接、文件和线程通信…")
            val token = UUID.randomUUID().toString()
            execute(kernel, work, root, "/usr/bin/probe", token,
                listOf("dyld + libSystem OK", "BSD file roundtrip OK", "pthread + Mach IPC OK $token"))
            return executables.mapValues { (app, executable) ->
                progress("正在启动 ${app.title} 的 UIKit 窗口…")
                val request = UUID.randomUUID().toString()
                val expected = buildList {
                    if (app == WindowApp.ATLAS) {
                        add("NSBundle + JSON OK")
                        add("Objective-C + NSOperationQueue OK")
                        add("Foundation report OK $request")
                    }
                    add("UIKit window ${app.bundle} ${app.viewport} OK $request")
                    repeat(if (app.sample) 4 else 1) { add("UIKit frame $it OK") }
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
                WindowStream(root.resolve("private/var/tmp/window.rgba"), app).use { stream ->
                    execute(kernel, work, root, executable, request, expected, app.viewport) { process ->
                        WindowFrames(app, process, stream).run(panel, verifyMotion)
                        progress("正在退出 ${app.title}…")
                    }
                }
                when (app) {
                    WindowApp.ATLAS -> atlasReport(root, request)
                    WindowApp.ORBIT -> "${app.width / 2} × ${app.height / 2} 点 · 已验证入轨和返回"
                    else -> if (persistent != null) "应用写入主目录的文件已保留。" else
                        "${app.width / 2} × ${app.height / 2} 点 · 已验证首帧和退出"
                }
            }
        } finally {
            storage.finish(persistent)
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
        val command = mutableListOf(kernel.absolutePath, "--root", root.absolutePath)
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
            check(process.exitValue() == 0 && matched == expected) {
                "$name 自检未通过（退出码 ${process.exitValue()}），请查看 $TAG 日志。"
            }
        } catch (error: Exception) {
            if (log.isFile && log.useLines { lines -> lines.take(32).any { it == "HakiOS preferences unavailable" } }) {
                throw IllegalStateException("无法读写应用偏好设置，请检查存储空间或文件是否损坏。", error)
            }
            if (log.isFile) log.useLines { lines -> lines.take(32).forEach { Log.w(TAG, it.take(256)) } }
            throw error
        } finally {
            if (process.isAlive && !process.waitFor(1, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
            }
        }
    }
}
