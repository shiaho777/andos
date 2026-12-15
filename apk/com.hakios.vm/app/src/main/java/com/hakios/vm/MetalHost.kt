package com.hakios.vm

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal class UnsupportedMetalDevice(detail: String) : IllegalStateException(detail)

internal class MetalHost private constructor(private val directory: File, private val libraries: File) : AutoCloseable {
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

    companion object {
        fun verify(context: Context) {
            check(BuildConfig.METAL_HOST) { "此构建未包含 Metal 宿主。" }
            val directory = Files.createTempDirectory(context.cacheDir.toPath(), "metal-").toFile()
            try {
                MetalHost(directory, File(context.applicationInfo.nativeLibraryDir)).use { session ->
                    session.awaitReady()
                    session.checkOffscreen(context)
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}
