package com.hakios.vm

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal class UnsupportedMetalDevice(detail: String) : IllegalStateException(detail)

internal class MetalVm(val directory: File, val memory: MetalMemory, val alive: () -> Boolean) {
    fun hasCompletions() = directory.resolve("bridge.log").useLines { lines ->
        lines.any { it.startsWith("reims vm wake=") }
    }
}

internal class MetalHost private constructor(private val directory: File, private val libraries: File, private val nativeVm: Boolean) : AutoCloseable {
    val socket = directory.resolve("gpu.sock")
    private val log = directory.resolve("host.log")
    private val host = start("libhakios_metal_host.so", log, socket.absolutePath)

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
            if (socket.exists() && log.useLines { lines -> lines.any { it.contains("listening on ${socket.absolutePath}") } })
                return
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

    private fun stop(child: Process) {
        if (!child.isAlive) return
        child.destroy()
        try {
            if (!child.waitFor(3, TimeUnit.SECONDS)) {
                child.destroyForcibly()
                child.waitFor(1, TimeUnit.SECONDS)
            }
        } catch (interrupted: InterruptedException) {
            child.destroyForcibly()
            Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        stop(host)
        log.useLines { lines ->
            lines.filterNot { it.contains("rt-diag") }.take(30).forEach { Log.i("HakiOSMetal", it.take(1024)) }
        }
    }

    private fun <T> runBridge(verifySessions: Boolean, action: (MetalVm) -> T): T {
        val trace = directory.resolve("bridge.log")
        val bridge = start("libhakios_metal_check.so", trace, socket.absolutePath, "--vm")
        val alive = { host.isAlive && bridge.isAlive }
        try {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (alive() && SystemClock.elapsedRealtime() < deadline) {
                val ready = trace.useLines { it.firstOrNull { line -> line.startsWith("reims vm ready ") } }
                if (ready != null) {
                    val memory = MetalMemory.parse(ready)
                    memory.checkFiles(directory)
                    val result = action(MetalVm(directory, memory, alive))
                    if (verifySessions) {
                        check(alive() && MetalMemory.verifiedSessions(trace.readLines())) {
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
            trace.useLines { lines -> lines.take(48).forEach { Log.i("HakiOSMetal", it.take(512)) } }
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
