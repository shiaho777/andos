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

    fun verify(context: Context, disk: File, progress: (String) -> Unit) {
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
        val bytes = (0 until files.length()).sumOf { files.getJSONObject(it).getLong("size") }
        check(context.noBackupFilesDir.usableSpace >= bytes + (128L shl 20)) { "用户空间自检需要约 2.7 GiB 临时空间。" }
        val root = work.resolve("root")
        try {
            check(root.resolve("private/var/tmp").mkdirs() && root.resolve("usr/bin").mkdirs())
            context.assets.open("userspace/probe").use { input ->
                root.resolve("usr/bin/probe").outputStream().use { input.copyTo(it) }
            }
            RandomAccessFile(disk, "r").use { source ->
                UserspaceCache(source).use { cache ->
                    for (i in 0 until files.length()) {
                        progress("准备 iOS 16.5 系统库 · ${i + 1}/${files.length()}")
                        val info = files.getJSONObject(i)
                        val name = info.getString("name")
                        require(name == "usr/lib/dyld" || name.startsWith(CACHE) && cacheFile.matches(name.removePrefix(CACHE)))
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
            execute(kernel, work, root)
        } finally {
            if (!work.deleteRecursively()) Log.w(TAG, "Temporary files remain")
        }
    }

    private fun execute(kernel: File, work: File, root: File) {
        val token = UUID.randomUUID().toString()
        val log = work.resolve("probe.log")
        val process = ProcessBuilder(kernel.absolutePath, "--root", root.absolutePath, "/usr/bin/probe", token)
            .directory(work).redirectErrorStream(true).redirectOutput(log).start()
        try {
            check(process.waitFor(30, TimeUnit.SECONDS)) { "用户空间自检超时。" }
            val lines = log.useLines { it.take(128).map { line -> line.take(256) }.toList() }
            lines.forEach { Log.i(TAG, it) }
            val expected = listOf("dyld + libSystem OK", "BSD file roundtrip OK", "pthread + Mach IPC OK $token")
            check(process.exitValue() == 0 && lines.filter { it in expected } == expected) {
                "用户空间自检未通过（退出码 ${process.exitValue()}），请查看 $TAG 日志。"
            }
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
        }
    }
}
