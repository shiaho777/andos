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
    private const val CACHE = "System/Cryptexes/OS/System/Library/Caches/com.apple.dyld/"
    private val cacheFile = Regex("""dyld_shared_cache_arm64(?:\.\d+(?:\.dyld(?:data|linkedit))?)?""")

    private val fonts = setOf(
        "System/Library/Fonts/CoreUI/SFUI.ttf",
        "System/Library/Fonts/Core/Helvetica.ttc",
        "System/Library/Fonts/LanguageSupport/PingFang.ttc"
    )

    fun verify(context: Context, disk: File, panel: AtlasPanel?, progress: (String) -> Unit): String {
        check(BuildConfig.USERSPACE) { "此构建未包含用户空间运行时。" }
        val kernel = File(context.applicationInfo.nativeLibraryDir, "libhakios_userspace.so")
        check(kernel.canExecute()) { "需要 ARM64 用户空间运行时。" }
        val work = context.noBackupFilesDir.resolve("userspace-probe")
        check(work.deleteRecursively()) { "无法清理上次自检文件。" }
        val index = context.assets.open("userspace/index.json").bufferedReader().use { JSONObject(it.readText()) }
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
            val library = IpaLibrary(work.resolve("packages"))
            val atlas = context.assets.open("userspace/Atlas.ipa").use { input ->
                library.prepare(input, InstallRequest()).use { pending ->
                    pending.unpackForUserspace(root, "org.hakios.atlas", index.getString("atlas"))
                }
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
            progress("正在运行 Atlas，验证 Foundation、UIKit 绘制和按钮响应…")
            val request = UUID.randomUUID().toString()
            execute(kernel, work, root, atlas, request,
                listOf("NSBundle + JSON OK", "Objective-C + NSOperationQueue OK", "Foundation report OK $request",
                    "UIKit frame 0 OK", "UIKit frame 1 OK", "UIKit frame 2 OK", "UIKit frame 3 OK")) { process ->
                AtlasFrames(process, root.resolve("private/var/tmp/Atlas")).run(panel)
                progress("正在退出 Atlas 并清理临时文件…")
            }
            val file = root.resolve("private/var/tmp/Atlas/report.json")
            check(file.isFile && file.length() in 1..4096) { "未收到 Atlas 运行结果。" }
            val report = JSONObject(file.readText())
            val route = report.getString("route")
            val meters = report.getInt("meters")
            check(report.getString("request") == request && report.getString("bundle") == "org.hakios.atlas" &&
                route == "江湾 → 竹林 → 山顶" && meters == 4150) { "Atlas 运行结果与本次请求不符。" }
            return "$route · $meters 米"
        } finally {
            if (!work.deleteRecursively()) Log.w(TAG, "Temporary files remain")
        }
    }

    private fun execute(kernel: File, work: File, root: File, executable: String, token: String,
                        expected: List<String>, interact: ((Process) -> Unit)? = null) {
        val name = executable.substringAfterLast('/')
        val log = work.resolve("probe.log")
        val process = ProcessBuilder(kernel.absolutePath, "--root", root.absolutePath, executable, token)
            .directory(work).redirectErrorStream(true).redirectOutput(log).start()
        try {
            process.outputStream.use { interact?.invoke(process) }
            check(process.waitFor(30, TimeUnit.SECONDS)) { "$name 运行超时。" }
            val lines = log.useLines { it.take(128).map { line -> line.take(256) }.toList() }
            lines.forEach { Log.i(TAG, it) }
            check(process.exitValue() == 0 && lines.filter { it in expected } == expected) {
                "$name 自检未通过（退出码 ${process.exitValue()}），请查看 $TAG 日志。"
            }
        } finally {
            if (process.isAlive && !process.waitFor(1, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
            }
        }
    }
}
