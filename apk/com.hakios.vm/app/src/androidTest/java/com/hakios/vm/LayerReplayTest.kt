package com.hakios.vm

import android.content.Intent
import android.graphics.Color
import android.hardware.HardwareBuffer
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.opengl.GLES30
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.Choreographer
import android.view.WindowManager
import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LayerReplayTest : Instrumentation() {
    private var wifiBridge: String? = null
    private var userspaceChecks = false
    private var userspaceMotion = false
    private var userspaceIpa: String? = null
    private var launcherChecks = false
    private var immersiveChecks = false
    private var softwareChecks = false
    private var metalChecks: String? = null
    private var ipaId: String? = null
    private var installIpa = false
    private var uninstallIpa = false
    private var launchOrbit = false
    private var openAfterInstall = false
    private var updateOrbit = false
    private var benchmark = false
    private var collectSamples = false
    private val measurements = mutableListOf<String>()
    private var refreshCycle = emptyList<Int>()
    private var splitReference = false
    private var splitReplay = false
    private var presentation = false
    private var denseCpuPresentation = false
    private var holdFrames = 1
    private var phaseMs: Int? = null
    private var cpuWorkers = 0
    private var surfaceLatency = false
    private var recoverySampleDelayMs = 100L
    private var disconnectDuringReplay = false
    private var idleMs = 0L
    private var silentFrames = 0
    private var burstFrames = 80
    private var completionProbe: String? = null
    private data class IsolatedFrame(val sequence: Int, val published: Long, val acknowledged: Long, val heldUntil: Long)
    private data class SurfaceFrame(val desired: Long, val shown: Long, val ready: Long)
    private val isolatedFrames = mutableListOf<IsolatedFrame>()

    private val recoveryChecks = setOf("host-restart", "bridge-restart", "host-fallback", "bridge-stall", "save-loss")

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        wifiBridge = arguments?.getString("wifiBridge")?.also { require(it == "true" || it == "relay") }
        userspaceChecks = arguments?.getString("userspace") == "true"
        userspaceIpa = arguments?.getString("userspaceIpa")?.also { id ->
            require(userspaceChecks && id.isNotBlank())
        }
        userspaceMotion = arguments?.getString("userspaceMotion") == "true"
        if (userspaceMotion) require(userspaceIpa != null)
        launcherChecks = arguments?.getString("launcher") == "true"
        immersiveChecks = arguments?.getString("immersive") == "true"
        softwareChecks = arguments?.getString("software") == "true"
        metalChecks = arguments?.getString("metal")?.also {
            require(it in listOf("true", "unsupported", "cache", "guest", "springboard", "refresh", "widgets", "widgets-tcg",
                "luma", "luma-pause", "stalls", "queue-stall", "long-wait", "video-panel", "playback", "dual-playback", "documents") || it in recoveryChecks)
        }
        ipaId = arguments?.getString("ipa")?.also { require(metalChecks == "springboard" || metalChecks == "widgets") }
        installIpa = arguments?.getString("installIpa") == "true"
        if (installIpa) require(ipaId != null)
        uninstallIpa = arguments?.getString("uninstallIpa") == "true"
        if (uninstallIpa) require(installIpa)
        launchOrbit = arguments?.getString("launchOrbit") == "true"
        openAfterInstall = arguments?.getString("openAfterInstall") == "true"
        updateOrbit = arguments?.getString("updateOrbit") == "true"
        require(!updateOrbit || openAfterInstall)
        require(!openAfterInstall || (!launchOrbit && !uninstallIpa))
        if (launchOrbit || openAfterInstall) require(installIpa && ipaId == "org.hakios.orbit" && metalChecks == "springboard")
        refreshCycle = arguments?.getString("refreshCycle")?.split(',')?.map {
            it.toInt().also { hz -> require(hz in 1..240) }
        }.orEmpty()
        benchmark = arguments?.getString("benchmark") == "true"
        collectSamples = arguments?.getString("collectSamples") == "true"
        val presentationMode = arguments?.getString("presentation")
        splitReference = presentationMode == "split-reference"
        splitReplay = splitReference || presentationMode == "split"
        denseCpuPresentation = presentationMode == "dense-cpu"
        presentation = denseCpuPresentation || presentationMode == "true"
        require(refreshCycle.isEmpty() || !presentation)
        holdFrames = arguments?.getString("hold")?.toIntOrNull()?.coerceIn(1, 92) ?: 1
        phaseMs = arguments?.getString("phaseMs")?.toInt()?.also { require(it >= 0) }
        cpuWorkers = arguments?.getString("cpuWorkers")?.toInt()?.also { require(it in 0..4) } ?: 0
        surfaceLatency = arguments?.getString("surfaceLatency") == "true"
        recoverySampleDelayMs = arguments?.getString("recoverySampleDelayMs")?.toLong()?.also {
            require(surfaceLatency && !presentation && it in 1..1000)
        } ?: 100L
        disconnectDuringReplay = arguments?.getString("disconnect") == "true"
        idleMs = arguments?.getString("idleMs")?.toLong()?.also { require(it in 0..10000) } ?: 0L
        silentFrames = arguments?.getString("silentFrames")?.toInt()?.also { require(it in 0..80) } ?: 0
        burstFrames = arguments?.getString("burstFrames")?.toInt()?.also { require(it in 2..80 && silentFrames <= it) } ?: 80
        completionProbe = arguments?.getString("completionProbe")?.also {
            require(it in setOf("dispatch", "finish") && presentation && burstFrames < 80 && surfaceLatency)
        }
        start()
    }

    override fun onStart() {
        val result = Bundle().apply {
            putString("class", this@LayerReplayTest.javaClass.name)
            putString("test", when {
                wifiBridge != null -> "verifyAndroidWifiBridge"
                userspaceChecks -> "verifyUserspace"
                launcherChecks -> "verifyLauncherChecks"
                immersiveChecks -> "verifyImmersive"
                softwareChecks -> "verifySoftwareScanout"
                metalChecks == "luma" -> "verifyMetalLuma"
                metalChecks == "luma-pause" -> "verifyMetalLumaPause"
                metalChecks == "stalls" -> "verifyMetalStalls"
                metalChecks == "queue-stall" -> "verifyMetalQueueStall"
                metalChecks == "long-wait" -> "verifyMetalLongWait"
                metalChecks == "video-panel" -> "verifyMetalVideoPanel"
                metalChecks == "playback" -> "verifyMetalPlayback"
                metalChecks == "dual-playback" -> "verifyDualPlayback"
                metalChecks == "documents" -> "verifyDocumentImport"
                metalChecks in recoveryChecks -> "verifyMetalRecovery"
                metalChecks == "refresh" -> "verifyMetalRefresh"
                metalChecks == "springboard" -> "verifyMetalBoard"
                metalChecks == "widgets" -> "verifyMetalWidgets"
                metalChecks == "widgets-tcg" -> "verifyTcgWidgets"
                metalChecks == "cache" -> "verifyMetalCache"
                metalChecks == "guest" -> "verifyMetalGuest"
                metalChecks != null -> "verifyMetalHost"
                splitReplay -> "verifySplitWindow"
                presentation -> "replayPresentation"
                else -> "replayFourLayerSwaps"
            })
            putInt("current", 1)
            putInt("numtests", 1)
        }
        sendStatus(1, result)
        try {
            when {
                wifiBridge != null -> verifyAndroidWifiBridge(wifiBridge == "relay")
                userspaceChecks -> {
                    val store = IpaLibrary(targetContext.noBackupFilesDir.resolve("ipa"))
                    fun selected(id: String): IpaSelection {
                        val saved = checkNotNull(store.items().singleOrNull { it.info?.id == id }) { "Missing imported $id" }
                        return store.select(saved) { false }
                    }
                    val imported = userspaceIpa?.let(::selected)
                    val results = QemuLauncher(targetContext).verifyUserspace(selected = imported, verifyMotion = userspaceMotion) {
                        android.util.Log.i("HakiOSUserspace", it)
                    }
                    if (imported != null) assertEquals("Preserved IPA", imported, selected(imported.id))
                    val registered = WindowCatalog.load(targetContext).singleOrNull { it.bundle == userspaceIpa }
                    if (registered != null && !registered.sample) {
                        assertEquals("Only the selected development build ran", setOf(registered), results.keys)
                    } else {
                        assertEquals("Atlas report", "江湾 → 竹林 → 山顶 · 4150 米", results.getValue(WindowApp.ATLAS))
                        assertEquals("Orbit window", "375 × 812 点 · 已验证入轨和返回", results.getValue(WindowApp.ORBIT))
                    }
                    results.forEach { (app, summary) -> android.util.Log.i("HakiOSUserspace", "${app.title} · $summary") }
                    check(!targetContext.noBackupFilesDir.resolve("userspace-probe").exists())
                    val files = targetContext.assets.open("userspace/index.json").bufferedReader().use {
                        org.json.JSONObject(it.readText()).getJSONArray("files")
                    }
                    val cache = targetContext.cacheDir.resolve("userspace-libraries")
                    for (i in 0 until files.length()) {
                        val entry = files.getJSONObject(i)
                        val cached = cache.resolve(entry.getString("prepared"))
                        check(cached.isFile && cached.length() == entry.getLong("size")) {
                            "Missing library cache entry for ${entry.getString("name")}"
                        }
                    }
                }
                launcherChecks -> verifyLauncherChecks()
                immersiveChecks -> verifyImmersive()
                softwareChecks -> verifySoftwareScanout()
                metalChecks == "unsupported" -> {
                    val failure = runCatching { MetalHost.verify(targetContext) }.exceptionOrNull()
                    check(failure is UnsupportedMetalDevice) { "Expected Vulkan device rejection, got $failure" }
                    verifySoftwareScanout()
                }
                metalChecks == "luma" || metalChecks == "luma-pause" ->
                    verifyMetalBoard(null, null, false, false, false, luma = true, pause = metalChecks == "luma-pause")
                metalChecks == "stalls" -> verifyMetalStalls()
                metalChecks == "queue-stall" -> verifyMetalQueueStall()
                metalChecks == "long-wait" -> verifyMetalLongWait()
                metalChecks == "video-panel" -> verifyMetalVideoPanel()
                metalChecks == "playback" -> verifyMetalPlayback()
                metalChecks == "dual-playback" -> verifyMetalPlayback(dual = true)
                metalChecks == "documents" -> verifyDocumentImport()
                metalChecks in recoveryChecks ->
                    verifyMetalBoard(null, null, false, false, false, luma = true, interrupt =
                        MetalLossCheck(checkNotNull(metalChecks)))
                metalChecks == "widgets-tcg" ->
                    verifyMetalBoard(GuestCpu.TCG_WIDGETS, null, false, false, false)
                metalChecks == "refresh" -> verifyMetalBoard(null, null, false, false, false, refresh = true)
                metalChecks == "springboard" || metalChecks == "widgets" ->
                    verifyMetalBoard(if (metalChecks == "widgets") GuestCpu.TCG_SLOW else null, ipaId, installIpa, uninstallIpa, launchOrbit, openAfterInstall = openAfterInstall, updateOrbit = updateOrbit)
                metalChecks == "guest" -> repeat(2) {
                    val mode = QemuLauncher(targetContext).verifyMetalGuest()
                    android.util.Log.i("HakiOSMetal", "iOS GPU readback passed with $mode")
                }
                metalChecks == "cache" -> verifyMetalCache()
                metalChecks == "true" -> repeat(2) { MetalHost.verify(targetContext, testPendingEvents = true) }
                else -> replayFourLayerSwaps()
            }
            if (collectSamples) {
                for (sample in measurements) sendStatus(2, Bundle().apply { putString("measurement", sample) })
            }
            result.putString("stream", when {
                wifiBridge != null -> "Wi-Fi state and Android settings request passed"
                userspaceMotion -> "Imported $userspaceIpa produced distinct UIKit frames without taps"
                userspaceIpa != null -> "Imported $userspaceIpa passed UIKit window checks without KVM and stayed unchanged"
                userspaceChecks -> "ARM64 iOS dyld, BSD, Mach IPC, Foundation, Atlas and Orbit UIKit windows passed without KVM"
                launcherChecks -> "Launch readiness and atomic APFS import checks passed"
                immersiveChecks -> "Immersive session and touch checks passed"
                softwareChecks -> "Software scanout pixel checks and Metal vsync checks passed"
                metalChecks == "unsupported" -> "Vulkan device rejection and software scanout passed"
                updateOrbit -> "Orbit 2.0 to 2.1 update, automatic launch, touch, document export and restart passed"
                openAfterInstall -> "Orbit install, automatic first launch, touch, save and registration after restart passed"
                launchOrbit -> "Orbit icon and scheduled launches, UIKit rendering and touch after restart passed"
                uninstallIpa -> "IPA installation, restored inventory, uninstall and saved removal passed"
                installIpa -> "IPA installation, save and registration after restart passed"
                metalChecks == "luma" -> "Luma NSXPC six-frame Metal display and save passed"
                metalChecks == "luma-pause" -> "Luma NSXPC pause, checkpoint, resume and six-frame display passed"
                metalChecks == "stalls" -> "Metal stalled host and bridge timeouts and cleanup passed"
                metalChecks == "queue-stall" -> "Vulkan queue stall with responsive host and bridge detected and cleaned up"
                metalChecks == "long-wait" -> "Metal extended event wait, idle polling and ordered readback passed"
                metalChecks == "video-panel" -> "Metal NV12 and P010 panel pixels passed nearest and bilinear checks"
                metalChecks == "playback" -> "Metal six-frame AVC playback and separate overlay updates passed"
                metalChecks == "dual-playback" -> "Metal dual AVC playback, clipping and layer removal passed"
                metalChecks == "documents" -> "Orbit document import, replacement and persistence across iOS restart passed"
                metalChecks in recoveryChecks -> "Metal $metalChecks cleanup, checkpoint restore and new desktop passed"
                metalChecks == "refresh" -> "SpringBoard Metal refresh switch, restore and save passed"
                metalChecks == "springboard" -> "SpringBoard Metal display and save passed"
                metalChecks == "widgets" -> "SpringBoard Weather, Calendar and save passed"
                metalChecks == "widgets-tcg" -> "TCG 1/3 clock, Weather, Calendar and save passed"
                metalChecks == "guest" -> "iOS Metal queue, Vulkan readback and restart passed"
                metalChecks == "cache" -> "Metal shader cache reuse, recovery and isolation passed"
                metalChecks == "true" -> "Metal host compute, render, readback and restart passed"
                splitReference -> "Single-layer window reference replay passed"
                splitReplay -> "Split window presentation replay passed"
                denseCpuPresentation -> "Dense CPU presentation replay passed"
                presentation -> "Mixed presentation replay passed"
                else -> "Four-layer scanout pixel replay passed"
            })
            sendStatus(0, result)
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stack", Log.getStackTraceString(error))
            result.putString("stream", error.toString())
            sendStatus(-2, result)
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun assertEquals(label: String, expected: Any, actual: Any) {
        check(expected == actual) { "$label expected $expected, got $actual" }
    }

    private fun verifyWatchdogTiming() {
        for ((rate, hz) in listOf(1f to 1, 59.94f to 60, 90f to 90, 119.88f to 120, 144f to 144, 240f to 240)) {
            assertEquals("Guest refresh for $rate Hz", "name=opt/hakios/display-hz,string=$hz", checkNotNull(guestDisplayConfig(rate)))
        }
        for (rate in listOf(null, 0f, -1f, 241f, Float.NaN, Float.POSITIVE_INFINITY)) {
            check(guestDisplayConfig(rate) == null) { "Unexpected guest refresh override for $rate" }
        }
        for (period in listOf(16_666_667L, 11_111_111L, 8_333_333L)) {
            val midpoint = period - period / 2
            val fullMs = ((period + 999_999L) / 1_000_000L).toInt()
            val halfMs = ((period / 2 + 999_999L) / 1_000_000L).toInt()
            assertEquals("Unsampled refresh period", fullMs, scanoutPollTimeoutMs(period, -1L, false))
            assertEquals("Upcoming watchdog check", 1, scanoutPollTimeoutMs(period, midpoint - 1, false))
            assertEquals("Next refresh after a check", fullMs, scanoutPollTimeoutMs(period, midpoint, false))
            assertEquals("Phase after long idle", 1, scanoutPollTimeoutMs(period, period * 100_000 + midpoint - 1, false))
            assertEquals("Recovery without a refresh sample", halfMs, scanoutPollTimeoutMs(period, -1L, true))
        }
        assertEquals("Recovery between regular checks", 8, scanoutPollTimeoutMs(16_000_000L, 8_000_000L, true))
        assertEquals("Rounded recovery deadline", 1, scanoutPollTimeoutMs(16_000_000L, 15_999_999L, true))
    }

    private fun verifyRefreshCycle() {
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText().trim() }

        val keys = listOf("peak_refresh_rate", "min_refresh_rate")
        val original = keys.associateWith { shell("settings get system $it") }
        try {
            for (hz in refreshCycle) {
                val start = System.nanoTime()
                for (key in keys) shell("settings put system $key $hz.0")
                val deadline = SystemClock.uptimeMillis() + 5000
                var windowHz: Int? = null
                var requested = 0
                do {
                    runOnMainSync {
                        windowHz = guestRefreshHz(view.display?.refreshRate)
                        requested = ring.getInt(0x410)
                    }
                    if (windowHz == hz && requested == hz) break
                    SystemClock.sleep(25)
                } while (SystemClock.uptimeMillis() < deadline)
                check(windowHz == hz && requested == hz) { "Expected $hz Hz, window=$windowHz shared=$requested" }
                if (collectSamples) measurements.add("refresh $hz $windowHz $requested ${System.nanoTime() - start}")
                Log.i("HakiOSReplay", "live_refresh window=$windowHz shared=$requested")
            }
        } finally {
            for ((key, value) in original) {
                if (value == "null") shell("settings delete system $key")
                else shell("settings put system $key '${value.replace("'", "'\\''")}'")
            }
        }
    }

    private fun verifyClockSampling() {
        val buffer = ByteBuffer.allocateDirect(0x2000).order(ByteOrder.LITTLE_ENDIAN)
        val frame = SharedScanout(pixels, 4, 4, stride, buffer, File(targetContext.cacheDir, "clock-replay"))
        val queue = 0x1000
        val guestTime = queue + 16 + 64 * 52
        val request = guestTime + 8
        val reply = request + 4
        var now = System.nanoTime() - 2_000_000_000L
        repeat(10) {
            assertEquals("Unavailable clock queue", 24L, frame.sampleClock(now))
            now += 24_000_000L
        }
        buffer.putInt(queue, 0x484b5432)
        for (sequence in 1..8) {
            assertEquals("Sent request", 1L, frame.sampleClock(now))
            assertEquals("Clock request sequence", sequence, buffer.getInt(request))
            buffer.putLong(guestTime, now / 1000)
            buffer.putInt(reply, sequence)
            now += 1_000_000L
            val interval = if (sequence < 8) 24L else 750L
            assertEquals("Next clock sample", interval, frame.sampleClock(now))
            assertEquals("Early clock wake", interval - 1L, frame.sampleClock(now + 1_000_000L))
            now += interval * 1_000_000L
        }
        assertEquals("Steady clock request", 1L, frame.sampleClock(now))
        assertEquals("Slow guest clock reply", 16L, frame.sampleClock(now + 30_000_000L))
        assertEquals("Clock request timeout", 750L, frame.sampleClock(now + 250_000_000L))
    }

    private fun verifyRefreshNotifications() {
        val buffer = ByteBuffer.allocateDirect(0x2000).order(ByteOrder.LITTLE_ENDIAN)
        val frame = SharedScanout(pixels, 4, 4, stride, buffer, File(targetContext.cacheDir, "refresh-replay"))
        val ready = 0x1000 + 16 + 64 * 52 + 16
        buffer.putInt(0x1000, 0x484b5432)
        buffer.putInt(0x414, 60)
        buffer.putInt(ready, 1)
        frame.updateRefreshRate(90f)
        val name = "hakios-refresh-${android.os.Process.myPid()}-${System.nanoTime()}"
        LocalServerSocket(name).use { server ->
            fun connected(test: (LocalSocket) -> Unit) {
                LocalSocket().use { client ->
                    client.connect(LocalSocketAddress(name))
                    server.accept().use { peer ->
                        peer.soTimeout = 1000
                        frame.connectInput(client)
                        try { test(peer) } finally { frame.disconnectInput(client) }
                    }
                }
            }
            fun expectQuiet(peer: LocalSocket) {
                val poll = StructPollfd().apply { fd = peer.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                assertEquals("Unexpected refresh notification", 0, Os.poll(arrayOf(poll), 10))
            }
            connected { peer ->
                frame.updateRefreshRate(120f)
                assertEquals("Polling guest request", 120, buffer.getInt(0x410))
                expectQuiet(peer)
                buffer.putInt(ready, 3)
                frame.updateRefreshRate(90f)
                assertEquals("Refresh byte", 0x1c, peer.inputStream.read())
                frame.updateRefreshRate(89.94f)
                frame.updateRefreshRate(Float.NaN)
                expectQuiet(peer)
                frame.updateRefreshRate(60f)
                assertEquals("Reversed pending request", 0x1c, peer.inputStream.read())
                assertEquals("Touch wake independent of refresh", 0, buffer.getInt(ready + 4))
                buffer.putInt(0x414, 0)
                frame.updateRefreshRate(75f)
                expectQuiet(peer)
            }
            buffer.putInt(0x414, 60)
            frame.updateRefreshRate(120f)
            connected { peer ->
                assertEquals("Reconnect with a pending rate", 0x1c, peer.inputStream.read())
                expectQuiet(peer)
            }
            buffer.putInt(0x414, 120)
            connected { peer ->
                expectQuiet(peer)
                peer.shutdownInput()
                frame.updateRefreshRate(144f)
                assertEquals("Request survives a closed peer", 144, buffer.getInt(0x410))
            }
            connected { peer -> assertEquals("Wake after peer replacement", 0x1c, peer.inputStream.read()) }
        }
    }
    private var ring = ByteBuffer.allocateDirect(0x110000).order(ByteOrder.LITTLE_ENDIAN)
    private val stride = 24
    private val pixels = ByteBuffer.allocateDirect(4 * stride).order(ByteOrder.LITTLE_ENDIAN)
    private val full = intArrayOf(0, 0, 4, 4)
    private val colors = mapOf('G' to Color.GREEN, 'R' to Color.RED, 'Y' to Color.YELLOW,
        'B' to Color.BLUE, 'C' to Color.CYAN, 'W' to Color.WHITE, 'K' to Color.BLACK)
    private lateinit var view: GpuScanoutView
    private var sequence = 0
    private var ticket = 0
    private var cursor = 0
    private val channel = 0x420
    private val scene = channel + 16
    private val planes = scene + 24
    private val bands = planes + 4 * 64

    private fun onRenderer(timeoutSeconds: Long = 5, action: () -> Unit) {
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        view.queueEvent {
            try { action() } catch (error: Throwable) { failure = error } finally { done.countDown() }
        }
        check(done.await(timeoutSeconds, TimeUnit.SECONDS)) { "renderer timeout" }
        failure?.let { throw it }
    }

    private fun record(op: Int, payload: IntArray) {
        val bytes = (payload.size * 4 + 15) and -16
        ring.putInt(cursor, op)
        ring.putInt(cursor + 4, bytes)
        payload.forEachIndexed { i, v -> ring.putInt(cursor + 16 + i * 4, v) }
        cursor += 16 + bytes
    }

    private fun clear(id: Int, color: Char, rows: Int, size: Int = 4) {
        val fields = IntArray(48)
        fields[1] = 1
        fields[8] = size
        fields[9] = size
        fields[10] = id
        fields[12] = 1
        if (rows < size) {
            fields[6] = size
            fields[7] = rows
            fields[28] = 1
        }
        val c = colors.getValue(color)
        fields[36] = (Color.red(c) / 255f).toRawBits()
        fields[37] = (Color.green(c) / 255f).toRawBits()
        fields[38] = (Color.blue(c) / 255f).toRawBits()
        fields[39] = 1f.toRawBits()
        record(5, fields)
    }

    private fun submitTextureCommands(commands: () -> Unit): Int {
        val slot = ticket++ % 6
        val start = 0x10000 + slot * (0xf0000 / 6)
        cursor = start
        commands()
        ring.putInt(0x100 + slot * 4, cursor - start)
        ring.putLong(64, ticket.toLong())
        return ticket
    }

    private fun draw(id: Int, surface: Int, top: Char, bottom: Char, size: Int = 4) = submitTextureCommands {
        record(12, intArrayOf(id, surface, size, size))
        clear(id, bottom, size, size)
        clear(id, top, size / 2, size)
        record(7, intArrayOf(ticket, 0))
    }

    private fun deleteTexture(id: Int) = submitTextureCommands { record(14, intArrayOf(id)) }

    private fun layer(i: Int, surface: Int, texture: Int = 0, content: Int = 0,
                      dst: IntArray = full, src: IntArray = full, size: Int = 4) {
        val pos = planes + i * 64
        ring.putInt(pos, surface)
        ring.putInt(pos + 4, sequence)
        ring.putInt(pos + 8, texture)
        ring.putInt(pos + 12, size)
        ring.putInt(pos + 16, size)
        src.forEachIndexed { j, v -> ring.putInt(pos + 20 + j * 4, v) }
        dst.forEachIndexed { j, v -> ring.putInt(pos + 36 + j * 4, v) }
        ring.putLong(pos + 56, content.toLong())
    }

    private fun paint(dst: IntArray, color: Char) {
        for (y in dst[1] until dst[1] + dst[3]) for (x in dst[0] until dst[0] + dst[2]) {
            if (x in 0..3 && y in 0..3) pixels.putInt(y * stride + x * 4, colors.getValue(color))
        }
    }

    private fun begin(width: Int = 4, height: Int = 4) {
        sequence++
        ring.putInt(channel + 8, sequence * 2 - 1)
        ring.putInt(scene, sequence)
        ring.putInt(scene + 4, ring.getInt(0x120))
        ring.putInt(scene + 8, width)
        ring.putInt(scene + 12, height)
    }

    private fun publish(direct: Boolean) {
        val front = ring.getInt(planes)
        ring.putLong(0x408, if (direct) (sequence.toLong() shl 32) or front.toLong() else 0L)
        ring.putInt(20, front)
        ring.putInt(channel + 8, sequence * 2)
        ring.putInt(24, sequence)
    }

    private fun swap(direct: Boolean = false, update: () -> Unit) {
        onRenderer { begin(); update(); publish(direct) }
    }

    private fun viewLocation() = IntArray(2).also { origin -> runOnMainSync { view.getLocationOnScreen(origin) } }

    private fun expect(name: String, rows: String, expectedAck: Int = sequence, origin: IntArray = viewLocation()) {
        val expected = rows.replace("/", "").map { colors.getValue(it) }
        val side = minOf(view.width, view.height)
        val left = origin[0] + (view.width - side) / 2
        val top = origin[1] + (view.height - side) / 2
        var actual: List<Int>
        val until = SystemClock.uptimeMillis() + 3000
        do {
            SystemClock.sleep(40)
            val screen = uiAutomation.takeScreenshot()
            try {
                actual = (0 until 16).map { i ->
                    screen.getPixel(left + ((i % 4 + 0.5f) * side / 4).toInt(),
                        top + ((i / 4 + 0.5f) * side / 4).toInt())
                }
            } finally { screen.recycle() }
            if (actual == expected && ring.getInt(28) == expectedAck) return
        } while (SystemClock.uptimeMillis() < until)
        assertEquals("$name swap acknowledgement", expectedAck, ring.getInt(28))
        assertEquals(name, expected, actual)
    }

    private fun verifySplitWindow() {
        onRenderer {
            ring.putInt(channel, 0x484b4c31)
            ring.putInt(channel + 4, 0x484b4c31)
        }
        fun resize(size: Int) {
            runOnMainSync { view.layoutParams = view.layoutParams.apply { width = size; height = size } }
            val until = SystemClock.uptimeMillis() + 3000
            while (view.width != size && SystemClock.uptimeMillis() < until) SystemClock.sleep(20)
            assertEquals("Scanout view width", size, view.width)
        }
        val corner = intArrayOf(0, 0, 2, 2)
        val moved = intArrayOf(2, 2, 2, 2)
        val crop = intArrayOf(1, 1, 2, 2)
        swap {
            layer(0, 101, 51, draw(51, 101, 'G', 'R'))
            layer(2, 105, 55, draw(55, 105, 'B', 'C', 2), corner, corner, 2)
            ring.putInt(scene + 16, 1)
        }
        expect("Start with private GPU textures", "BBGG/CCGG/RRRR/RRRR")
        swap { layer(2, 105, 55, ticket, moved, corner, 2) }
        expect("First move prepares the pool", "GGGG/GGGG/RRBB/RRCC")
        swap { layer(2, 105, 55, ticket, corner, corner, 2) }
        expect("Promote a smaller private window", "BBGG/CCGG/RRRR/RRRR")
        val names = ParcelFileDescriptor.AutoCloseInputStream(
            uiAutomation.executeShellCommand("dumpsys SurfaceFlinger --list")
        ).bufferedReader().use { it.readText() }
        assertEquals("Independent window layer", !splitReference, "HakiOS GPU window" in names)
        swap { layer(2, 105, 55, ticket, intArrayOf(1, 1, 2, 2), corner, 2) }
        expect("Move both copied planes to a new position", "GGGG/GBBG/RCCR/RRRR")
        resize(12)
        expect("Resize the smaller window with linear sampling", "GGGG/GBBG/RCCR/RRRR")
        resize(4)
        swap(true) { layer(2, 0); layer(0, 101, 51, draw(51, 101, 'G', 'R')) }
        expect("Hardware-backed background", "GGGG/GGGG/RRRR/RRRR")
        swap { layer(2, 103, 53, draw(53, 103, 'B', 'C'), corner, crop) }
        expect("Window crop", "BBGG/CCGG/RRRR/RRRR")
        swap { layer(2, 103, 53, ticket, moved, crop) }
        expect("Move and reveal background", "GGGG/GGGG/RRBB/RRCC")
        swap { layer(2, 103, 53, draw(53, 103, 'Y', 'W'), moved, crop) }
        expect("Replace a displayed window", "GGGG/GGGG/RRYY/RRWW")
        val shownTicket = ticket
        onRenderer { draw(53, 103, 'B', 'C') }
        val until = SystemClock.uptimeMillis() + 2000
        while (ring.getLong(48) < ticket && SystemClock.uptimeMillis() < until) SystemClock.sleep(10)
        assertEquals("New texture version decoded before resize", ticket.toLong(), ring.getLong(48))
        resize(12)
        expect("Resize with no new guest frame", "GGGG/GGGG/RRYY/RRWW")
        resize(4)
        swap { layer(2, 103, 53, shownTicket, corner, crop) }
        expect("Return to native size", "YYGG/WWGG/RRRR/RRRR")
        swap { layer(1, 102, dst = moved); paint(moved, 'B') }
        expect("Third plane returns to composition", "YYGG/WWGG/RRBB/RRBB")
        swap { layer(1, 0); layer(2, 103, 53, ticket, moved, crop) }
        expect("Reveal current window contents", "GGGG/GGGG/RRBB/RRCC")
        swap(true) { layer(2, 0) }
        expect("Remove window and reveal base", "GGGG/GGGG/RRRR/RRRR")
    }

    private fun verifyHiddenTextureDelivery() {
        swap {
            val cover = draw(63, 203, 'C', 'C')
            layer(0, 201, 61, cover + 1)
            layer(1, 0)
            layer(2, 0)
            layer(3, 203, 63, cover)
            ring.putInt(scene + 20, 0)
        }
        expect("Covered texture has not arrived", "CCCC/CCCC/CCCC/CCCC")
        val cover = ticket
        swap {
            layer(1, 202, dst = intArrayOf(-1, 0, 3, 4))
            paint(full, 'B')
            layer(2, 203, 63, cover, intArrayOf(2, 0, 2, 3))
            layer(3, 203, 63, cover, intArrayOf(2, 3, 2, 1))
        }
        expect("Three opaque layers cover the pending texture", "BBCC/BBCC/BBCC/BBCC")
        val coveredSequence = sequence
        swap { layer(3, 203, 63, cover, intArrayOf(3, 3, 1, 1)) }
        expect("One uncovered pixel waits for its texture", "BBCC/BBCC/BBCC/BBCC", coveredSequence)
        onRenderer { draw(61, 201, 'Y', 'R') }
        expect("Delayed texture fills the uncovered pixel", "BBCC/BBCC/BBCC/BBRC")
        swap { layer(1, 0); layer(2, 0); layer(3, 0) }
        expect("Revealed delayed texture", "YYYY/YYYY/RRRR/RRRR")
        swap {
            layer(0, 201, 61, ticket + 1)
            layer(3, 203, 63, cover)
        }
        expect("Covered texture awaiting its next version", "CCCC/CCCC/CCCC/CCCC")
        onRenderer {
            draw(61, 201, 'W', 'B')
            draw(61, 201, 'G', 'G')
        }
        swap { layer(3, 0) }
        expect("Reveal keeps the requested texture version", "WWWW/WWWW/BBBB/BBBB")
        Log.i("HakiOSReplay", "Verified covered pending textures, one-pixel reveal and retained version")
    }

    private fun verifyIncomingTextureVersions() {
        swap {
            layer(0, 301, 61, draw(61, 301, 'G', 'G'))
            layer(1, 0)
            layer(2, 0)
            layer(3, 0)
        }
        expect("Initial version before an incoming multilayer swap", "GGGG/GGGG/GGGG/GGGG")
        swap {
            val base = draw(61, 301, 'Y', 'R')
            draw(61, 302, 'W', 'W')
            val overlay = draw(63, 303, 'C', 'C')
            layer(0, 301, 61, base)
            layer(1, 301, 61, base, intArrayOf(0, 0, 2, 4), intArrayOf(0, 0, 2, 4))
            layer(3, 303, 63, overlay, intArrayOf(1, 1, 2, 2))
        }
        expect("One swap uses both the earlier base and the later overlay", "YYYY/YCCY/RCCR/RRRR")
        swap(true) { layer(1, 0); layer(3, 0) }
        expect("Revealed base after moving a saved version", "YYYY/YYYY/RRRR/RRRR")
        val previousSequence = sequence
        swap {
            val base = draw(61, 301, 'B', 'W')
            deleteTexture(61)
            layer(0, 301, 61, base)
            layer(3, 303, 63, ticket + 1, intArrayOf(1, 1, 2, 2))
        }
        val deadline = SystemClock.uptimeMillis() + 2000
        while (ring.getLong(48) != ticket.toLong() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(5)
        assertEquals("Deletion consumed before the overlay is produced", ticket.toLong(), ring.getLong(48))
        expect("Previous swap while the overlay is pending", "YYYY/YYYY/RRRR/RRRR", previousSequence)
        onRenderer { draw(63, 303, 'C', 'C') }
        expect("Incoming swap survives texture deletion", "BBBB/BCCB/WCCW/WWWW")
        swap(true) { layer(3, 0) }
        expect("Deleted texture version remains available on reveal", "BBBB/BBBB/WWWW/WWWW")
        swap { layer(0, 302, 61, draw(61, 302, 'G', 'R')) }
        expect("Reallocated texture uses the new surface", "GGGG/GGGG/RRRR/RRRR")
        Log.i("HakiOSReplay", "Verified incoming texture versions across rebind, deletion, and reuse")
    }

    private fun verifyUniformArrays(gpu: GuestGpu, handle: Long) {
        fun words(text: String, bytes: Int): IntArray {
            val buffer = ByteBuffer.allocate((bytes + 3) and -4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.put(text.toByteArray(Charsets.US_ASCII))
            return IntArray(buffer.capacity() / 4) { buffer.getInt(it * 4) }
        }
        fun shader(id: Int, stage: Int, source: String) {
            record(3, intArrayOf(id, stage, source.length, 16) + words(source, source.length))
        }
        fun uniform(index: Int, name: String?, vararg values: Int) {
            val fields = intArrayOf(103, index, 4, values.size)
            val names = if (name != null) words(name, 64) else intArrayOf()
            val vectors = IntArray(4 * values.size) { values[it / 4].toFloat().toRawBits() }
            record(if (name == null) 20 else 11, fields + names + vectors)
        }
        fun submit(commands: () -> Unit) {
            submitTextureCommands(commands)
            gpu.drain(handle)
            assertEquals("uniform commands consumed", ticket.toLong(), ring.getLong(48))
        }
        submit {
            shader(101, 1, "#version 300 es\nvoid main(){gl_Position=vec4(0.0);}")
            shader(102, 2, "#version 300 es\nprecision highp float; out vec4 color; " +
                "uniform vec4 trimmed[2], live[3], singleValue; " +
                "void main(){color=trimmed[0]+live[0]+live[1]+live[2]+singleValue;}")
            record(4, intArrayOf(103, 101, 102))
            uniform(0, "trimmed", 1)
            uniform(0, null, 2, 3)
            uniform(1, "live", 4, 5, 6)
            uniform(2, "live[1]", 7, 8, 9)
        }
        assertEquals("uniform array uploads", GLES30.GL_NO_ERROR, ring.getInt(0x13c))
        val program = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, program, 0)
        for ((name, value) in listOf("trimmed[0]" to 2, "live[0]" to 4, "live[1]" to 7, "live[2]" to 8)) {
            val location = GLES30.glGetUniformLocation(program[0], name)
            check(location >= 0) { name }
            val vector = FloatArray(4)
            GLES30.glGetUniformfv(program[0], location, vector, 0)
            assertEquals(name, List(4) { value.toFloat() }, vector.toList())
        }
        submit { uniform(3, "singleValue", 1, 2) }
        assertEquals("scalar rejects array upload", GLES30.GL_INVALID_OPERATION, ring.getInt(0x13c))
        ring.putInt(0x13c, 0)
    }

    private fun verifyVisibleQueueBoundary() {
        val originalRing = ring
        val originalSequence = sequence
        val originalTicket = ticket
        ring = ByteBuffer.allocateDirect(0x110000).order(ByteOrder.LITTLE_ENDIAN)
        sequence = 0
        ticket = 0
        val gpu = GuestGpu(ring)
        val handle = gpu.create(4, 4)
        check(handle != 0L)
        val frame = SharedScanout(ByteBuffer.allocateDirect(4 * stride), 4, 4, stride, ring,
            File(targetContext.cacheDir, "visible-queue"))
        val framebuffer = IntArray(1)
        GLES30.glGenFramebuffers(1, framebuffer, 0)
        try {
            ring.putInt(channel, 0x484b4c31)
            ring.putInt(channel + 4, 0x484b4c31)
            val output = ByteBuffer.allocateDirect(64)
            val left = intArrayOf(0, 0, 2, 4)
            val right = intArrayOf(2, 0, 2, 4)
            fun expectDrain(name: String, consumed: Int, rows: String) {
                val shown = gpu.drain(handle, frame)
                val actual = ring.getLong(48)
                Log.i("HakiOSReplay", "queue_boundary $name $consumed $actual $ticket")
                assertEquals("$name acknowledged frame", sequence.toLong(), shown ushr 32)
                assertEquals("$name commands consumed before frame", consumed.toLong(), actual)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer[0])
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, shown.toInt(), 0)
                GLES30.glReadPixels(0, 0, 4, 4, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, output)
                check(GLES30.glGetError() == GLES30.GL_NO_ERROR)
                val pixels = (0 until 16).map { i ->
                    Color.rgb(output.get(4 * i).toInt() and 255, output.get(4 * i + 1).toInt() and 255,
                        output.get(4 * i + 2).toInt() and 255)
                }
                assertEquals("$name pixels", rows.map { colors.getValue(it) }, pixels)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            }
            fun completeQueue() {
                check(gpu.hasWork())
                assertEquals("Queue drain without another scene", 0L, gpu.drain(handle, frame))
                assertEquals("All commands consumed", ticket.toLong(), ring.getLong(48))
                check(!gpu.hasWork())
            }
            begin()
            val leftTicket = draw(61, 301, 'G', 'G')
            val rightTicket = draw(62, 302, 'C', 'C')
            repeat(3) { draw(64, 304, 'W', 'W') }
            val hiddenTicket = draw(63, 303, 'R', 'R')
            layer(0, 303, 63, hiddenTicket)
            layer(1, 301, 61, leftTicket, left)
            layer(2, 302, 62, rightTicket, right)
            publish(false)
            expectDrain("occluded", rightTicket, "GGCCGGCCGGCCGGCC")
            completeQueue()

            begin()
            draw(64, 304, 'W', 'W')
            publish(false)
            expectDrain("ready", hiddenTicket, "GGCCGGCCGGCCGGCC")
            begin()
            publish(false)
            expectDrain("continuous_scenes", ticket, "GGCCGGCCGGCCGGCC")
            check(!gpu.hasWork())

            begin()
            val revealedTicket = draw(63, 303, 'Y', 'R')
            draw(64, 304, 'W', 'W')
            layer(0, 303, 63, revealedTicket)
            layer(2, 302, 62, rightTicket, intArrayOf(2, 0, 2, 3))
            publish(false)
            expectDrain("revealed", revealedTicket, "GGCCGGCCGGCCGGRR")
            completeQueue()
            verifyUniformArrays(gpu, handle)
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, framebuffer, 0)
            gpu.release(handle, true)
            ring = originalRing
            sequence = originalSequence
            ticket = originalTicket
        }
    }

    private fun verifyStreamedPixels() {
        val width = 197
        val height = 533
        val panel = intArrayOf(0, 0, width, height)
        ring = ByteBuffer.allocateDirect(0x110000).order(ByteOrder.LITTLE_ENDIAN)
        val gpu = GuestGpu(ring)
        val handle = gpu.create(width, height)
        check(handle != 0L)
        val framebuffer = IntArray(1)
        GLES30.glGenFramebuffers(1, framebuffer, 0)
        try {
            ring.putInt(channel, 0x484b4c31)
            ring.putInt(channel + 4, 0x484b4c31)
            val output = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (pitch in listOf(width + 7, width)) {
                val storage = ByteBuffer.allocateDirect(1 + ((height - 1) * pitch + width) * 4)
                storage.position(1)
                val data = storage.slice().order(ByteOrder.LITTLE_ENDIAN)
                val frame = SharedScanout(data, width, height, pitch * 4, ring, File(targetContext.cacheDir, "stream-replay"))
                val words = data.asIntBuffer()
                for (y in 0 until height) for (x in 0 until width)
                    words.put(y * pitch + x, Color.argb(y and 255, x and 255, y and 255, (x xor y) and 255))
                val crop = intArrayOf(3, 9, 171, height - 9)
                val bandHeight = (height + 63) / 64
                for ((pass, dst) in listOf(panel, panel, panel, crop, panel).withIndex()) {
                    begin(width, height)
                    layer(1, 102, dst = dst)
                    val tracked = pass == 1 || pass == 2 || pass == 4
                    ring.putInt(scene + 20, if (tracked) 2 else 0)
                    if (tracked) {
                        if (pass == 2) {
                            words.put((height - 1) * pitch + width - 1, 0x00215bad)
                            ring.putLong(bands + (height - 1) / bandHeight * 8, sequence.toLong())
                        } else {
                            for (y in 0 until height step bandHeight)
                                ring.putLong(bands + y / bandHeight * 8, sequence.toLong())
                        }
                    }
                    publish(false)
                    if (pitch != width && pass == 1) {
                        val short = data.duplicate().apply { limit(capacity() - 1) }.slice()
                        val incomplete = SharedScanout(short, width, height, pitch * 4, ring, frame.gpuSocket)
                        check(gpu.drain(handle, incomplete) == 0L)
                    }
                    val shown = gpu.drain(handle, frame)
                    check(shown ushr 32 == sequence.toLong() && shown.toInt() != 0)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer[0])
                    GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                        GLES30.GL_TEXTURE_2D, shown.toInt(), 0)
                    GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, output)
                    check(GLES30.glGetError() == GLES30.GL_NO_ERROR)
                    val actual = output.asIntBuffer()
                    for (y in 0 until height) for (x in 0 until width) {
                        val bgra = words.get(y * pitch + x)
                        val expected = if (x >= dst[0] && x < dst[0] + dst[2] && y >= dst[1] && y < dst[1] + dst[3])
                            Color.rgb(Color.blue(bgra), Color.green(bgra), Color.red(bgra)) else Color.BLACK
                        check(actual.get(y * width + x) == expected) { "stream pixel ($x,$y), pitch $pitch, pass $pass" }
                    }
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                }
            }
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, framebuffer, 0)
            gpu.release(handle, true)
        }
    }

    @android.annotation.TargetApi(33)
    private fun verifyComposedOutputs() {
        val width = 7
        val height = 5
        val pitch = width + 2
        val panel = intArrayOf(0, 0, width, height)
        val data = ByteBuffer.allocateDirect(pitch * height * 4).order(ByteOrder.LITTLE_ENDIAN)
        ring = ByteBuffer.allocateDirect(0x110000).order(ByteOrder.LITTLE_ENDIAN)
        val frame = SharedScanout(data, width, height, pitch * 4, ring, File(targetContext.cacheDir, "held-outputs"))
        val gpu = GuestGpu(ring)
        val handle = gpu.create(width, height)
        check(handle != 0L)
        val framebuffer = IntArray(1)
        GLES30.glGenFramebuffers(1, framebuffer, 0)
        var output: DirectScanout? = null
        try {
            assertEquals("GL state before buffer import", GLES30.GL_NO_ERROR, GLES30.glGetError())
            output = DirectScanout.create(view.surfaceControl, 4, 4, gpu, handle) ?: return
            assertEquals("Guest buffer import", GLES30.GL_NO_ERROR, GLES30.glGetError())
            val usage = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                HardwareBuffer.USAGE_COMPOSER_OVERLAY
            if (!HardwareBuffer.isSupported(width, height, HardwareBuffer.RGBA_8888, 1, usage)) return
            HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888, 1, usage).use { buffer ->
                if (!gpu.importOutput(handle, 3, buffer)) return
                check(!gpu.importOutput(handle, 3, buffer)) { "Duplicate composition slot accepted" }
                gpu.setOutputPoolEnabled(handle, true, false)
                check(gpu.importOutput(handle, 3, buffer)) { "Partial composition pool could not be rebuilt" }
                gpu.setOutputPoolEnabled(handle, true, false)
            }
            if (!output.allocate(true, width, height)) return
            assertEquals("Composed buffer import", GLES30.GL_NO_ERROR, GLES30.glGetError())
            ring.putInt(channel, 0x484b4c31)
            ring.putInt(channel + 4, 0x484b4c31)
            ticket = 0
            val expected = IntArray(width * height) { Color.BLACK }
            for (y in 0 until height) {
                ring.putLong(bands + y * 8, 1)
                for (x in 0 until width) data.putInt((y * pitch + x) * 4, Color.BLACK)
            }
            fun pixelsOf(texture: Int): IntArray {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer[0])
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, texture, 0)
                val pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
                GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
                check(GLES30.glGetError() == GLES30.GL_NO_ERROR)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                return IntArray(expected.size).also { pixels.asIntBuffer().get(it) }
            }
            fun submit(y: Int, level: Int): Pair<Int, Int> {
                begin(width, height)
                layer(1, 102, dst = panel)
                ring.putInt(scene + 20, 2)
                ring.putLong(bands + y * 8, sequence.toLong())
                for (x in 0 until width) {
                    val red = level + x
                    val blue = 255 - red
                    expected[y * width + x] = Color.rgb(blue, y, red)
                    data.putInt((y * pitch + x) * 4, Color.argb(x, red, y, blue))
                }
                publish(false)
                val shown = gpu.drain(handle, frame)
                check(shown ushr 32 == sequence.toLong() && shown.toInt() != 0) {
                    "Swap $sequence returned $shown with GL error ${GLES30.glGetError()} and ack ${ring.getInt(28)}"
                }
                check(pixelsOf(shown.toInt()).contentEquals(expected)) { "Wrong pixels after swap $sequence" }
                return gpu.outputSlot(handle, shown.toInt()) to shown.toInt()
            }
            val held = mutableMapOf<Int, Pair<Int, IntArray>>()
            val firstFrame = sequence + 1L
            val rects = IntArray(12)
            for (y in listOf(0, 2, 4)) {
                val (slot, texture) = submit(y, y + 24)
                check(slot >= 3 && slot !in held)
                if (held.isNotEmpty()) {
                    val previous = held.keys.first()
                    val count = gpu.outputDamage(handle, slot, previous, firstFrame, rects)
                    val expectedRows = (2..y step 2).flatMap { listOf(0, it, width, it + 1) }
                    assertEquals("Damage from held frame", expectedRows, rects.take(count * 4))
                    assertEquals("Stale frame history", -1, gpu.outputDamage(handle, slot, previous, firstFrame - 1, rects))
                }
                held[slot] = texture to expected.copyOf()
                gpu.setOutputSubmitted(handle, slot, true)
            }
            begin(width, height)
            publish(false)
            val unchanged = gpu.drain(handle, frame)
            assertEquals("Unchanged frame acknowledged with every buffer held", sequence.toLong(), unchanged ushr 32)
            assertEquals("Unchanged frame uses the submitted texture", held.values.last().first, unchanged.toInt())
            repeat(2) { check(submit(3 + it, 100 + it).first == -1) }
            for ((texture, pixels) in held.values) check(pixelsOf(texture).contentEquals(pixels))
            val released = held.keys.first()
            gpu.setOutputSubmitted(handle, released, false)
            check(submit(0, 128).first == released)
            begin(width, height)
            layer(1, 0)
            ring.putInt(scene + 20, 0)
            layer(0, 101, 51, draw(51, 101, 'G', 'R'), panel)
            publish(true)
            val direct = gpu.drain(handle, frame)
            check(direct ushr 32 == sequence.toLong() && gpu.outputSlot(handle, direct.toInt()) in 0..2)
            for ((slot, saved) in held) {
                if (slot != released) check(pixelsOf(saved.first).contentEquals(saved.second))
            }
            begin(width, height)
            layer(0, 0)
            layer(1, 102, dst = panel)
            layer(3, 101, 51, ticket, panel)
            ring.putInt(scene + 20, 2)
            publish(false)
            val covered = gpu.drain(handle, frame)
            assertEquals("Covered frame uses the released slot", released, gpu.outputSlot(handle, covered.toInt()))
            gpu.setOutputSubmitted(handle, released, true)
            begin(width, height)
            data.putInt((2 * pitch + 1) * 4, Color.WHITE)
            expected[2 * width + 1] = Color.WHITE
            ring.putLong(bands + 2 * 8, sequence.toLong())
            publish(false)
            val coveredUpdate = gpu.drain(handle, frame)
            assertEquals("Covered CPU write acknowledged", sequence.toLong(), coveredUpdate ushr 32)
            assertEquals("Covered CPU write reuses the displayed buffer", covered.toInt(), coveredUpdate.toInt())
            gpu.setOutputSubmitted(handle, held.keys.first { it != released }, false)
            begin(width, height)
            layer(3, 0)
            publish(false)
            val uncovered = gpu.drain(handle, frame)
            assertEquals("Uncovered frame acknowledged", sequence.toLong(), uncovered ushr 32)
            check(pixelsOf(uncovered.toInt()).contentEquals(expected)) { "Covered band writes missing after reveal" }
            for (slot in held.keys) gpu.setOutputSubmitted(handle, slot, false)
            begin(width, height)
            val green = draw(62, 202, 'G', 'G')
            layer(2, 202, 62, green, intArrayOf(-1, 1, 4, 3))
            layer(3, 202, 62, green, intArrayOf(3, 1, width - 2, 3))
            fun checkStrip(gap: Boolean): Int {
                publish(false)
                val shown = gpu.drain(handle, frame)
                assertEquals("Band scene acknowledged", sequence.toLong(), shown ushr 32)
                val pixels = pixelsOf(shown.toInt())
                for (y in 0 until height) for (x in 0 until width) {
                    val hidden = y in 1..3 && !(gap && x == 3)
                    assertEquals("Band pixel ($x,$y)", if (hidden) Color.GREEN else expected[y * width + x],
                        pixels[y * width + x])
                }
                return shown.toInt()
            }
            val coveredStrip = checkStrip(false)
            val coveredSequence = sequence.toLong()
            val stripSlot = gpu.outputSlot(handle, coveredStrip)
            check(stripSlot >= 3)
            gpu.setOutputSubmitted(handle, stripSlot, true)
            fun writeRow(y: Int, color: Int) {
                for (x in 0 until width) {
                    data.putInt((y * pitch + x) * 4, color)
                    expected[y * width + x] = color
                }
                ring.putLong(bands + y * 8, sequence.toLong())
            }
            for (color in listOf(Color.WHITE, Color.GRAY)) {
                begin(width, height)
                writeRow(2, color)
                assertEquals("Two adjacent windows conceal a changed row", coveredStrip, checkStrip(false))
            }
            begin(width, height)
            writeRow(3, Color.WHITE)
            writeRow(4, Color.LTGRAY)
            val adjacent = checkStrip(false)
            val adjacentSlot = gpu.outputSlot(handle, adjacent)
            check(adjacentSlot >= 3 && adjacentSlot != stripSlot)
            val count = gpu.outputDamage(handle, adjacentSlot, stripSlot, coveredSequence, rects)
            assertEquals("Only the exposed adjacent band is damaged", 1, count)
            assertEquals("Exposed band coordinates", listOf(0, 4, width, 5), rects.take(4))
            gpu.setOutputSubmitted(handle, stripSlot, false)
            begin(width, height)
            layer(3, 202, 62, green, intArrayOf(4, 1, width - 3, 3))
            checkStrip(true)
            val window = intArrayOf(-1, 1, 4, 2)
            fun windowFrame(x: Int = 0, y: Int = 1, color: Int = Color.WHITE, dst: IntArray = window,
                            external: Boolean = true): Int {
                begin(width, height)
                layer(0, 202, 62, green, panel)
                layer(1, 102, dst = dst)
                layer(2, 0)
                layer(3, 0)
                ring.putInt(scene + 20, 0)
                data.putInt((y * pitch + x) * 4, color)
                publish(false)
                val shown = gpu.drain(handle, frame)
                assertEquals("Window acknowledged", sequence.toLong(), shown ushr 32)
                val pixels = pixelsOf(shown.toInt())
                for (py in 0 until height) for (px in 0 until width) {
                    val inside = px in dst[0] until dst[0] + dst[2] && py in dst[1] until dst[1] + dst[3]
                    val value = if (inside) data.getInt((py * pitch + px) * 4) else Color.GREEN
                    assertEquals("Clipped window pixel ($px,$py)", value, pixels[py * width + px])
                }
                return gpu.outputSlot(handle, shown.toInt()).also { check(if (external) it in 3..5 else it == -1) }
            }
            for (y in 1..2) for (x in 0..2) data.putInt((y * pitch + x) * 4, Color.WHITE)
            var heldWindow = windowFrame()
            var heldSequence = sequence.toLong()
            gpu.setOutputSubmitted(handle, heldWindow, true)
            fun checkWindowDamage(slot: Int, coordinates: List<Int>) {
                assertEquals("Window damage rectangle count", 1,
                    gpu.outputDamage(handle, slot, heldWindow, heldSequence, rects))
                assertEquals("Window damage since held frame", coordinates, rects.take(4))
            }
            checkWindowDamage(windowFrame(2, 2, Color.BLACK), listOf(2, 2, 3, 3))
            checkWindowDamage(windowFrame(1, 1, Color.GRAY), listOf(1, 1, 3, 3))
            windowFrame(dst = intArrayOf(0, 1, 2, 2))
            val resizedWindow = windowFrame()
            checkWindowDamage(resizedWindow, listOf(0, 1, 3, 3))
            gpu.setOutputSubmitted(handle, heldWindow, false)
            heldWindow = resizedWindow
            heldSequence = sequence.toLong()
            gpu.setOutputSubmitted(handle, heldWindow, true)
            repeat(7) { windowFrame(2, 2, if (it % 2 == 0) Color.GRAY else Color.BLACK) }
            checkWindowDamage(windowFrame(2, 2, Color.WHITE), listOf(0, 1, 3, 3))
            gpu.setOutputSubmitted(handle, heldWindow, false)
            fun paintWindow(x: Int, y: Int, colors: List<Int>): Int {
                for (row in 0..1) for (col in 0..2)
                    data.putInt(((y + row) * pitch + x + col) * 4, colors[3 * row + col])
                return windowFrame(x, y, colors.first(), intArrayOf(x, y, 3, 2))
            }
            fun move(x: Int, y: Int, nx: Int, ny: Int, before: List<Int>, after: List<Int>, damage: List<Int>) {
                val retained = paintWindow(x, y, before)
                val seq = sequence.toLong()
                gpu.setOutputSubmitted(handle, retained, true)
                val next = paintWindow(nx, ny, after)
                val count = gpu.outputDamage(handle, next, retained, seq, rects)
                assertEquals("Window move rectangle count", damage.size / 4, count)
                assertEquals("Window move ($x,$y) to ($nx,$ny) damage", damage, rects.take(4 * count))
                gpu.setOutputSubmitted(handle, retained, false)
            }
            val gray = Color.GRAY
            val white = Color.WHITE
            val rows = listOf(gray, gray, gray, white, white, white)
            val cols = listOf(gray, white, gray, gray, white, gray)
            move(1, 1, 2, 1, rows, rows, listOf(1, 1, 2, 3, 4, 1, 5, 3))
            move(2, 1, 1, 1, rows, rows, listOf(4, 1, 5, 3, 1, 1, 2, 3))
            move(1, 1, 3, 1, rows, rows, listOf(1, 1, 3, 3, 4, 1, 6, 3))
            move(1, 1, 1, 2, cols, cols, listOf(1, 1, 4, 2, 1, 3, 4, 4))
            move(1, 2, 1, 1, cols, cols, listOf(1, 3, 4, 4, 1, 1, 4, 2))
            move(1, 1, 3, 1, cols, cols, listOf(1, 1, 3, 3, 4, 1, 6, 3))
            move(1, 1, 2, 1, cols, cols, listOf(1, 1, 2, 3, 2, 1, 5, 3))
            move(1, 1, 2, 1, rows, List(6) { white }, listOf(1, 1, 2, 3, 2, 1, 5, 3))
            move(1, 1, 2, 2, rows, rows, listOf(1, 1, 5, 4))
            val corner = listOf(gray, white, white, gray, gray, gray)
            move(1, 1, 2, 1, corner, corner, listOf(1, 1, 2, 3, 2, 1, 3, 2, 4, 1, 5, 3))
            move(2, 1, 1, 1, corner, corner, listOf(4, 1, 5, 3, 2, 1, 3, 2, 1, 1, 2, 3))
            move(1, 1, 1, 2, corner, corner, listOf(1, 1, 4, 2, 2, 2, 4, 3, 1, 3, 4, 4))
            move(1, 2, 1, 1, corner, corner, listOf(1, 3, 4, 4, 2, 2, 4, 3, 1, 1, 4, 2))
            val last = listOf(gray, gray, gray, gray, gray, white)
            move(1, 1, 2, 1, last, last, listOf(1, 1, 2, 3, 3, 2, 4, 3, 4, 1, 5, 3))
            val slots = listOf(Color.GRAY, Color.WHITE, Color.BLACK).map { color ->
                windowFrame(color = color).also { gpu.setOutputSubmitted(handle, it, true) }
            }
            assertEquals("All composition framebuffers used", setOf(3, 4, 5), slots.toSet())
            windowFrame(color = Color.LTGRAY, external = false)
            windowFrame(color = Color.DKGRAY, external = false)
            gpu.setOutputSubmitted(handle, slots.first(), false)
            assertEquals("Rendering resumes in the released framebuffer", slots.first(), windowFrame())
            slots.forEach { gpu.setOutputSubmitted(handle, it, false) }
            Log.i("HakiOSReplay", "Verified held composition buffers, EGL fallback, release and different output sizes")
        } finally {
            output?.close()
            GLES30.glDeleteFramebuffers(1, framebuffer, 0)
            gpu.release(handle, true)
        }
    }

    private fun firstPresentationTick(period: Long): Long {
        val phase = phaseMs ?: return System.nanoTime()
        val ready = CountDownLatch(1)
        var vsync = 0L
        runOnMainSync {
            Choreographer.getInstance().postFrameCallback {
                vsync = it
                ready.countDown()
            }
        }
        check(ready.await(2, TimeUnit.SECONDS)) { "No display refresh callback" }
        val origin = vsync + TimeUnit.MILLISECONDS.toNanos(phase.toLong())
        val earliest = System.nanoTime() + period
        return origin + ((earliest - origin + period - 1) / period) * period
    }

    private fun measureIdle() {
        SystemClock.sleep(350)
        val tasks = File("/proc/self/task")
        val main = File(tasks, android.os.Process.myPid().toString())
        val reader = tasks.listFiles()?.firstOrNull {
            runCatching { File(it, "comm").readText().trim() }.getOrNull() == "HakiOS-GPU-noti"
        }
        fun counters(task: File?) = task?.let {
            runCatching { File(it, "schedstat").readText().trim().split(Regex("\\s+")).map(String::toLong) }.getOrNull()
        }
        val mainBefore = counters(main)
        val readerBefore = counters(reader)
        android.os.Trace.beginSection("HakiOS idle replay")
        val start = System.nanoTime()
        try { SystemClock.sleep(idleMs) } finally { android.os.Trace.endSection() }
        val end = System.nanoTime()
        fun logSchedule(thread: String, before: List<Long>?, after: List<Long>?) {
            if (before != null && after != null && before.size >= 3 && after.size >= 3)
                Log.i("HakiOSReplay", "idle_schedule $thread $start $end ${after[0] - before[0]} ${after[2] - before[2]}")
        }
        logSchedule("main", mainBefore, counters(main))
        logSchedule("reader", readerBefore, counters(reader))
    }

    private fun publishPresentation(frame: SharedScanout, notify: (Int) -> Unit) {
        val width = frame.width
        val height = frame.height
        val pitch = frame.stride / 4
        val words = frame.pixels.asIntBuffer()
        val until = SystemClock.uptimeMillis() + 5000
        while (ring.getInt(4) == 0 && SystemClock.uptimeMillis() < until) SystemClock.sleep(10)
        check(ring.getInt(4) == 0x484b474c)
        onRenderer {
            ring.putInt(channel, 0x484b4c31)
            ring.putInt(channel + 4, 0x484b4c31)
            sequence = 8000
            ticket = 0
        }
        val blue = IntArray(96) { Color.BLUE }
        val panel = intArrayOf(0, 0, width, height)
        val cpuRows = if (denseCpuPresentation)
            listOf(Color.YELLOW, Color.CYAN, Color.GREEN, Color.RED).map { color -> IntArray(width) { color } }
        else emptyList()
        var refreshRate = 0f
        runOnMainSync { refreshRate = checkNotNull(view.display).refreshRate }
        check(refreshRate.isFinite() && refreshRate > 0f)
        val period = (1e9 / refreshRate).toLong()
        if (collectSamples) measurements.add("period $period")
        phaseMs?.let { require(TimeUnit.MILLISECONDS.toNanos(it.toLong()) < period) { "phaseMs exceeds one refresh at $refreshRate Hz" } }
        Log.i("HakiOSReplay", "presentation_refresh $refreshRate $period")
        var next = firstPresentationTick(period)
        repeat(92) { i ->
            val first = i >= 12 && (i - 12) % burstFrames == 0
            val isolate = first && burstFrames < 80
            if (first && idleMs > 0) {
                measureIdle()
                next = firstPresentationTick(period)
            }
            TimeUnit.NANOSECONDS.sleep(next - System.nanoTime())
            var publishedAt = 0L
            onRenderer {
                begin(width, height)
                if (denseCpuPresentation) {
                    val phase = (i % 2) * 2
                    for (y in 0 until height) {
                        words.position(y * pitch)
                        words.put(cpuRows[phase + if (y < height / 2) 0 else 1])
                    }
                    ring.putInt(scene + 20, 2)
                    val bandHeight = (height + 63) / 64
                    for (y in 0 until height step bandHeight) ring.putLong(bands + y / bandHeight * 8, sequence.toLong())
                } else if (i == 0) layer(0, 101, 51, draw(51, 101, 'G', 'R'), panel)
                val x = (i / holdFrames % 48) * 8
                for (y in 64 until 160) {
                    words.position(y * pitch + x)
                    words.put(blue)
                }
                layer(1, 102, dst = if (denseCpuPresentation) panel else intArrayOf(x, 64, 96, 96))
                publish(false)
                if (phaseMs != null || isolate || collectSamples) publishedAt = System.nanoTime()
            }
            notify(i)
            if (phaseMs != null) Log.i("HakiOSReplay", "source $sequence $next $publishedAt")
            val deadline = SystemClock.uptimeMillis() + 3000
            while (ring.getInt(28) != sequence && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(1)
            check(ring.getInt(28) == sequence) { "Presentation replay timed out at $sequence" }
            val now = System.nanoTime()
            if (collectSamples) {
                check(guestRefreshHz(view.display?.refreshRate) == guestRefreshHz(refreshRate)) { "Refresh changed during presentation" }
                measurements.add("publish $sequence $publishedAt $now")
            }
            if (withholdNotification(i) && phaseMs != null)
                Log.i("HakiOSReplay", "silent_ack $sequence $now")
            if (isolate) {
                Log.i("HakiOSReplay", "isolated_frame $sequence")
                completionProbe?.let { mode ->
                    var started = 0L
                    var ended = 0L
                    onRenderer {
                        check(android.opengl.EGL14.eglGetCurrentContext() != android.opengl.EGL14.EGL_NO_CONTEXT)
                        started = System.nanoTime()
                        if (mode == "finish") GLES30.glFinish()
                        ended = System.nanoTime()
                        if (mode == "finish") check(GLES30.glGetError() == GLES30.GL_NO_ERROR)
                    }
                    Log.i("HakiOSReplay", "completion_probe $mode $sequence $publishedAt $started $ended")
                }
                TimeUnit.NANOSECONDS.sleep(now + TimeUnit.MILLISECONDS.toNanos(100) - System.nanoTime())
                isolatedFrames.add(IsolatedFrame(sequence, publishedAt, now, System.nanoTime()))
                next = firstPresentationTick(period)
                return@repeat
            }
            next += period
            if (next < now) next = if (phaseMs == null) now else next + ((now - next + period - 1) / period) * period
        }
    }

    private fun withholdNotification(index: Int) = index >= 12 && (index - 12) % burstFrames < silentFrames

    private fun replayPresentation() {
        val width = 563
        val height = 1218
        val pitch = width + 2
        val data = ByteBuffer.allocateDirect(pitch * height * 4).order(ByteOrder.LITTLE_ENDIAN)
        ring = ByteBuffer.allocateDirect(0x110000).order(ByteOrder.LITTLE_ENDIAN)
        val path = File(targetContext.cacheDir, "presentation-${SystemClock.elapsedRealtimeNanos()}")
        val frame = SharedScanout(data, width, height, pitch * 4, ring, path)
        try {
            LocalSocket().use { listener ->
                listener.bind(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                Os.listen(listener.fileDescriptor, 1)
                runOnMainSync { view.attach(frame) }
                val poll = StructPollfd().apply { fd = listener.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                check(Os.poll(arrayOf(poll), 5000) == 1) { "GPU notification socket connection timed out" }
                var peer: FileDescriptor? = Os.accept(listener.fileDescriptor, null)
                val wake = byteArrayOf(0x1e)
                try {
                    val workers = List(cpuWorkers) { index ->
                        Thread({
                            val data = ByteArray(8192)
                            val crc = java.util.zip.CRC32()
                            val started = System.nanoTime()
                            var blocks = 0L
                            while (!Thread.currentThread().isInterrupted) {
                                crc.update(data)
                                blocks++
                            }
                            Log.i("HakiOSReplay", "cpu_work $index $blocks ${crc.value} $started ${System.nanoTime()}")
                        }, "Replay-CPU-$index")
                    }
                    try {
                        workers.forEach { it.start() }
                        publishPresentation(frame) { i ->
                            if (disconnectDuringReplay && i == 12) {
                                Os.close(checkNotNull(peer))
                                peer = null
                            }
                            if (peer == null && Os.poll(arrayOf(poll), 0) > 0) {
                                peer = Os.accept(listener.fileDescriptor, null)
                                Log.i("HakiOSReplay", "reconnected $sequence")
                            }
                            if (!withholdNotification(i))
                                peer?.let { check(Os.write(it, wake, 0, 1) == 1) }
                        }
                    } finally {
                        workers.forEach { it.interrupt() }
                        workers.forEach { it.join() }
                    }
                } finally { peer?.let(Os::close) }
            }
        } finally { path.delete() }
        val origin = IntArray(2)
        runOnMainSync { view.getLocationOnScreen(origin) }
        val scale = minOf(view.width.toFloat() / width, view.height.toFloat() / height)
        val left = origin[0] + (view.width - (width * scale).toInt()) / 2
        val top = origin[1] + (view.height - (height * scale).toInt()) / 2
        val deadline = SystemClock.uptimeMillis() + 3000
        val overlayX = (91 / holdFrames % 48) * 8
        val columns = 4 until width step 8
        val expected = columns.map { if (it in overlayX until overlayX + 96) Color.BLUE else Color.GREEN } + Color.RED
        var actual: List<Int>
        do {
            SystemClock.sleep(40)
            val screen = uiAutomation.takeScreenshot()
            try {
                actual = columns.map { screen.getPixel(left + (it * scale).toInt(), top + (110 * scale).toInt()) } +
                    screen.getPixel(left + (40 * scale).toInt(), top + (1100 * scale).toInt())
            } finally { screen.recycle() }
            if (actual == expected) {
                if (surfaceLatency) recordSurfaceLatency()
                return
            }
        } while (SystemClock.uptimeMillis() < deadline)
        assertEquals("Final presented pixels", expected, actual)
    }

    private fun verifyNotificationRecovery() {
        val path = File(targetContext.cacheDir, "notify-${SystemClock.elapsedRealtimeNanos()}")
        ring = ByteBuffer.allocateDirect(0x110000).order(ByteOrder.LITTLE_ENDIAN)
        val frame = SharedScanout(pixels, 4, 4, stride, ring, path)
        val touch = 0x1000
        val notifyReady = touch + 16 + 64 * 52 + 16
        val origin = viewLocation()
        fun awaitWord(offset: Int, value: Int) {
            val deadline = SystemClock.uptimeMillis() + 3000
            while (ring.getInt(offset) != value && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(5)
            assertEquals("Shared word $offset", value, ring.getInt(offset))
        }
        fun readable(fd: FileDescriptor, timeout: Int): Boolean {
            val poll = StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
            return Os.poll(arrayOf(poll), timeout) > 0 && poll.revents.toInt() and OsConstants.POLLIN != 0
        }
        fun expectBytes(fd: FileDescriptor, vararg expected: Int) {
            val pending = expected.toMutableSet()
            val bytes = ByteArray(16)
            val deadline = SystemClock.uptimeMillis() + 2000
            while (pending.isNotEmpty()) {
                val remaining = deadline - SystemClock.uptimeMillis()
                check(remaining > 0 && readable(fd, remaining.toInt())) { "Missing notification bytes $pending" }
                val n = Os.read(fd, bytes, 0, bytes.size)
                check(n > 0)
                for (i in 0 until n) pending.remove(bytes[i].toInt())
            }
        }
        fun awaitSwapCompletion(peer: FileDescriptor, stage: String) {
            val deadline = SystemClock.uptimeMillis() + 2000
            val bytes = ByteArray(16)
            do {
                val remaining = deadline - SystemClock.uptimeMillis()
                check(remaining > 0 && readable(peer, remaining.toInt())) { "$stage missing GPU completion for $sequence" }
                val count = Os.read(peer, bytes, 0, bytes.size)
                check(count > 0)
                if ((0 until count).any { bytes[it] == 0x1d.toByte() }) {
                    if (ring.getInt(28) == sequence) return
                    ring.putInt(0x400, 1)
                    if (ring.getInt(28) == sequence) return
                }
            } while (SystemClock.uptimeMillis() < deadline)
            error("$stage did not acknowledge swap $sequence")
        }
        fun listen(action: (FileDescriptor) -> Unit) {
            try {
                LocalSocket().use {
                    it.bind(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    Os.listen(it.fileDescriptor, 1)
                    action(it.fileDescriptor)
                }
            } finally { path.delete() }
        }
        fun accept(fd: FileDescriptor, action: (FileDescriptor) -> Unit) {
            check(readable(fd, 3000)) { "Notification channel did not connect" }
            val peer = Os.accept(fd, null)
            try { action(peer) } finally { Os.close(peer) }
        }
        fun withUiBlocked(stage: String, action: () -> Unit) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            view.post {
                val begin = System.nanoTime()
                entered.countDown()
                if (surfaceLatency) {
                    SystemClock.sleep(150)
                    Log.i("HakiOSReplay", "ui_hold $stage $begin ${System.nanoTime()}")
                } else release.await()
            }
            try {
                check(entered.await(2, TimeUnit.SECONDS))
                action()
            } finally { release.countDown() }
        }
        fun silentSwap(peer: FileDescriptor, stage: String, top: Char, bottom: Char) {
            var published = 0L
            onRenderer {
                begin()
                layer(0, 101, 51, draw(51, 101, top, bottom))
                publish(false)
                ring.putInt(0x400, 1)
                published = System.nanoTime()
            }
            awaitSwapCompletion(peer, stage)
            val acknowledged = System.nanoTime()
            assertEquals(stage, sequence, ring.getInt(28))
            Log.i("HakiOSReplay", "silent_recovery $stage $sequence $published $acknowledged")
            if (surfaceLatency) {
                SystemClock.sleep(recoverySampleDelayMs)
                Log.i("HakiOSReplay", "isolated_frame $sequence")
                recordSurfaceLatency(listOf(IsolatedFrame(sequence, published, acknowledged, System.nanoTime())))
            } else {
                expect(stage, top.toString().repeat(8) + bottom.toString().repeat(8), origin = origin)
            }
        }
        runOnMainSync { view.attach(frame) }
        awaitWord(4, 0x484b474c)
        SystemClock.sleep(160)
        ring.putInt(touch, 0x484b5432)
        ring.putInt(notifyReady, 1)
        check(frame.sendTouches(1, IntArray(10)))
        ring.putInt(0x400, 1)
        listen { fd -> accept(fd) { peer -> expectBytes(peer, 0x1f, 0x1d) } }
        awaitWord(0x404, 0)
        onRenderer {
            ring.putInt(channel, 0x484b4c31)
            ring.putInt(channel + 4, 0x484b4c31)
            sequence = 9000
            ticket = 0
            begin()
            layer(0, 101, 51, draw(51, 101, 'B', 'Y'))
            publish(false)
        }
        expect("Output after disconnect before the first notification", "BBBB/BBBB/YYYY/YYYY")
        if (surfaceLatency) {
            val side = minOf(view.width, view.height)
            val left = origin[0] + (view.width - side) / 2
            val top = origin[1] + (view.height - side) / 2
            Log.i("HakiOSReplay", "recovery_reference $left $top $side")
        }
        ring.putInt(touch + 4, ring.getInt(touch + 8))
        ring.putInt(notifyReady + 4, 1)
        check(frame.sendTouches(0, IntArray(10)))
        listen { fd ->
            accept(fd) { peer ->
                expectBytes(peer, 0x1f)
                withUiBlocked("first_on_connection") {
                    silentSwap(peer, "first_on_connection", 'G', 'R')
                }
                withUiBlocked("after_notification") {
                    onRenderer {
                        begin()
                        layer(0, 101, 51, draw(51, 101, 'B', 'Y'))
                        publish(false)
                        ring.putInt(0x400, 1)
                    }
                    check(Os.write(peer, byteArrayOf(0x1e), 0, 1) == 1)
                    awaitSwapCompletion(peer, "after_notification")
                    assertEquals("GPU work without UI refresh polling", sequence, ring.getInt(28))
                    silentSwap(peer, "after_notification", 'G', 'R')
                }
                expect("Reconnected GPU output after a lost notification", "GGGG/GGGG/RRRR/RRRR")
                runOnMainSync { view.onPause() }
                SystemClock.sleep(80)
                runOnMainSync { view.onResume() }
                onRenderer {}
                SystemClock.sleep(50)
                withUiBlocked("first_after_resume") { silentSwap(peer, "first_after_resume", 'B', 'Y') }
                expect("Resumed output without a new notification", "BBBB/BBBB/YYYY/YYYY")
            }
        }
        awaitWord(0x404, 0)
        runOnMainSync { view.onPause() }
        listen { fd ->
            check(!readable(fd, 300)) { "Retried while paused" }
            runOnMainSync { view.onResume() }
            accept(fd) {
                awaitWord(0x404, 1)
                runOnMainSync { view.onPause() }
                SystemClock.sleep(80)
            }
        }
        awaitWord(0x404, 0)
        runOnMainSync { view.onResume() }
        runOnMainSync { view.attach(null) }
        listen { fd -> check(!readable(fd, 300)) { "Detached scanout reconnected" } }
        Log.i("HakiOSReplay", "Verified delayed notification server, reconnect, queued input, GPU completion, pause and detach")
    }

    private fun recordSurfaceLatency(probes: List<IsolatedFrame> = isolatedFrames) {
        fun read(option: String, argument: String = ""): String {
            val started = System.nanoTime()
            val pipes = uiAutomation.executeShellCommandRw("sh")
            val output = ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { input ->
                ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).bufferedWriter().use { it.appendLine("dumpsys SurfaceFlinger --$option $argument") }
                input.readText()
            }
            Log.i("HakiOSReplay", "surface_query $option $started ${System.nanoTime()}")
            return output
        }
        val layers = Regex("""HakiOS GPU#\d+""").findAll(read("list")).map { it.value }.distinct().toList()
        check(layers.size == 1) { "Expected one HakiOS output layer, found $layers" }
        Log.i("HakiOSReplay", "surface_layer ${layers.single()}")
        val dump = read("latency", "'${layers.single()}'")
        if (collectSamples) measurements.add("surface_period ${dump.lineSequence().first().trim().toLong()}")
        val triple = Regex("""(\d+)\s+(\d+)\s+(\d+)""")
        val frames = mutableSetOf<SurfaceFrame>()
        for (line in dump.lineSequence()) {
            val row = triple.matchEntire(line.trim()) ?: continue
            val desired = row.groupValues[1].toLong()
            val shown = row.groupValues[2].toLong()
            val ready = row.groupValues[3].toLong()
            if (desired <= 0 || shown < desired || shown == Long.MAX_VALUE) continue
            frames.add(SurfaceFrame(desired, shown, ready))
            Log.i("HakiOSReplay", "surface_frame $desired $shown $ready")
        }
        check(frames.isNotEmpty()) { "SurfaceFlinger did not return presentation timestamps" }
        if (collectSamples) {
            for (frame in frames) measurements.add("present ${frame.desired} ${frame.shown} ${frame.ready}")
        }
        for (probe in probes) {
            val matches = frames.filter { it.desired >= probe.published && it.desired < probe.heldUntil }
            val match = matches.singleOrNull()
            if (match == null) {
                Log.i("HakiOSReplay", "first_unmatched ${probe.sequence} ${matches.size}")
            } else {
                val (desired, shown, ready) = match
                Log.i("HakiOSReplay", "first_presented ${probe.sequence} ${probe.published} ${probe.acknowledged} $desired $ready $shown")
            }
        }
    }

    private fun benchmarkComposition() {
        val width = 563
        val height = 1218
        val pitch = width + 2
        val panel = intArrayOf(0, 0, width, height)
        val data = ByteBuffer.allocateDirect(pitch * height * 4).order(ByteOrder.LITTLE_ENDIAN)
        val words = data.asIntBuffer()
        val overlay = IntArray(96) { Color.BLUE }
        val glyph = Array(96) { y -> IntArray(96) { x ->
            if (y in 32..55 && (x in 32..35 || x in 44..47 || (y in 42..45 && x in 32..47))) Color.WHITE else Color.GRAY
        } }
        val detailed = Array(96) { y -> IntArray(96) { x -> ((y * 96 + x) * 7349) or Color.BLACK } }
        val screens = Array(2) { phase ->
            IntArray(pitch * height) { pixel -> (pixel * 7349 xor (phase * 0xffffff)) or Color.BLACK }
        }
        ring = ByteBuffer.allocateDirect(0x110000).order(ByteOrder.LITTLE_ENDIAN)
        val frame = SharedScanout(data, width, height, pitch * 4, ring, File(targetContext.cacheDir, "damage-benchmark"))
        val gpu = GuestGpu(ring)
        val handle = gpu.create(width, height)
        check(handle != 0L)
        val queries = IntArray(1)
        val result = IntArray(1)
        val timer = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty().split(" ").contains("GL_EXT_disjoint_timer_query")
        try {
            if (timer) GLES30.glGenQueries(1, queries, 0)
            ring.putInt(channel, 0x484b4c31)
            ring.putInt(channel + 4, 0x484b4c31)
            ticket = 0
            val workloads = listOf("move", "static", "full-gpu", "full-cpu", "sparse-cpu", "static-cpu",
                "dense-cpu", "covered-cpu", "covered-bands-cpu", "covered-strip-cpu", "window-sparse", "window-dense",
                "move-pattern", "move-vertical", "move-diagonal", "move-glyph", "move-glyph-vertical", "move-detailed")
            val bandRows = (height + 63) / 64
            val bandCount = (height + bandRows - 1) / bandRows
            val revisions = LongArray(bandCount)
            for ((index, workload) in workloads.withIndex()) {
                sequence = (index + 1) * 1000
                val covered = workload.startsWith("covered-")
                val vertical = workload.endsWith("-vertical")
                val horizontal = workload.startsWith("move") && !vertical
                val pattern = when (workload) {
                    "move-glyph", "move-glyph-vertical" -> glyph
                    "move-detailed" -> detailed
                    else -> null
                }
                val wallTimes = mutableListOf<Long>()
                val submitTimes = mutableListOf<Long>()
                val gpuTimes = mutableListOf<Long>()
                for (n in 0 until 92) {
                    begin(width, height)
                    val phase = n % 112
                    val travel = minOf(phase, 112 - phase) * 8
                    val x = if (horizontal) travel else 0
                    val top = if (vertical || workload == "move-diagonal") 32 + travel else 32
                    if (workload.endsWith("-cpu")) {
                        if (workload == "covered-strip-cpu" && n > 0) {
                            val offset = 20 * bandRows * pitch
                            words.position(offset)
                            words.put(screens[n % 2], offset, 20 * bandRows * pitch)
                            revisions.fill(sequence.toLong(), 20, 40)
                        } else if (n == 0 || workload == "full-cpu" || workload == "dense-cpu" || covered) {
                            words.position(0)
                            words.put(screens[n % 2])
                            revisions.fill(sequence.toLong())
                        } else if (workload == "sparse-cpu") {
                            val band = n % bandCount
                            val y = band * bandRows
                            val offset = y * pitch + n
                            words.put(offset, words.get(offset) xor 0xffffff)
                            revisions[band] = sequence.toLong()
                        }
                        ring.putInt(scene + 20, if (workload == "full-cpu" || workload == "covered-cpu") 0 else 2)
                        revisions.forEachIndexed { b, revision -> ring.putLong(bands + b * 8, revision) }
                        layer(0, 0)
                        layer(1, 102, dst = panel)
                        if (covered && n == 0) {
                            val cover = if (workload == "covered-strip-cpu") intArrayOf(0, 20 * bandRows, width, 20 * bandRows) else panel
                            layer(3, 103, 53, draw(53, 103, 'C', 'C'), cover)
                        }
                    } else {
                        if (n == 0 || workload == "full-gpu") {
                            layer(3, 0)
                            ring.putInt(scene + 20, 0)
                            val content = draw(51, 101, if (n % 2 == 0) 'G' else 'Y', 'R')
                            layer(0, 101, 51, content, panel)
                        }
                        if (workload == "window-dense") overlay.fill(if (n % 2 == 0) Color.WHITE else Color.GRAY)
                        if (workload.startsWith("move-") && n == 0)
                            for (i in overlay.indices) overlay[i] = if (i < 43) Color.WHITE else Color.GRAY
                        for (y in top until top + 96) {
                            words.position(y * pitch + x)
                            words.put(pattern?.get(y - top) ?: overlay)
                        }
                        if (workload == "window-sparse") words.put(33 * pitch + 39, if (n % 2 == 0) Color.WHITE else Color.GRAY)
                        layer(1, 102, dst = intArrayOf(x, top, 96, 96))
                    }
                    publish(false)
                    GLES30.glFinish()
                    if (timer) GLES30.glBeginQuery(0x88bf, queries[0])
                    val start = System.nanoTime()
                    val shown = gpu.drain(handle, frame)
                    val submitted = System.nanoTime()
                    if (timer) GLES30.glEndQuery(0x88bf)
                    GLES30.glFinish()
                    val elapsed = System.nanoTime() - start
                    check(shown ushr 32 == sequence.toLong() && shown.toInt() != 0) { "benchmark swap $sequence" }
                    if (n >= 12) {
                        wallTimes += elapsed
                        submitTimes += submitted - start
                        if (timer) {
                            GLES30.glGetIntegerv(0x8fbb, result, 0)
                            if (result[0] == 0) {
                                GLES30.glGetQueryObjectuiv(queries[0], GLES30.GL_QUERY_RESULT, result, 0)
                                if (result[0] > 0) gpuTimes += result[0].toLong()
                            }
                        }
                    }
                }
                fun distribution(samples: List<Long>): String {
                    if (samples.isEmpty()) return "unavailable"
                    val ordered = samples.sorted()
                    return listOf(50, 95).joinToString("/") { q -> (ordered[(ordered.size * q + 99) / 100 - 1] / 1000).toString() }
                }
                Log.i("HakiOSReplay", "$workload drain_to_finish_p50_p95_us=${distribution(wallTimes)} " +
                    "drain_return_p50_p95_us=${distribution(submitTimes)} " +
                    "gpu_p50_p95_us=${distribution(gpuTimes)} gpu_samples=${gpuTimes.size}")
                val first = sequence - wallTimes.size + 1
                val timings = wallTimes.indices.joinToString(" ") { i -> "${submitTimes[i]},${wallTimes[i]}" }
                if (collectSamples) measurements.add("composition $workload $timings")
                Log.i("HakiOSReplay", "composition_samples $workload $first $timings")
            }
        } finally {
            if (timer) GLES30.glDeleteQueries(1, queries, 0)
            gpu.release(handle, true)
        }
    }

    private fun replayFourLayerSwaps() {
        if (!presentation) {
            verifyClockSampling()
            verifyRefreshNotifications()
            verifyWatchdogTiming()
        }
        val context = targetContext
        val activity = startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val frame = SharedScanout(pixels, 4, 4, stride, ring, File(context.cacheDir, "layer-replay"))
        try {
            runOnMainSync {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                view = GpuScanoutView(activity, splitScanout = !splitReference)
                val texelScale = when {
                    splitReplay -> 1
                    presentation || benchmark || refreshCycle.isNotEmpty() -> 0
                    else -> 63
                }
                if (texelScale > 0) {
                    val side = 4 * texelScale
                    activity.setContentView(view, android.widget.FrameLayout.LayoutParams(side, side, android.view.Gravity.CENTER))
                } else activity.setContentView(view)
                if (!presentation) view.attach(frame)
            }
            if (presentation) {
                replayPresentation()
                return
            }
            if (refreshCycle.isNotEmpty()) verifyRefreshCycle()
            val until = SystemClock.uptimeMillis() + 5000
            while (ring.getInt(4) == 0 && SystemClock.uptimeMillis() < until) SystemClock.sleep(20)
            assertEquals("host ready", 0x484b474c, ring.getInt(4))
            if (collectSamples) onRenderer {
                measurements.add("renderer ${GLES30.glGetString(GLES30.GL_RENDERER)}")
            }
            if (splitReplay) {
                verifySplitWindow()
                return
            }
            check(ring.getInt(0x118) and 8192 != 0) { "four-layer capability missing" }
            onRenderer {
                if (BuildConfig.GUEST_GPU) {
                    val current = android.opengl.EGL14.eglGetCurrentContext()
                    check(current != android.opengl.EGL14.EGL_NO_CONTEXT)
                    val rejected = GpuProbe.checkDevice(0x30000)
                    check(rejected.failure?.contains("当前线程已绑定") == true)
                    check(android.opengl.EGL14.eglGetCurrentContext() == current)
                }
                paint(full, 'G')
                paint(intArrayOf(0, 2, 4, 2), 'R')
                pixels.putInt(16, 0x484b5343)
                pixels.putInt(20, 2)
                view.requestRender()
            }
            expect("boot framebuffer with padded rows", "GGGG/GGGG/RRRR/RRRR", 0)
            onRenderer {
                ring.putInt(channel, 0x484b4c31)
                ring.putInt(channel + 4, 0x484b4c31)
            }
            val corner = intArrayOf(0, 0, 2, 2)
            val center = intArrayOf(1, 1, 2, 2)
            val lower = intArrayOf(1, 2, 2, 2)
            swap(true) { layer(0, 101, 51, draw(51, 101, 'G', 'R')) }
            expect("GPU base", "GGGG/GGGG/RRRR/RRRR")
            swap { layer(1, 102, dst = corner); paint(corner, 'B') }
            expect("blue overlay", "BBGG/BBGG/RRRR/RRRR")
            swap { layer(1, 102, dst = center); paint(center, 'B') }
            expect("moved overlay", "GGGG/GBBG/RBBR/RRRR")
            swap { layer(0, 101, 51, draw(51, 101, 'Y', 'R')) }
            expect("base-only update", "YYYY/YBBY/RBBR/RRRR")
            swap {
                layer(2, 103, 53, draw(53, 103, 'C', 'G'), intArrayOf(-1, 0, 3, 3), intArrayOf(1, 0, 2, 1))
                layer(3, 104, dst = lower)
                paint(lower, 'W')
            }
            expect("four layers and clipped GPU crop", "CCYY/CCBY/CWWR/RWWR")
            onRenderer { draw(51, 101, 'B', 'B') }
            val deadline = SystemClock.uptimeMillis() + 2000
            while (ring.getLong(48) < ticket && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(10)
            assertEquals("GPU write acknowledged", ticket.toLong(), ring.getLong(48))
            onRenderer {
                begin()
                layer(2, 0)
                layer(3, 0)
                paint(center, 'B')
                ring.putInt(24, sequence)
            }
            expect("incomplete transaction", "CCYY/CCBY/CWWR/RWWR", sequence - 1)
            onRenderer { publish(false) }
            expect("retained GPU version", "YYYY/YBBY/RBBR/RRRR")
            swap(true) { layer(0, 101, 51, draw(51, 101, 'G', 'R')); layer(1, 0) }
            expect("restored fullscreen", "GGGG/GGGG/RRRR/RRRR")
            swap { layer(0, 101, 51, ticket, intArrayOf(0, 1, 4, 1)) }
            expect("nearest 4-to-1 sampling", "KKKK/GGGG/KKKK/KKKK")
            swap {
                ring.putInt(scene + 16, 1)
                layer(0, 101, 51, ticket, intArrayOf(0, 1, 4, 2), intArrayOf(0, 1, 4, 1))
            }
            expect("linear sampling clamped inside the crop", "KKKK/GGGG/GGGG/KKKK")
            swap { layer(0, 0); layer(3, 104, dst = lower); paint(lower, 'W') }
            expect("standalone CPU layer", "KKKK/KKKK/KWWK/KWWK")
            swap { layer(3, 0) }
            expect("all layers removed", "KKKK/KKKK/KKKK/KKKK")
            swap {
                layer(0, 101, 51, draw(51, 101, 'Y', 'Y'))
                layer(2, 103, 53, draw(53, 103, 'C', 'C'), intArrayOf(-1, 1, 3, 2))
                layer(3, 104, dst = intArrayOf(2, 1, 3, 2))
                paint(intArrayOf(2, 1, 2, 2), 'W')
            }
            expect("adjacent clipped windows above the background", "YYYY/CCWW/CCWW/YYYY")
            swap { layer(0, 0) }
            expect("black around adjacent windows", "KKKK/CCWW/CCWW/KKKK")
            swap { layer(2, 103, 53, ticket, intArrayOf(-1, 1, 2, 2)) }
            expect("one-pixel gap between clipped windows", "KKKK/CKWW/CKWW/KKKK")
            swap { layer(0, 101, 51, draw(51, 101, 'R', 'R')) }
            expect("background visible through the gap", "RRRR/CRWW/CRWW/RRRR")
            swap { layer(0, 0); layer(2, 0); layer(3, 0) }
            expect("clear after removing the windows", "KKKK/KKKK/KKKK/KKKK")
            for (x in 0..3) {
                val dst = intArrayOf(x, 1, 1, 1)
                swap { layer(1, 102, dst = dst); paint(dst, 'B') }
                expect("moving pixel $x", "KKKK/" + "KKKK".replaceRange(x, x + 1, "B") + "/KKKK/KKKK")
            }
            swap { paint(intArrayOf(3, 1, 1, 1), 'W') }
            expect("CPU write with unchanged descriptor", "KKKK/KKKW/KKKK/KKKK")
            swap { layer(1, 102, dst = center); paint(center, 'B'); layer(2, 103, dst = lower); paint(lower, 'W') }
            expect("overlapping CPU planes", "KKKK/KBBK/KWWK/KWWK")
            swap { layer(2, 0); paint(center, 'B') }
            expect("uncovered CPU plane", "KKKK/KBBK/KBBK/KKKK")
            swap { layer(1, 102); paint(full, 'Y') }
            expect("large CPU plane", "YYYY/YYYY/YYYY/YYYY")
            swap { paint(full, 'C') }
            expect("large in-place write", "CCCC/CCCC/CCCC/CCCC")
            val cropped = intArrayOf(2, -1, 3, 3)
            swap {
                layer(1, 102, dst = cropped)
                paint(cropped, 'B')
                paint(intArrayOf(2, 0, 1, 1), 'W')
            }
            expect("clipped CPU plane origin", "KKWB/KKBB/KKKK/KKKK")
            swap { paint(intArrayOf(3, 1, 1, 1), 'Y') }
            expect("lower row of clipped CPU plane", "KKWB/KKBY/KKKK/KKKK")
            swap {
                layer(1, 102)
                paint(full, 'B')
                ring.putInt(scene + 20, 2)
                for (y in 0..3) ring.putLong(bands + y * 8, sequence.toLong())
            }
            expect("initial CPU bands", "BBBB/BBBB/BBBB/BBBB")
            swap { paint(intArrayOf(1, 0, 1, 1), 'W'); ring.putLong(bands, sequence.toLong()) }
            expect("top band", "BWBB/BBBB/BBBB/BBBB")
            onRenderer {
                begin()
                paint(intArrayOf(3, 2, 1, 1), 'C')
                ring.putLong(bands + 16, sequence.toLong())
                publish(false)
                begin()
                paint(intArrayOf(0, 3, 1, 1), 'Y')
                ring.putLong(bands + 24, sequence.toLong())
                publish(false)
            }
            expect("skipped CPU band update", "BWBB/BBBB/BBBC/YBBB")
            swap { }
            expect("reused output after skipped swap", "BWBB/BBBB/BBBC/YBBB")
            swap {
                paint(intArrayOf(1, 1, 1, 1), 'G')
                ring.putLong(bands + 8, 0)
            }
            expect("missing band revision", "BWBB/BGBB/BBBC/YBBB")
            swap {
                paint(intArrayOf(3, 0, 1, 1), 'R')
                ring.putLong(bands, sequence.toLong())
                ring.putLong(bands + 8, sequence.toLong())
            }
            expect("band texture after fallback", "BWBR/BGBB/BBBC/YBBB")
            swap {
                layer(3, 104, dst = lower)
                paint(lower, 'W')
            }
            expect("multiple CPU planes disregard band metadata", "BWBR/BGBB/BWWC/YWWB")
            swap {
                layer(3, 103, 53, draw(53, 103, 'C', 'C'), center)
                paint(full, 'B')
                for (y in 0..3) ring.putLong(bands + y * 8, sequence.toLong())
            }
            expect("GPU overlay on tracked CPU plane", "BBBB/BCCB/BCCB/BBBB")
            swap {
                paint(intArrayOf(1, 1, 2, 1), 'W')
                paint(intArrayOf(2, 3, 1, 1), 'Y')
                ring.putLong(bands + 8, sequence.toLong())
                ring.putLong(bands + 24, sequence.toLong())
            }
            expect("disjoint CPU bands below GPU overlay", "BBBB/BCCB/BCCB/BBYB")
            swap { layer(3, 0) }
            expect("exposed CPU pixels after band update", "BBBB/BWWB/BBBB/BBYB")
            val overhang = intArrayOf(-1, -1, 6, 6)
            swap { layer(3, 103, 53, draw(53, 103, 'C', 'C'), overhang) }
            expect("clipped overlay covers the display", "CCCC/CCCC/CCCC/CCCC")
            swap {
                paint(full, 'Y')
                paint(intArrayOf(1, 0, 1, 1), 'R')
                paint(intArrayOf(3, 3, 1, 1), 'B')
                for (y in 0..3) ring.putLong(bands + y * 8, sequence.toLong())
            }
            expect("covered CPU updates leave the overlay visible", "CCCC/CCCC/CCCC/CCCC")
            swap { layer(3, 103, 53, ticket, center) }
            expect("moving the overlay reveals current CPU pixels", "YRYY/YCCY/YCCY/YYYB")
            swap {
                layer(1, 0)
                layer(3, 103, 53, ticket, overhang)
                layer(0, 101, 51, draw(51, 101, 'G', 'B'))
            }
            expect("covered guest texture", "CCCC/CCCC/CCCC/CCCC")
            onRenderer { draw(51, 101, 'R', 'R') }
            swap { layer(3, 0) }
            expect("uncovering the retained GPU version", "GGGG/GGGG/BBBB/BBBB")
            verifyHiddenTextureDelivery()
            verifyIncomingTextureVersions()
            onRenderer { verifyVisibleQueueBoundary() }
            onRenderer { verifyStreamedPixels() }
            if (benchmark) onRenderer(120) { benchmarkComposition() }
            if (android.os.Build.VERSION.SDK_INT >= 33) onRenderer { verifyComposedOutputs() }
            verifyNotificationRecovery()
        } finally {
            runOnMainSync { if (::view.isInitialized) view.attach(null); activity.finish() }
        }
    }
}
