package com.hakios.vm

import android.app.Instrumentation
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.nio.file.Files

internal fun MetalVm.freeze(hostSide: Boolean) {
    val pid = checkNotNull(if (hostSide) control.hostPid else control.bridgePid)
    val proc = File("/proc/$pid")
    val status = proc.resolve("status")
    check(status.readLines().any { it.startsWith("PPid:") && it.substringAfter(':').trim().toInt() == Os.getpid() })
    check(Files.isSameFile(proc.resolve("cwd").toPath(), directory.toPath()))
    check(host.isAlive && bridge.isAlive)
    Os.kill(pid, OsConstants.SIGSTOP)
    val limit = SystemClock.elapsedRealtime() + 2000
    while (!status.readLines().any { it.startsWith("State:") && it.substringAfter(':').trim().startsWith("T") }) {
        check(SystemClock.elapsedRealtime() < limit)
        Thread.sleep(10)
    }
    check(failure() == null)
    Log.i("HakiOSMetal", "Frozen ${if (hostSide) "host" else "bridge"} pid=$pid with both children alive")
}

internal fun Instrumentation.verifyMetalStalls() {
    for (host in listOf(false, true)) {
        lateinit var session: MetalVm
        var elapsed = 0L
        val failure = runCatching {
            MetalHost.withVm(targetContext, false) { metal ->
                session = metal
                metal.control.poll()
                metal.control.setPaused(true)
                metal.control.setPaused(false)
                metal.freeze(host)
                val start = SystemClock.elapsedRealtime()
                try {
                    while (SystemClock.elapsedRealtime() - start < 45_000) {
                        metal.failure()?.let { throw MetalDisconnected(it) }
                        metal.control.poll()
                        Thread.sleep(100)
                    }
                    error("未发现 Metal 通信中断。")
                } finally {
                    elapsed = SystemClock.elapsedRealtime() - start
                }
            }
        }.exceptionOrNull()
        check(failure is MetalDisconnected) { failure.toString() }
        if (host) {
            check("等待 Vulkan 宿主回复超时" in failure.message.orEmpty() && elapsed in 24_000..35_000)
        } else {
            check("长时间无响应" in failure.message.orEmpty() && elapsed in 35_000..40_000)
        }
        check(!session.host.isAlive && !session.bridge.isAlive && !session.directory.exists())
        Log.i("HakiOSMetal", "Stall detected after $elapsed ms, both children gone: ${failure.message}")
    }
}

internal fun Instrumentation.verifyMetalQueueStall() {
    lateinit var session: MetalVm
    var elapsed = 0L
    val failure = runCatching {
        MetalHost.withVm(targetContext, false) { metal ->
            session = metal
            val directory = metal.directory
            val libraries = File(targetContext.applicationInfo.nativeLibraryDir)
            val shader = directory.resolve("check.metallib")
            targetContext.assets.open("reims/check.metallib").use { input ->
                shader.outputStream().use { input.copyTo(it) }
            }
            val gate = directory.resolve("hold-queue")
            check(gate.createNewFile())
            val checker = ProcessBuilder(libraries.resolve("libhakios_metal_check.so").absolutePath,
                directory.resolve("gpu.sock").absolutePath, shader.absolutePath).directory(directory).apply {
                environment()["LD_LIBRARY_PATH"] = libraries.absolutePath
                redirectErrorStream(true)
                redirectOutput(directory.resolve("check.log"))
            }.start()
            try {
                val start = SystemClock.elapsedRealtime()
                fun submitted() = directory.resolve("host.log").useLines { lines ->
                    lines.any { it.startsWith("HakiOS withheld Vulkan progress ") }
                }
                while (!submitted() && checker.isAlive && SystemClock.elapsedRealtime() - start < 25_000) Thread.sleep(50)
                check(submitted()) { "需要使用 --queue-stall-test 构建的测试宿主。" }
                val held = SystemClock.elapsedRealtime()
                try {
                    while (SystemClock.elapsedRealtime() - held < 150_000) {
                        check(metal.failure() == null)
                        metal.control.poll()
                        Thread.sleep(100)
                    }
                    error("未发现 Vulkan 队列停顿。")
                } finally {
                    elapsed = SystemClock.elapsedRealtime() - held
                }
            } finally {
                if (checker.isAlive) checker.destroyForcibly()
                check(checker.waitFor(3, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
    }.exceptionOrNull()
    check(failure is MetalDisconnected && "Vulkan 队列" in failure.message.orEmpty()) { failure.toString() }
    check(elapsed in 120_000..150_000)
    check(!session.host.isAlive && !session.bridge.isAlive && !session.directory.exists())
    Log.i("HakiOSMetal", "Queue stall detected after $elapsed ms, both children gone: ${failure.message}")
}

internal fun Instrumentation.verifyMetalLongWait() {
    val manifest = targetContext.assets.open("reims/build.json").bufferedReader().use { it.readText() }
    val digest = org.json.JSONObject(manifest).getJSONObject("sha256").getString("guest.bin")
    check(context.assets.open("long-wait-source.sha256").bufferedReader().use { it.readText() } == digest) {
        "长等待测试镜像与主 APK 版本不一致。"
    }
    val begin = "reims: extended event wait started"
    val end = "reims: extended event wait preserved 4096 bytes"
    var start = 0L
    var elapsed = 0L
    var serial = ""
    val mode = context.assets.open("long-wait.bin").use { image ->
        QemuLauncher(targetContext).verifyMetalGuest(QemuLauncher.MetalGuestTest(image) { text ->
            serial = text
            if (start == 0L && begin in text) {
                start = SystemClock.elapsedRealtime()
                Log.i("HakiOSMetal", "Waiting for the other Metal queue")
            }
            if (start != 0L && elapsed == 0L && end in text) elapsed = SystemClock.elapsedRealtime() - start
        })
    }
    val resumed = serial.indexOf("reims: cross-queue wait at 31 and ordered blits verified across 4096 bytes")
    check(start != 0L && elapsed >= 130_000 && serial.indexOf(end) > serial.indexOf(begin) && resumed > serial.indexOf(end)) {
        "未确认跨队列长等待和恢复后的顺序回读，等待时间 ${elapsed}ms。"
    }
    val waits = Regex("""MiniReims: context=\d+ idle waits=(\d+)""")
        .findAll(serial.substring(serial.indexOf(begin), resumed)).map { it.groupValues[1].toInt() }.toList()
    Log.i("HakiOSMetal", "Extended Metal event wait ${elapsed}ms on $mode, idle waits=$waits")
    check(waits.size == 1 && waits.single() in 512..9500) { "空闲等待次数异常，记录为 $waits。" }
}
