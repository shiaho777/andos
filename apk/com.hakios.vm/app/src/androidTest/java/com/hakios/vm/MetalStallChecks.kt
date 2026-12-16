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
