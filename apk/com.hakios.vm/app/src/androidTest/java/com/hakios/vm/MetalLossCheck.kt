package com.hakios.vm

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.graphics.Bitmap
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

internal class MetalLossCheck(private val host: Boolean) {
    private lateinit var children: List<Process>
    private lateinit var directory: File
    private var interrupted = false
    lateinit var recovery: MetalSessionLost
        private set

    fun capture(bitmap: Bitmap) = bitmap.width == LumaEvidence.width && bitmap.height == LumaEvidence.height &&
        LumaEvidence.visible(0, bitmap::getPixel)

    fun disconnect(paused: Boolean, vm: Process, metal: MetalVm) {
        check(paused)
        children = listOf(vm, metal.host, metal.bridge)
        check(children.all { it.isAlive })
        directory = metal.directory
        val bridge = directory.resolve("bridge.log").readLines()
        check(bridge.any { it.startsWith("reims event import ") } && bridge.any { it.startsWith("reims vm paused ") })
        check(bridge.none { it.startsWith("reims event released ") })
        val victim = if (host) metal.host else metal.bridge
        victim.destroyForcibly()
        check(victim.waitFor(3, TimeUnit.SECONDS) && vm.isAlive)
        interrupted = true
        Log.i("HakiOSMetal", "Interrupted ${if (host) "host" else "bridge"} after checkpoint, exit=${victim.exitValue()}")
    }

    fun saved(scratch: File): SavedApp {
        val disk = scratch.listFiles()!!.single { it.extension == "state" }
        return SavedApps.read(disk, disk.nameWithoutExtension.removePrefix("ios-v2-")) { false }
            .single { it.info.id == "org.hakios.luma" }
    }

    fun retry(test: Instrumentation, activity: Activity, loss: MetalSessionLost, frame: Bitmap) {
        check(interrupted && children.none { it.isAlive } && !directory.exists())
        check(loss.message.orEmpty().startsWith(if (host) "Vulkan 宿主提前退出" else "Metal 通信进程提前退出"))
        val pixels = IntArray(frame.width * frame.height)
        frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
        LumaEvidence.verifyFrame(0, pixels, null)
        val cache = activity.cacheDir
        cache.resolve("before-loss.png").outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        cache.resolve("qemu/guest.log").copyTo(cache.resolve("before-loss.log"), overwrite = true)
        var retry: Boolean? = null
        test.runOnMainSync {
            val dialog = activity.showMetalRecovery(loss) { retry = it }
            check(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
        }
        test.waitForIdleSync()
        check(retry == true)
        Log.i("HakiOSMetal", "Three children exited, old Metal directory removed, retry selected: ${loss.message}")
        recovery = loss
    }
}
