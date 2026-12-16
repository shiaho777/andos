package com.hakios.vm

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.graphics.Bitmap
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

internal class MetalLossCheck(mode: String) {
    val saveCheck = if (mode == "save-loss") MetalSaveCheck() else null
    private val stall = mode == "bridge-stall"
    private val host = mode.startsWith("host-")
    private val software = saveCheck != null || stall || mode == "host-fallback"
    private lateinit var children: List<Process>
    private lateinit var directory: File
    private var interrupted = false
    lateinit var recovery: MetalSessionLost
        private set

    lateinit var selected: RenderMode
        private set

    fun capture(bitmap: Bitmap) = bitmap.width == LumaEvidence.width && bitmap.height == LumaEvidence.height &&
        LumaEvidence.visible(0, bitmap::getPixel)

    fun disconnect(paused: Boolean, vm: Process, metal: MetalVm, launcher: QemuLauncher, scratch: File) {
        if (!paused) {
            check(children.all { it.isAlive })
            if (saveCheck != null) saveCheck.interruptWrite(vm, metal)
            else {
                check(stall)
                metal.freeze(false)
            }
            interrupted = true
            return
        }
        children = listOf(vm, metal.host, metal.bridge)
        check(children.all { it.isAlive })
        directory = metal.directory
        val bridge = directory.resolve("bridge.log").readLines()
        check(bridge.any { it.startsWith("reims event import ") } && bridge.any { it.startsWith("reims vm paused ") })
        check(bridge.none { it.startsWith("reims event released ") })
        if (saveCheck != null) {
            saveCheck.prepare(scratch, saved(scratch))
            launcher.checkpointAndPause()
            return
        }
        if (stall) {
            launcher.setPaused(false)
            return
        }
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

    fun retry(test: Instrumentation, activity: Activity, loss: MetalSessionLost, frame: Bitmap, normal: RenderMode) {
        check(interrupted && children.none { it.isAlive } && !directory.exists())
        if (stall) check("长时间无响应" in loss.message.orEmpty())
        else check(loss.message.orEmpty().startsWith(if (host) "Vulkan 宿主提前退出" else "Metal 通信进程提前退出"))
        saveCheck?.verify(loss)
        val pixels = IntArray(frame.width * frame.height)
        frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
        LumaEvidence.verifyFrame(0, pixels, null)
        val cache = activity.cacheDir
        cache.resolve("before-loss.png").outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        cache.resolve("qemu/guest.log").copyTo(cache.resolve("before-loss.log"), overwrite = true)
        test.runOnMainSync {
            val dialog = activity.showMetalRecovery(loss, normal) { selected = it }
            if (software && normal == RenderMode.GPU) {
                dialog.findViewById<android.widget.CheckBox>(android.R.id.checkbox).performClick()
            }
            check(dialog.getButton(if (software) AlertDialog.BUTTON_NEUTRAL else AlertDialog.BUTTON_POSITIVE).performClick())
        }
        test.waitForIdleSync()
        check(selected == if (software) RenderMode.SOFTWARE else RenderMode.METAL)
        Log.i("HakiOSMetal", "Three children exited, old Metal directory removed, normal $normal, selected $selected: ${loss.message}")
        recovery = loss
    }
}
