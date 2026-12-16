package com.hakios.vm

import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

internal enum class GuestCpu(val model: String, val openDelayMs: Long) {
    KVM("host", 1000), TCG("cortex-a76", 5000);

    fun cores(metal: Boolean, slowClock: Boolean = false, processors: Int = Runtime.getRuntime().availableProcessors(),
              cap: Int = BuildConfig.GUEST_CPU_CAP): Int = when (this) {
        KVM -> processors.coerceIn(2, if (metal) minOf(cap, 4) else cap)
        TCG -> if (metal && !slowClock && minOf(cap, processors) >= 4) 4 else 2
    }

    fun desktopDeadline(deadline: Long, now: Long, installing: Boolean): Long =
        if (this == TCG && installing) maxOf(deadline, now + IOS_START_MS) else deadline

    companion object {
        const val IOS_START_MS = 720_000L

        fun hasTcg(status: Int, lines: Sequence<String>) = status == 0 && lines.any { it.trim() == "tcg" }

        fun probeTcg(executable: File, directory: File): Boolean {
            val probe = try {
                ProcessBuilder(executable.absolutePath, "-accel", "help").directory(directory).apply {
                    environment()["LD_LIBRARY_PATH"] = checkNotNull(executable.parent)
                    environment()["TMPDIR"] = directory.absolutePath
                    redirectErrorStream(true)
                }.start()
            } catch (error: java.io.IOException) {
                Log.w("HakiOS", "QEMU accelerator check failed", error)
                return false
            }
            return try {
                if (!probe.waitFor(3, TimeUnit.SECONDS)) return false
                probe.inputStream.bufferedReader().useLines { hasTcg(probe.exitValue(), it) }
            } catch (error: java.io.IOException) {
                Log.w("HakiOS", "Cannot read QEMU accelerators", error)
                false
            } finally {
                if (probe.isAlive) probe.destroyForcibly()
                probe.inputStream.close()
                probe.outputStream.close()
            }
        }
    }
}
