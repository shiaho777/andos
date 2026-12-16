package com.hakios.vm

import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

internal enum class GuestCpu(val divisor: Int) {
    KVM(1), TCG(1), TCG_WIDGETS(3), TCG_SLOW(10);

    val emulated get() = this != KVM
    val accelerator get() = if (emulated) "tcg" else "kvm"
    val model get() = if (emulated) "cortex-a76" else "host"
    val openDelayMs get() = if (emulated) 5000L * divisor else 1000L
    val label get() = if (divisor == 1) name else "TCG（1/$divisor 时钟）"
    val timebaseHz get() = if (divisor == 1) null else 62_500_000L * divisor
    val clockArguments get() = when (this) {
        KVM, TCG -> emptyList()
        TCG_WIDGETS -> listOf("-fw_cfg", "name=opt/hakios/tcg-widget-clock,string=3")
        TCG_SLOW -> listOf("-fw_cfg", "name=opt/hakios/tcg-widget-clock,string=1")
    }

    fun forRenderer(mode: RenderMode) = if (emulated && mode != RenderMode.METAL) TCG else this

    fun cores(metal: Boolean, processors: Int = Runtime.getRuntime().availableProcessors(),
              cap: Int = BuildConfig.GUEST_CPU_CAP): Int = when (this) {
        KVM -> processors.coerceIn(2, if (metal) minOf(cap, 4) else cap)
        TCG, TCG_WIDGETS -> if (metal && minOf(cap, processors) >= 4) 4 else 2
        TCG_SLOW -> 2
    }

    fun desktopDeadline(deadline: Long, now: Long, installing: Boolean): Long =
        if (emulated && installing) maxOf(deadline, now + IOS_START_MS) else deadline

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
