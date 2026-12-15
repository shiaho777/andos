package com.hakios.vm

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal class UnsupportedMetalDevice(detail: String) : IllegalStateException(detail)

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

internal class MetalVm(val directory: File, val memory: MetalMemory, val failure: () -> String?) {
    fun hasCompletions() = directory.resolve("bridge.log").useLines { lines ->
        lines.any { it.startsWith("reims vm wake=") }
    }
}

internal class MetalHost private constructor(private val directory: File, private val libraries: File, private val nativeVm: Boolean) : AutoCloseable {
    val socket = directory.resolve("gpu.sock")
    private val log = directory.resolve("host.log")
    private val host = start("libhakios_metal_host.so", log, socket.absolutePath)
    private var ready = false

    private fun start(name: String, output: File, vararg arguments: String): Process =
        ProcessBuilder(libraries.resolve(name).absolutePath, *arguments)
            .directory(directory)
            .redirectErrorStream(true)
            .redirectOutput(output)
            .apply {
                environment()["LD_LIBRARY_PATH"] = libraries.absolutePath
                environment()["HOME"] = directory.absolutePath
                environment()["TMPDIR"] = directory.absolutePath
                if (nativeVm && name == "libhakios_metal_host.so")
                    environment()["HAKIOS_REIMS_REGION"] = directory.resolve("metal-data").absolutePath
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
        if (host.isAlive) error("Vulkan 设备初始化超时。")
        log.useLines { lines ->
            val reason = lines.firstOrNull { it.contains("below the runtime's floor") }
            if (reason != null) {
                val features = Regex("""VkPhysicalDevice\w+\.(\w+)""").findAll(reason)
                    .map { it.groupValues[1] }.take(3).joinToString("、")
                throw UnsupportedMetalDevice(if (features.isBlank()) "设备未达到 Vulkan 后端的运行要求。"
                    else "Vulkan 驱动缺少所需特性，包括 $features。")
            }
        }
        error("无法创建 Vulkan 设备。")
    }

    private fun checkOffscreen(context: Context) {
        val shader = directory.resolve("check.metallib")
        context.assets.open("reims/check.metallib").use { input ->
            shader.outputStream().use { input.copyTo(it) }
        }
        val output = directory.resolve("check.log")
        val checker = start("libhakios_metal_check.so", output, socket.absolutePath, shader.absolutePath)
        try {
            check(checker.waitFor(60, TimeUnit.SECONDS)) { "Metal 计算或绘制超时。" }
            val result = output.readText()
            Log.i("HakiOSMetal", result)
            check(host.isAlive && checker.exitValue() == 0) {
                "Metal 命令提交或回读失败。"
            }
        } finally {
            stop(checker)
        }
    }

    private fun stop(child: Process, seconds: Long = 3): Int? {
        if (!child.isAlive) return child.exitValue()
        child.destroy()
        try {
            if (child.waitFor(seconds, TimeUnit.SECONDS)) return child.exitValue()
            child.destroyForcibly()
            child.waitFor(1, TimeUnit.SECONDS)
        } catch (interrupted: InterruptedException) {
            child.destroyForcibly()
            Thread.currentThread().interrupt()
        }
        return null
    }

    override fun close() {
        val status = stop(host, 10)
        log.useLines { lines ->
            val trace = lines.filterNot { it.contains("rt-diag") }
            if (!ready) {
                trace.take(30).forEach { Log.i("HakiOSMetal", it.take(1024)) }
                return@useLines
            }
            var count = 0
            checkMetalShutdown(status, trace.onEach {
                if (count++ < 30 || it.startsWith(RELEASED) || it.startsWith("gpu-host: quiesced (") ||
                    it.startsWith("gpu-host: shutdown timeout:")) Log.i("HakiOSMetal", it.take(1024))
            })
        }
    }

    private fun <T> runBridge(verifySessions: Boolean, action: (MetalVm) -> T): T {
        val trace = directory.resolve("bridge.log")
        val bridge = start("libhakios_metal_check.so", trace, socket.absolutePath, "--vm")
        fun failure(): String? = when {
            !host.isAlive -> "Vulkan 宿主提前退出（退出码 ${host.exitValue()}）。"
            !bridge.isAlive -> trace.useLines { metalBridgeError(it) }
            else -> null
        }
        try {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (SystemClock.elapsedRealtime() < deadline) {
                failure()?.let { error(it) }
                val ready = trace.useLines { it.firstOrNull { line -> line.startsWith("reims vm ready ") } }
                if (ready != null) {
                    val memory = MetalMemory.parse(ready)
                    memory.checkFiles(directory)
                    val result = action(MetalVm(directory, memory, ::failure))
                    failure()?.let { error(it) }
                    if (verifySessions) {
                        check(MetalMemory.verifiedSessions(trace.readLines(), log.readLines())) {
                            "Metal 多进程队列、共享事件或资源回收验证失败。"
                        }
                    }
                    return result
                }
                Thread.sleep(25)
            }
            error("无法连接虚拟机和 Vulkan 宿主。")
        } finally {
            stop(bridge)
            trace.useLines { lines ->
                lines.forEachIndexed { index, line ->
                    if (line.startsWith("reims rpc failure=") || line.startsWith("HakiOS Metal check failed:"))
                        Log.e("HakiOSMetal", line.take(512))
                    else if (index < 48) Log.i("HakiOSMetal", line.take(512))
                }
            }
        }
    }

    companion object {
        fun verify(context: Context) = withHost(context, false) { it.checkOffscreen(context) }

        fun <T> withVm(context: Context, verifySessions: Boolean, action: (MetalVm) -> T): T =
            withHost(context, true) { it.runBridge(verifySessions, action) }

        private fun <T> withHost(context: Context, nativeVm: Boolean, action: (MetalHost) -> T): T {
            check(BuildConfig.METAL_HOST) { "此构建未包含 Metal 宿主。" }
            val directory = Files.createTempDirectory(context.cacheDir.toPath(), "metal-").toFile()
            try {
                return MetalHost(directory, File(context.applicationInfo.nativeLibraryDir), nativeVm).use { session ->
                    session.awaitReady()
                    action(session)
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}
