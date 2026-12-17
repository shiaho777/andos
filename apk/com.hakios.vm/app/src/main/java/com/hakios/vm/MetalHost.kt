package com.hakios.vm

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal open class MetalStartFailure(detail: String, cause: Throwable? = null) : IllegalStateException(detail, cause)
internal class UnsupportedMetalDevice(detail: String) : MetalStartFailure(detail)
internal class MetalDisconnected(detail: String) : IllegalStateException(detail)

private const val RELEASED = "gpu-host: device released"
private const val QUIESCED = "gpu-host: quiesced (clean)"

internal fun checkMetalShutdown(status: Int?, lines: Sequence<String>) {
    val events = lines.filter { it.startsWith(RELEASED) || it.startsWith("gpu-host: quiesced (") }.take(3).toList()
    check(status != null) { "Vulkan 宿主未能按时退出，已强制停止。" }
    check(status == 0) { "Vulkan 宿主退出异常（退出码 $status）。" }
    check(events == listOf(RELEASED, QUIESCED)) {
        "Vulkan 宿主未确认设备释放和正常退出，请检查日志并更新 Metal 运行时。"
    }
}

internal fun checkAbandonedEvents(lines: List<String>, clients: Set<String>) {
    val release = "gpu-host: shutdown: releasing ${clients.size} shared event ports"
    val start = lines.indexOf(release)
    val end = lines.indexOf(RELEASED)
    check(clients.isNotEmpty() && start >= 0 && start < end && lines.count { it == release } == 1) {
        "宿主未在设备退出前释放遗留的共享事件。"
    }
    val contexts = mutableSetOf<String>()
    for (client in clients) {
        val pending = Regex("""gpu-host: context ([1-9]\d*): deferring close client=$client queues=1 blocks=3""")
        val context = lines.mapNotNull { pending.matchEntire(it)?.groupValues?.get(1) }.singleOrNull()
        check(context != null && contexts.add(context) && lines.indexOfFirst(pending::matches) < start) {
            "客户端 $client 未保留等待中的 GPU 上下文。"
        }
        val done = "gpu-host: context $context: deferred close completed client=$client"
        check(lines.count { it == done } == 1 && lines.indexOf(done) in (start + 1) until end) {
            "客户端 $client 的 GPU 上下文未在共享事件释放后回收。"
        }
    }
}

internal fun metalBridgeError(lines: Sequence<String>): String {
    val line = lines.firstOrNull { it.startsWith("reims rpc failure=") }
    return when (line?.substringAfter("failure=")?.substringBefore(' ')) {
        "send_timeout" -> "向 Vulkan 宿主发送请求超时。"
        "reply_timeout" -> "等待 Vulkan 宿主回复超时。"
        "closed" -> "Vulkan 宿主关闭了通信连接。"
        "truncated", "length" -> "Vulkan 宿主回复不完整或长度错误。"
        "send", "receive" -> "与 Vulkan 宿主收发数据失败。"
        else -> "Metal 通信进程提前退出。"
    }
}

internal class MetalVm(val directory: File, val memory: MetalMemory, val failure: () -> String?,
                       val control: MetalBridgeControl, val host: Process, val bridge: Process) {
    fun hasCompletions() = directory.resolve("bridge.log").useLines { lines ->
        lines.any { it.startsWith("reims vm wake=") }
    }
}

internal class MetalCacheStats {
    var translated = 0L
        private set
    var loaded = 0L
        private set
    var records = 0L
        private set
    var written = 0L
        private set

    fun observe(line: String) {
        if (!line.startsWith("reims-vgpu: degradation counts: ")) return
        for (field in line.substringAfter("counts: ").split(", ")) {
            val count = field.substringAfter(' ').toLongOrNull() ?: continue
            if (count < 0) continue
            when (field.substringBefore(' ')) {
                "rt-translations" -> translated += count
                "rt-translations-loaded" -> loaded += count
                "rt-render-records-read" -> records += count
                "rt-cache-bytes-written" -> written += count
            }
        }
    }

    override fun toString() = "translated=$translated loaded=$loaded renderRecords=$records writtenBytes=$written"
}

internal class MetalHost private constructor(
    private val directory: File,
    private val libraries: File,
    private val nativeVm: Boolean,
    private val cache: File
) : AutoCloseable {
    private val cacheStats = MetalCacheStats()
    val socket = directory.resolve("gpu.sock")
    private val log = directory.resolve("host.log")
    private val host = start("libhakios_metal_host.so", log, socket.absolutePath)
    private var hostPid: Int? = null
    private var ready = false
    private val abandoned = mutableSetOf<String>()

    private fun start(name: String, output: File, vararg arguments: String): Process =
        ProcessBuilder(libraries.resolve(name).absolutePath, *arguments)
            .directory(directory)
            .apply {
                if (arguments.lastOrNull() == "--vm") {
                    redirectError(output)
                    environment()["HAKIOS_REIMS_PAUSE"] = "1"
                    environment()["HAKIOS_REIMS_WATCH"] = "2"
                } else {
                    redirectErrorStream(true)
                    redirectOutput(output)
                }
                environment()["LD_LIBRARY_PATH"] = libraries.absolutePath
                environment()["HOME"] = directory.absolutePath
                environment()["TMPDIR"] = directory.absolutePath
                if (name == "libhakios_metal_host.so") {
                    if (cache.mkdirs() || cache.isDirectory)
                        environment()["HAKIOS_REIMS_CACHE"] = cache.absolutePath
                    if (nativeVm) environment()["HAKIOS_REIMS_REGION"] = directory.resolve("metal-data").absolutePath
                }
            }.start()

    private fun awaitReady() {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        while (host.isAlive && SystemClock.elapsedRealtime() < deadline) {
            if (socket.exists() && log.useLines { lines -> lines.any { it.contains("listening on ${socket.absolutePath}") } }) {
                ready = true
                return
            }
            Thread.sleep(50)
        }
        if (host.isAlive) throw MetalStartFailure("Vulkan 设备初始化超时。")
        log.useLines { lines ->
            val reason = lines.firstOrNull { it.contains("below the runtime's floor") }
            if (reason != null) {
                val features = Regex("""VkPhysicalDevice\w+\.(\w+)""").findAll(reason)
                    .map { it.groupValues[1] }.take(3).joinToString("、")
                throw UnsupportedMetalDevice(if (features.isBlank()) "设备未达到 Vulkan 后端的运行要求。"
                    else "Vulkan 驱动缺少所需特性，包括 $features。")
            }
        }
        throw MetalStartFailure("无法创建 Vulkan 设备。")
    }

    private fun checkOffscreen(context: Context) {
        val shader = directory.resolve("check.metallib")
        context.assets.open("reims/check.metallib").use { input ->
            shader.outputStream().use { input.copyTo(it) }
        }
        runCheck(shader.absolutePath)
    }

    private fun runCheck(argument: String): String {
        val output = directory.resolve("check.log")
        val checker = start("libhakios_metal_check.so", output, socket.absolutePath, argument)
        try {
            check(checker.waitFor(60, TimeUnit.SECONDS)) { "Metal 计算或绘制超时。" }
            val result = output.readText()
            Log.i("HakiOSMetal", result)
            check(host.isAlive && checker.exitValue() == 0) {
                "Metal 命令提交或回读失败。"
            }
            return result
        } finally {
            stop(checker)
        }
    }

    private fun abandonEvents() {
        val message = Regex("""reims: abandoned event name=([1-9]\d*) client=([1-9]\d*) waiting for 19 at 7""")
        val names = mutableSetOf<String>()
        repeat(2) {
            val match = message.find(runCheck("--abandon-event"))
            check(match != null && names.add(match.groupValues[1]) && abandoned.add(match.groupValues[2])) {
                "未创建独立等待的共享事件。"
            }
        }
    }

    private fun stop(child: Process, seconds: Long = 3, pid: Int? = null): Int? {
        if (!child.isAlive) return child.exitValue()
        child.destroy()
        try {
            if (child.waitFor(seconds, TimeUnit.SECONDS)) return child.exitValue()
            child.destroyForcibly()
            if (!child.waitFor(1, TimeUnit.SECONDS) && pid != null) {
                val name = if (child === host) "libhakios_metal_host.so" else "libhakios_metal_check.so"
                val proc = File("/proc/$pid")
                val owned = runCatching {
                    val parent = proc.resolve("status").useLines { lines ->
                        lines.first { it.startsWith("PPid:") }.substringAfter(':').trim().toInt()
                    }
                    parent == Os.getpid() && Files.isSameFile(proc.resolve("cwd").toPath(), directory.toPath()) &&
                        Files.isSameFile(proc.resolve("exe").toPath(), libraries.resolve(name).toPath())
                }.getOrDefault(false)
                if (owned && child.isAlive) {
                    Log.w("HakiOSMetal", "Stopping unresponsive $name pid=$pid")
                    runCatching { Os.kill(pid, OsConstants.SIGKILL) }
                    child.waitFor(2, TimeUnit.SECONDS)
                }
            }
        } catch (interrupted: InterruptedException) {
            child.destroyForcibly()
            Thread.currentThread().interrupt()
        }
        return null
    }

    override fun close() {
        val status = stop(host, 10, hostPid)
        log.useLines { lines ->
            val trace = lines.filterNot { it.contains("rt-diag") }
            if (!ready) {
                trace.take(30).forEach { Log.i("HakiOSMetal", it.take(1024)) }
                return@useLines
            }
            var count = 0
            checkMetalShutdown(status, trace.onEach {
                cacheStats.observe(it)
                if (count++ < 30 || it.startsWith(RELEASED) || it.startsWith("gpu-host: quiesced (") ||
                    it.startsWith("gpu-host: shutdown timeout:")) Log.i("HakiOSMetal", it.take(1024))
            })
        }
        Log.i("HakiOSMetal", "shader cache $cacheStats")
        if (abandoned.isNotEmpty()) checkAbandonedEvents(log.readLines(), abandoned)
    }

    private fun <T> runBridge(verifySessions: Boolean, dualPlayback: Boolean, action: (MetalVm) -> T): T {
        val trace = directory.resolve("bridge.log")
        val bridge = try {
            start("libhakios_metal_check.so", trace, socket.absolutePath, "--vm")
        } catch (error: java.io.IOException) {
            throw MetalStartFailure("无法启动 Metal 通信进程。", error)
        }
        fun failure(): String? = when {
            !host.isAlive -> "Vulkan 宿主提前退出（退出码 ${host.exitValue()}）。"
            !bridge.isAlive -> trace.useLines { metalBridgeError(it) }
            else -> null
        }
        val control = MetalBridgeControl(bridge.inputStream, bridge.outputStream, ::failure)
        try {
            val memory = control.connect()
            hostPid = control.hostPid
            memory.checkFiles(directory)
            val result = action(MetalVm(directory, memory, ::failure, control, host, bridge))
            failure()?.let { throw MetalDisconnected(it) }
            if (verifySessions) {
                check(MetalMemory.verifiedSessions(trace.readLines(), log.readLines(), dualPlayback)) {
                    "Metal 多进程队列、共享事件或资源回收验证失败。"
                }
            }
            return result
        } finally {
            stop(bridge, pid = control.bridgePid)
            check(!bridge.isAlive) { "旧 Metal 通信进程尚未退出，请稍后重试。" }
            trace.useLines { lines ->
                lines.forEachIndexed { index, line ->
                    if (line.startsWith("reims rpc failure=") || line.startsWith("HakiOS Metal check failed:"))
                        Log.e("HakiOSMetal", line.take(512))
                    else if (index < 48 || (verifySessions && line.startsWith("reims AVC ")))
                        Log.i("HakiOSMetal", line.take(512))
                }
            }
        }
    }

    companion object {
        fun verify(context: Context, testPendingEvents: Boolean = false) = withHost(context, false) {
            it.checkOffscreen(context)
            if (testPendingEvents) it.abandonEvents()
            it.cacheStats
        }

        fun <T> withVm(context: Context, verifySessions: Boolean, dualPlayback: Boolean = false, action: (MetalVm) -> T): T =
            withHost(context, true) { it.runBridge(verifySessions, dualPlayback, action) }

        private fun <T> withHost(context: Context, nativeVm: Boolean, action: (MetalHost) -> T): T {
            check(BuildConfig.METAL_HOST) { "此构建未包含 Metal 宿主。" }
            val directory = Files.createTempDirectory(context.cacheDir.toPath(), "metal-").toFile()
            try {
                val cache = context.codeCacheDir.resolve("hakios-metal-v9")
                val libraries = File(context.applicationInfo.nativeLibraryDir)
                val session = try {
                    MetalHost(directory, libraries, nativeVm, cache)
                } catch (error: java.io.IOException) {
                    throw MetalStartFailure("无法启动 Vulkan 宿主，请检查安装包中的运行库。", error)
                }
                try {
                    return session.use {
                        try {
                            it.awaitReady()
                        } catch (error: java.io.IOException) {
                            throw MetalStartFailure("无法连接 Vulkan 宿主。", error)
                        }
                        action(it)
                    }
                } catch (failure: MetalDisconnected) {
                    check(!session.host.isAlive) { "旧 Vulkan 宿主尚未退出，请稍后重试。" }
                    throw failure
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}
