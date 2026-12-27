package com.hakios.vm

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.text.format.Formatter
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.roundToInt

internal fun guestRefreshHz(refreshRate: Float?): Int? {
    if (refreshRate == null || !refreshRate.isFinite()) return null
    return refreshRate.roundToInt().takeIf { it in 1..240 }
}

internal fun guestDisplayConfig(refreshRate: Float?) =
    guestRefreshHz(refreshRate)?.let { "name=opt/hakios/display-hz,string=$it" }

internal data class LaunchReadiness(
    val runtimeAvailable: Boolean, val kvmIssue: String?, val gles: Int,
    val imageBytes: Long?, val pageSize: Long, val avfIssue: String?, val gpu: GpuReport,
    val freeBytes: Long = 0L, val tcgAvailable: Boolean = false
) {
    val useTcg get() = runtimeAvailable && kvmIssue != null && tcgAvailable

    val xnuIssue: String? get() = when {
        !runtimeAvailable -> "此构建未附带可执行的 ARM64 运行时。"
        kvmIssue != null -> "无法启动：$kvmIssue。"
        else -> null
    }

    fun renderMode(forceSoftware: Boolean): RenderMode =
        if (useTcg || forceSoftware || !BuildConfig.GUEST_GPU || gles < 0x30000 || gpu.issue != null)
            RenderMode.SOFTWARE else RenderMode.GPU

    val iosIssue: String? get() = when {
        !useTcg && xnuIssue != null -> xnuIssue
        imageBytes == null -> "请导入本地 APFS 系统镜像。"
        else -> null
    }
}

class QemuLauncher(private val context: Context, private val onWifiPanel: () -> Unit = {}) {
    private data class Pointer(val x: Int, val y: Int, val down: Boolean?)
    private data class Input(val command: String, val args: JSONObject, val pointer: Pointer? = null) {
        val move get() = pointer != null && pointer.down == null
    }

    private val process = AtomicReference<Process?>()
    private val pendingInput = ArrayDeque<Input>()
    private val internalImage = File(context.filesDir, "system.apfs")
    private val pendingImage = File(context.filesDir, "system.apfs.part")
    private val executable = File(context.applicationInfo.nativeLibraryDir, "libhakios_qemu.so")
    private data class ScanoutStatus(val failure: String?)
    private val scanoutStatus = AtomicReference<ScanoutStatus?>()
    @Volatile private var lastProbe: GpuReport? = null
    @Volatile private var currentDisplay: RfbDisplay? = null
    @Volatile private var stopped = false
    @Volatile private var pauseRequested = false
    @Volatile private var finishRequested = false
    @Volatile private var checkpointRequested = false
    @Volatile private var closing = false
    @Volatile private var monitorThread: Thread? = null

    fun available() = executable.canExecute()

    private val tcgAvailable by lazy { available() && GuestCpu.probeTcg(executable, context.cacheDir) }

    private fun findSystemImage(): File? =
        listOfNotNull(internalImage, context.getExternalFilesDir(null)?.resolve("system.apfs"))
            .firstOrNull { ImageInstaller.installedSize(it) != null }

    private inline fun <T> withUserspaceLock(action: () -> T): T {
        check(userspaceLock.tryLock()) { "无 KVM 应用正在运行或处理数据，请完成后重试。" }
        return try {
            action()
        } finally {
            userspaceLock.unlock()
        }
    }

    internal fun verifyUserspace(panel: WindowPanel? = null, selected: IpaSelection? = null,
                                 verifyMotion: Boolean = false, progress: (String) -> Unit = {}) = withUserspaceLock {
        synchronized(runtimeLock) {
            val disk = checkNotNull(findSystemImage()) { "请先安装系统镜像。" }
            UserspaceRuntime.verify(context, disk, panel, selected, verifyMotion, progress)
        }
    }

    internal fun savedUserspaceApps() = withUserspaceLock {
        UserspaceStorage(context.noBackupFilesDir).recover()
    }

    internal fun userspaceInventory(request: InstallRequest): UserspaceInventory? {
        if (!userspaceLock.tryLock()) return null
        return try {
            UserspaceStorage(context.noBackupFilesDir).inventory(context.cacheDir, request)
        } finally {
            userspaceLock.unlock()
        }
    }

    internal fun clearUserspaceCache(bundle: String?) = withUserspaceLock {
        UserspaceStorage(context.noBackupFilesDir).clearCache(bundle, context.cacheDir)
    }

    internal fun clearUserspaceData(bundle: String) = withUserspaceLock {
        UserspaceStorage(context.noBackupFilesDir).clear(bundle)
    }

    private fun <T> withUserspaceStorage(action: (UserspaceStorage) -> T) = withUserspaceLock {
        check(BuildConfig.USERSPACE)
        val storage = UserspaceStorage(context.noBackupFilesDir)
        storage.recover()
        action(storage)
    }

    internal fun exportHome(bundle: String, title: String, password: CharArray, request: InstallRequest) =
        withUserspaceStorage { storage ->
            UserspaceBackup.export(storage, bundle, title, context.cacheDir, password, request)
        }

    internal fun inspectHome(bundle: String, uri: Uri, password: CharArray, request: InstallRequest) =
        withUserspaceStorage { storage ->
            checkNotNull(context.contentResolver.openInputStream(uri)) { "无法读取应用备份。" }.use {
                UserspaceBackup.inspect(storage, bundle, context.cacheDir, it, password, request)
            }
        }

    internal fun restoreHome(backup: UserspaceBackup, request: InstallRequest) =
        withUserspaceStorage { storage -> backup.restore(storage, request) }

    internal fun installedApps(measure: Boolean = false, icon: ((SavedApp, ByteArray) -> Boolean)? = null,
                               cancelled: () -> Boolean): AppInventory = synchronized(runtimeLock) {
        val disk = checkNotNull(findSystemImage()) { "请先导入 iOS 系统镜像。" }
        val image = SystemImage(disk, cancelled = cancelled)
        val directory = context.noBackupFilesDir.resolve("ios")
        val file = QemuState.path(directory, image.sha256)
        check(file.exists() || !directory.resolve(image.legacyName).exists()) { "请先启动 iOS 并选择如何处理旧版数据盘。" }
        val inventory = if (measure) SavedApps.inventory(file, image.sha256, icon, cancelled)
            else AppInventory(image.sha256, SavedApps.read(file, image.sha256, cancelled))
        image.checkUnchanged()
        inventory
    }

    private fun <T> withSavedApp(app: SavedApp, request: InstallRequest,
                                  action: (File, SystemImage) -> T): T = synchronized(runtimeLock) {
        val file = checkNotNull(findSystemImage()) { "请先导入 iOS 系统镜像。" }
        val image = SystemImage(file, cancelled = { request.cancelled })
        check(app.image == image.sha256) { "系统镜像已更换，请重新选择应用。" }
        val disk = QemuState.path(context.noBackupFilesDir.resolve("ios"), image.sha256)
        action(disk, image)
    }

    internal fun clearCache(app: SavedApp, storage: SaveStorage, request: InstallRequest) =
        withSavedApp(app, request) { disk, image ->
            AppCache.clear(disk, app, storage, request, image::checkUnchanged)
        }

    internal fun inspectRestore(app: SavedApp, storage: SaveStorage, request: InstallRequest) =
        withSavedApp(app, request) { disk, image ->
            AppDataRestore.prepare(disk, app, storage, request).also { image.checkUnchanged() }
        }

    internal fun restoreData(restore: AppDataRestore, request: InstallRequest) =
        withSavedApp(restore.app, request) { disk, image -> restore.save(disk, request, image::checkUnchanged) }

    internal fun inspectReset(app: SavedApp, storage: SaveStorage, request: InstallRequest) =
        withSavedApp(app, request) { disk, image ->
            AppDataReset.prepare(disk, app, storage, request).also { image.checkUnchanged() }
        }

    internal fun resetData(reset: AppDataReset, request: InstallRequest) =
        withSavedApp(reset.app, request) { disk, image -> reset.save(disk, request, image::checkUnchanged) }

    internal fun exportBackup(app: SavedApp, password: CharArray, request: InstallRequest) =
        withSavedApp(app, request) { disk, image ->
            AppBackup.export(disk, app, context.cacheDir, password, request, image::checkUnchanged)
        }

    internal fun inspectBackup(app: SavedApp, uri: Uri, password: CharArray, request: InstallRequest) =
        withSavedApp(app, request) { disk, _ ->
            checkNotNull(context.contentResolver.openInputStream(uri)) { "无法读取应用备份。" }.use {
                AppBackup.prepare(disk, app, context.cacheDir, it, password, request)
            }
        }

    internal fun restoreBackup(backup: AppBackup, request: InstallRequest) =
        withSavedApp(backup.app, request) { disk, image -> backup.restore(disk, request, image::checkUnchanged) }

    internal fun exportDocuments(app: SavedApp, request: InstallRequest) =
        withSavedApp(app, request) { disk, _ -> SavedApps.documents(disk, app, context.cacheDir, request) }

    internal fun inspectDocuments(app: SavedApp, uri: Uri, request: InstallRequest) =
        withSavedApp(app, request) { disk, _ ->
            checkNotNull(context.contentResolver.openInputStream(uri)) { "无法读取文档 ZIP。" }.use {
                DocumentImport.prepare(disk, app, context.cacheDir, it, request)
            }
        }

    internal fun importDocuments(prepared: DocumentImport, request: InstallRequest) =
        withSavedApp(prepared.app, request) { disk, image -> prepared.save(disk, request, image::checkUnchanged) }

    private fun openImage(uri: Uri) =
        checkNotNull(context.contentResolver.openInputStream(uri)) { "无法打开系统镜像。" }

    internal fun inspectImage(uri: Uri): ImageInfo = ImageInstaller.inspect(openImage(uri))

    internal fun importSystemImage(uri: Uri, plan: ImageInfo? = null, request: InstallRequest = InstallRequest(),
                                   progress: (InstallProgress) -> Unit = {}): String = synchronized(runtimeLock) {
        Files.deleteIfExists(pendingImage.toPath())
        ImageInstaller.install(openImage(uri), internalImage, plan, request, { size ->
            val available = context.filesDir.usableSpace
            check(size <= available) {
                "存储空间不足，安装需要 ${Formatter.formatFileSize(context, size)}，可用 ${Formatter.formatFileSize(context, available)}。"
            }
        }, progress)
    }

    fun stop() {
        stopped = true
        process.get()?.destroy()
        monitorThread?.let(LockSupport::unpark)
    }

    fun stopAndSave() {
        finishRequested = true
        monitorThread?.let(LockSupport::unpark)
    }

    fun closeAfterSave() {
        closing = true
        stopAndSave()
    }

    fun checkpointAndPause() {
        checkpointRequested = true
        setPaused(true)
    }

    fun prepare() {
        stopped = false
        pauseRequested = false
        finishRequested = false
        checkpointRequested = false
        closing = false
        scanoutStatus.set(null)
        synchronized(pendingInput) { pendingInput.clear() }
    }

    fun setPaused(paused: Boolean) {
        if (!paused) checkpointRequested = false
        pauseRequested = paused
        monitorThread?.let(LockSupport::unpark)
    }

    fun touch(x: Int, y: Int, button: Boolean?) {
        val events = JSONArray().put(absolute("x", x)).put(absolute("y", y))
        if (button != null) {
            events.put(JSONObject().put("type", "btn")
                .put("data", JSONObject().put("button", "left").put("down", button)))
        }
        enqueue(Input("input-send-event", JSONObject().put("events", events),
            Pointer(x.coerceIn(0, 32767), y.coerceIn(0, 32767), button)))
    }

    fun button(qcode: String) {
        val key = JSONObject().put("type", "qcode").put("data", qcode)
        enqueue(Input("send-key", JSONObject().put("keys", JSONArray().put(key)).put("hold-time", 60)))
    }

    private fun enqueue(input: Input) {
        synchronized(pendingInput) {
            if (input.move && pendingInput.lastOrNull()?.move == true) pendingInput.removeLast()
            pendingInput.addLast(input)
        }
        monitorThread?.let(LockSupport::unpark)
    }

    private fun absolute(axis: String, value: Int) = JSONObject().put("type", "abs")
        .put("data", JSONObject().put("axis", axis).put("value", value.coerceIn(0, 32767)))

    fun setScanout(failure: String?) {
        currentDisplay?.setSharedScanout(failure == null)
        scanoutStatus.set(ScanoutStatus(failure))
        monitorThread?.let(LockSupport::unpark)
    }

    private external fun probeKvm(): Int

    private fun kvmStatus(): String? = when (runCatching {
            System.loadLibrary("hakios_scanout")
            probeKvm()
        }.getOrDefault(-1)) {
        0 -> null
        1 -> "系统没有提供 /dev/kvm"
        2 -> "Android 拒绝本应用打开 /dev/kvm"
        3 -> "无法打开 /dev/kvm"
        4 -> "KVM 接口版本不可用"
        5 -> "KVM 无法创建虚拟机"
        else -> "ARM64 KVM 检测组件无法加载"
    }

    private fun declaredGles() = context.getSystemService(ActivityManager::class.java).deviceConfigurationInfo.reqGlEsVersion

    internal fun readiness(): LaunchReadiness {
        val imageBytes = synchronized(runtimeLock) {
            if (pendingImage.exists() && !pendingImage.delete()) Log.w("HakiOS", "Could not remove interrupted image import")
            findSystemImage()?.length()
        }
        val gles = declaredGles()
        val report = GpuProbe.checkDevice(gles)
        lastProbe = report
        val kvm = kvmStatus()
        return LaunchReadiness(
            available(), kvm, gles, imageBytes, Os.sysconf(OsConstants._SC_PAGESIZE), VmTry.unavailable(context), report,
            context.filesDir.usableSpace, kvm != null && tcgAvailable
        )
    }

    internal fun compatibility(state: LaunchReadiness): String {
        val gles = state.gles
        val disk = when {
            state.imageBytes == null -> "未导入可用的 APFS 镜像"
            systemDiskMappingBytes(state.imageBytes, state.pageSize) > 0 -> "支持只读映射，启动时确认"
            else -> "使用 VirtIO 块设备"
        }
        return listOf(
            "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}",
            "QEMU 运行时  ${if (state.runtimeAvailable) "可执行" else "不可用"}",
            "无 KVM 应用运行时  ${if (BuildConfig.USERSPACE) "已打包" else "未打包"}",
            "KVM  ${state.kvmIssue ?: "已成功创建测试虚拟机"}",
            "TCG  ${if (state.kvmIssue == null) "优先使用 KVM" else if (state.useTcg) "可模拟启动 iOS" else "不可用"}",
            "图形  声明 GLES ${gles ushr 16}.${gles and 0xffff}\n${state.gpu.description()}",
            "宿主页大小  ${state.pageSize / 1024} KiB",
            "系统盘  $disk"
        ).joinToString("\n")
    }

    private fun systemDiskMappingBytes(size: Long, pageSize: Long): Long {
        val alignment = maxOf(16384L, pageSize)
        return if (size in alignment..MAX_MAPPED_DISK_BYTES) size - size % alignment else 0
    }

    internal fun run(ios: Boolean, mode: RenderMode, refreshRate: Float?, onStatus: (SessionStatus) -> Unit, onFrame: (Bitmap) -> Unit,
                     onScanout: ((SharedScanout?) -> Unit)? = null, decision: LegacyDecision? = null,
                     action: AppAction? = null, recovery: MetalSessionLost? = null,
                     cpu: GuestCpu = GuestCpu.KVM): String = synchronized(runtimeLock) {
        require(recovery == null || (ios && decision == null && action == null))
        if (cpu.emulated) {
            require(ios && mode != RenderMode.GPU && cpu == cpu.forRenderer(mode))
            check(tcgAvailable) { "此 QEMU 运行时未提供 TCG 模拟执行。" }
        } else kvmStatus()?.let { return@synchronized "当前 Android 未向本应用提供可用的 KVM 硬件加速，无法启动。\n$it" }
        if (!ios) return@synchronized runGuest(null, false, null, onStatus, onFrame, null)
        if (onScanout == null) return@synchronized "缺少显示输出组件。"
        if (mode == RenderMode.GPU) {
            val gpu = lastProbe ?: GpuProbe.checkDevice(declaredGles())
            gpu.issue?.let { return@synchronized "图形自检未通过，$it" }
        }
        val file = checkNotNull(findSystemImage()) { "请先导入 iOS 系统镜像" }
        onStatus(SessionStatus("正在计算系统镜像 SHA-256…"))
        val cancelled = { stopped || finishRequested }
        val state = try {
            val image = SystemImage(file, cancelled = cancelled)
            onStatus(SessionStatus(if (decision?.copyData == true) "正在复制旧版用户数据，原盘将保留…" else "正在准备 iOS 数据盘…"))
            val directory = context.noBackupFilesDir.resolve("ios")
            recovery?.reopen(directory, image, cancelled) ?: QemuState(directory, image, decision, cancelled)
        } catch (error: InterruptedIOException) {
            if (cancelled()) return@synchronized "已停止"
            throw error
        }
        if (cancelled()) return@synchronized "已停止"
        onStatus(SessionStatus("正在启动 iOS · ${cpu.label} + ${mode.label}…"))
        runIos(state, mode, refreshRate, onStatus, onFrame, onScanout, action, cpu)
    }

    internal fun testMetalBoard(widgetCpu: GuestCpu?, action: AppAction?, scratch: File, verify: String?, luma: Boolean,
                                onPauseChanged: ((Boolean, Process, MetalVm) -> Unit)?, recovery: MetalSessionLost?, mode: RenderMode,
                                testLibrary: IpaLibrary?, onStatus: (SessionStatus) -> Unit, onScanout: (SharedScanout?) -> Unit): String =
        synchronized(runtimeLock) {
            check(BuildConfig.DEBUG && BuildConfig.METAL_BOARD && available())
            val disk = checkNotNull(findSystemImage()) { "请先导入 iOS 系统镜像。" }
            require(scratch.parentFile == context.cacheDir && scratch.name.startsWith("test-board-"))
            require(recovery == null || (action == null && widgetCpu == null && !luma && onPauseChanged == null))
            require(mode == RenderMode.METAL || (mode == RenderMode.SOFTWARE && recovery != null))
            val image = SystemImage(disk, cancelled = { stopped })
            val state = recovery?.reopen(scratch, image) ?: QemuState(scratch, image)
            if (verify != null) {
                require(action == null && verify.length in 1..200)
                RandomAccessFile(state.disk, "rw").use {
                    it.seek(1536)
                    it.writeBytes("HKICHECK")
                    it.seek(1536 + 104L)
                    it.writeBytes(verify)
                }
            }
            val fixture = if (luma) {
                require(widgetCpu == null && action == null && verify == null)
                scratch.resolve("luma.bin").also { require(it.isFile) }
            } else null
            val test = MetalBoardTest(kvmStatus() == null, widgetCpu, fixture, onPauseChanged)
            val result = runIos(state, mode, 60f, onStatus, {}, onScanout, action, test.cpu, boardTest = test, testLibrary = testLibrary)
            if (!test.kvm && mode == RenderMode.METAL && result == "已保存 iOS 数据") {
                val serial = context.cacheDir.resolve("qemu/guest.log")
                Log.i("HakiOSMetal", serial.useLines { test.verifyTcgBoot(it) })
            }
            result
        }

    private fun runIos(state: QemuState, mode: RenderMode, refreshRate: Float?, onStatus: (SessionStatus) -> Unit,
                       onFrame: (Bitmap) -> Unit, onScanout: (SharedScanout?) -> Unit,
                       action: AppAction?, cpu: GuestCpu, boardTest: MetalBoardTest? = null, testLibrary: IpaLibrary? = null): String {
        check(mode != RenderMode.METAL || BuildConfig.METAL_BOARD) { "此构建未包含 Metal 系统启动镜像。" }
        val directory = File(context.cacheDir, "qemu").apply { mkdirs() }
        return WifiRoute(context, directory).use { route ->
            val attach: (SharedScanout?) -> Unit = { frame ->
                route.attach(frame)
                onScanout(frame)
            }
            HostDns(route::activeNetwork).use { dns ->
                fun launch(mapped: Boolean): String {
                    val transfer = when (action) {
                        is InstallBatch -> {
                            onStatus(SessionStatus("正在核对 iOS 存档和 ${action.items.size} 个应用包…"))
                            val library = testLibrary ?: IpaLibrary(context.noBackupFilesDir.resolve("ipa"))
                            library.serveBatch(action, state) { stopped || finishRequested }
                        }
                        is IpaSelection -> {
                            action.plan?.let {
                                onStatus(SessionStatus("正在核对 iOS 存档和应用版本…"))
                                it.verify(state, action.id) { stopped || finishRequested }
                            }
                            onStatus(SessionStatus("正在准备传入 ${action.id}…"))
                            val library = testLibrary ?: IpaLibrary(context.noBackupFilesDir.resolve("ipa"))
                            library.serve(action, state.disk) { stopped || finishRequested }
                        }
                        is SavedAppAction -> {
                            onStatus(SessionStatus("正在核对存档，准备${action.operation.label} ${action.id}…"))
                            SavedAppSession.open(state, action) { stopped || finishRequested }
                        }
                        null -> null
                    }
                    return try {
                        state.withTransfer(transfer) {
                            runWithSystemDisk(state, mapped, dns.port, mode, refreshRate, onStatus, onFrame, attach, cpu, boardTest)
                        }
                    } catch (failure: MetalDisconnected) {
                        if (stopped) return "已停止"
                        if (closing) return "Metal 连接中断，无法确认 iOS 数据已保存。"
                        throw MetalSessionLost(state, failure)
                    }
                }
                try {
                    launch(true)
                } catch (failure: SystemDiskMappingUnavailable) {
                    Log.w("HakiOS", "Mapped system disk unavailable, retrying with the block device", failure.cause)
                    launch(false)
                }
            }
        }
    }

    private fun runWithSystemDisk(state: QemuState, mapSystemDisk: Boolean, dnsPort: Int, mode: RenderMode,
                                  refreshRate: Float?, onStatus: (SessionStatus) -> Unit, onFrame: (Bitmap) -> Unit,
                                  onScanout: (SharedScanout?) -> Unit, cpu: GuestCpu, boardTest: MetalBoardTest?): String {
        val directory = File(context.cacheDir, "qemu").apply { mkdirs() }
        val ramBytes = SCANOUT_MIB.toLong() shl 20
        check(directory.usableSpace >= ramBytes) { "没有足够的空间建立显示共享内存" }
        return SharedRam(directory, ramBytes, mode).use { ram ->
            fun launch(metal: MetalVm?) = runGuest(state, mapSystemDisk, ram, onStatus, onFrame,
                onScanout, dnsPort, refreshRate, metal, cpu, boardTest)
            if (mode != RenderMode.METAL) return@use launch(null)
            MetalHost.withVm(context, verifySessions = false) { metal ->
                val result = launch(metal)
                metal.failure()?.let { throw MetalDisconnected(it) }
                if (boardTest != null) {
                    if (boardTest.luma != null) {
                        for (name in listOf("host.log", "bridge.log")) {
                            metal.directory.resolve(name).copyTo(directory.resolve("luma-$name"), overwrite = true)
                        }
                    }
                    val log = metal.directory.resolve("host.log")
                    try {
                        log.useLines { verifyBoardPipelines(it) }
                    } catch (error: IllegalStateException) {
                        log.copyTo(directory.resolve("failed-pipelines.log"), overwrite = true)
                        throw error
                    }
                }
                result
            }
        }
    }

    private fun runGuest(state: QemuState?, mapSystemDisk: Boolean, sharedRam: SharedRam?, onStatus: (SessionStatus) -> Unit,
                         onFrame: (Bitmap) -> Unit, onScanout: ((SharedScanout?) -> Unit)?, dnsPort: Int = 0,
                         refreshRate: Float? = null, metal: MetalVm? = null,
                         cpu: GuestCpu = GuestCpu.KVM, boardTest: MetalBoardTest? = null): String {
        check((sharedRam?.mode == RenderMode.METAL) == (metal != null))
        val kvm = cpu == GuestCpu.KVM
        if (stopped) return "已停止"
        val directory = File(context.cacheDir, "qemu").apply { mkdirs() }
        val serial = File(directory, "guest.log")
        val errors = File(directory, "qemu.log")
        val screenshot = File(directory, "display.ppm")
        val socket = File(directory, "display.sock")
        val gpuSocket = sharedRam?.takeIf { it.mode == RenderMode.GPU }?.gpuSocket
        serial.writeText("")
        errors.writeText("")
        screenshot.delete()
        socket.delete()
        gpuSocket?.delete()
        val ios = state != null
        val systemImage = state?.image?.file
        val payload = if (metal != null) "springboard.bin" else if (ios) "ios.bin" else "hello.bin"
        val assets = prepareAssets(directory, payload)
        val bootImage = boardTest?.luma?.absolutePath ?: "${assets.name}/$payload"
        if (stopped) return "已停止"
        val systemImageBytes = systemImage?.length() ?: 0L
        val mappedDiskBytes = systemDiskMappingBytes(systemImageBytes, Os.sysconf(OsConstants._SC_PAGESIZE))
        val mappedDisk = mapSystemDisk && mappedDiskBytes > 0
        val cpus = if (ios) cpu.cores(metal != null) else 1
        val machine = if (mappedDisk || metal != null) "virt,gic-version=3,nvdimm=on" else "virt,gic-version=3"
        val memory = when {
            metal != null -> "${RAM_MIB}M,slots=${if (mappedDisk) 3 else 2},maxmem=12288M"
            mappedDisk -> "${RAM_MIB}M,slots=1,maxmem=8192M"
            else -> RAM_MIB.toString()
        }
        val accelerator = cpu.accelerator
        val args = mutableListOf(executable.absolutePath, "-L", assets.name, "-M", machine,
            "-cpu", cpu.model, "-smp", cpus.toString(),
            "-m", memory, "-accel", accelerator,
            "-drive", "if=pflash,format=raw,readonly=on,file=${assets.name}/edk2-aarch64-code.fd",
            "-drive", "if=pflash,format=raw,snapshot=on,file=${assets.name}/edk2-arm-vars.fd",
            "-drive", "file=fat:rw:esp,format=raw,if=virtio",
            "-device", "loader,file=$bootImage,addr=0xC8000000,force-raw=on",
            "-device", "ramfb", "-display", "none", "-serial", "file:guest.log",
            "-monitor", "none", "-qmp", "stdio", "-nodefaults", "-no-reboot", "-S")
        if (boardTest != null) {
            check(BuildConfig.DEBUG && (metal != null || sharedRam?.mode == RenderMode.SOFTWARE))
        }
        if (cpu.divisor != 1) {
            check(metal != null)
            args.addAll(cpu.clockArguments)
            Log.i("HakiOSMetal", "TCG desktop requested a 1/${cpu.divisor} guest clock")
        }
        if (gpuSocket != null) args.addAll(listOf(
            "-chardev", "socket,id=gpuevent,path=${gpuSocket.name},server=on,wait=off",
            "-serial", "chardev:gpuevent"))
        if (state != null && systemImage != null) {
            checkNotNull(sharedRam).mode.configure(args, refreshRate)
            args.addAll(listOf("-audiodev", "none,id=snd", "-vnc", "unix:display.sock,audiodev=snd",
                "-global", "virtio-mmio.force-legacy=false",
                "-blockdev", JSONObject().put("driver", "file")
                    .put("filename", systemImage.absolutePath).put("node-name", "sysfile")
                    .put("read-only", true).toString(),
                "-blockdev", "driver=raw,file=sysfile,node-name=ios,read-only=on",
                "-object", "iothread,id=system-io",
                "-device", "virtio-blk-device,drive=ios,iothread=system-io",
                "-drive", "file=${state.disk.absolutePath},format=raw,if=none,id=userdata",
                "-device", "virtio-blk-device,drive=userdata,iothread=system-io",
                "-netdev", "user,id=net0,ipv4=on,ipv6=on,ipv6-prefix=fd48:616b:696f::,ipv6-prefixlen=64,ipv6-host=fd48:616b:696f::2",
                "-device", "virtio-net-device,netdev=net0",
                "-device", "virtio-tablet-device", "-device", "virtio-keyboard-device",
                "-device", "virtio-sound-device,audiodev=snd,streams=1"))
            if (mappedDisk) {
                try {
                    File(directory, "system-map.bin").writeBytes(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                        .putLong(MAPPED_DISK_ADDRESS).putLong(mappedDiskBytes).array())
                } catch (error: IOException) {
                    throw SystemDiskMappingUnavailable(error)
                }
                val backend = JSONObject().put("qom-type", "memory-backend-file").put("id", "system-map")
                    .put("mem-path", systemImage.absolutePath).put("size", mappedDiskBytes)
                    .put("share", true).put("readonly", true).put("rom", "on")
                args.addAll(listOf("-object", backend.toString(),
                    "-device", "nvdimm,memdev=system-map,id=system-disk,unarmed=on,addr=$MAPPED_DISK_ADDRESS",
                    "-fw_cfg", "name=opt/hakios/system-disk,file=system-map.bin"))
            }
        }

        if (stopped) return "已停止"
        if (metal != null) args.addAll(metal.memory.arguments(metal.directory))
        if (sharedRam != null) args.addAll(scanoutArguments(sharedRam, cpus))
        state?.image?.checkUnchanged()
        val vm = ProcessBuilder(args).directory(directory).redirectError(errors).apply {
            environment()["LD_LIBRARY_PATH"] = executable.parentFile!!.absolutePath
            environment()["TMPDIR"] = directory.absolutePath
            if (ios) {
                val binding = File(executable.parentFile, "libhakios_wifi.so")
                check(binding.isFile) { "缺少 Wi-Fi 网络绑定组件" }
                environment()["LD_PRELOAD"] = binding.absolutePath
                environment()["HAKIOS_DNS_PORT"] = dnsPort.toString()
            }
        }.start()
        process.set(vm)
        if (stopped) vm.destroy()
        val fallbackDisplay = AtomicBoolean(false)
        val renderer = if (ios) RfbDisplay() else null
        currentDisplay = renderer
        var displayThread: Thread? = null
        return try {
            val qmp = try {
                Qmp(vm)
            } catch (error: Exception) {
                val cause = IllegalStateException(errorTail(errors, serial).ifEmpty { "无法启动 ${accelerator.uppercase()} 虚拟机" }, error)
                if (mappedDisk) throw SystemDiskMappingUnavailable(cause)
                throw cause
            }
            check(qmp.command("query-kvm").getJSONObject("return").getBoolean("enabled") == kvm) { "虚拟机加速模式不匹配" }
            if (mappedDisk) {
                try {
                    val devices = qmp.command("query-memory-devices").getJSONArray("return")
                    check((0 until devices.length()).any { index ->
                        val data = devices.getJSONObject(index).getJSONObject("data")
                        data.optString("id") == "system-disk" && data.optLong("addr") == MAPPED_DISK_ADDRESS &&
                            data.optLong("size") == mappedDiskBytes
                    }) { "QEMU did not map the read-only system disk region" }
                } catch (error: Exception) {
                    throw SystemDiskMappingUnavailable(error)
                }
            }
            if (metal != null) attachMetal(qmp, metal)
            sharedRam?.unlink()
            if (ios && BuildConfig.APK_LATENCY) ApkLatency.record("session ${System.nanoTime()}")
            qmp.command("cont")
            Log.i("HakiOS", "QEMU acceleration: ${accelerator.uppercase()}")
            if (renderer != null) {
                displayThread = launchDisplay(renderer, vm, socket, fallbackDisplay, onFrame)
            }
            monitor(ios, vm, qmp, serial, errors, screenshot, fallbackDisplay, state, renderer,
                sharedRam, onStatus, onFrame, onScanout, metal, cpu, boardTest)
        } catch (error: MetalDisconnected) {
            throw error
        } catch (error: SystemDiskMappingUnavailable) {
            throw error
        } catch (error: Exception) {
            if (stopped) "已停止" else "虚拟机错误：${error.message}\n${errorTail(errors, serial)}"
        } finally {
            process.compareAndSet(vm, null)
            currentDisplay = null
            vm.destroy()
            runCatching { renderer?.close() }
            try {
                displayThread?.join(1000)
                if (!vm.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    vm.destroyForcibly()
                    check(vm.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) { "旧虚拟机尚未退出，请稍后重试。" }
                }
            } finally {
                if (vm.isAlive) vm.destroyForcibly()
                synchronized(pendingInput) { pendingInput.clear() }
                screenshot.delete()
                socket.delete()
                gpuSocket?.delete()
            }
        }
    }

    private fun scanoutArguments(ram: SharedRam, cpus: Int) = listOf(
        "-object", "memory-backend-file,id=scanout-ram,size=${SCANOUT_MIB}M,mem-path=${ram.filename},share=on,discard-data=on",
        "-object", "memory-backend-ram,id=guest-ram,size=${RAM_MIB - SCANOUT_MIB}M",
        "-numa", "node,nodeid=0,memdev=scanout-ram",
        "-numa", "node,nodeid=1,memdev=guest-ram,cpus=0-${cpus - 1}")

    internal class MetalGuestTest(val image: java.io.InputStream,
                                  val capture: ((SharedScanout) -> Bitmap)? = null,
                                  val sample: ((SharedScanout) -> Unit)? = null,
                                  val dualPlayback: Boolean = false,
                                  val observe: ((String) -> Unit)? = null)

    internal fun verifyMetalGuest(test: MetalGuestTest? = null, onPanel: (Bitmap) -> Unit = {}): String = synchronized(runtimeLock) {
        check(BuildConfig.METAL_GUEST && available()) { "此构建未包含 Metal 客体自检。" }
        val disk = checkNotNull(findSystemImage()) { "请先导入 iOS 系统镜像。" }
        val kvm = kvmStatus() == null
        MetalHost.withVm(context, verifySessions = true, dualPlayback = test?.dualPlayback == true) { metal ->
            val directory = metal.directory
            val assets = prepareAssets(directory, "guest.bin")
            if (test != null) assets.resolve("guest.bin").outputStream().use { test.image.copyTo(it) }
            check(!stopped) { "自检已停止。" }
            val args = mutableListOf(executable.absolutePath, "-L", assets.name,
                "-M", "virt,gic-version=3,nvdimm=on", "-m", "${RAM_MIB}M,slots=2,maxmem=12288M",
                "-cpu", if (kvm) "host" else "cortex-a76", "-smp", "1", "-accel", if (kvm) "kvm" else "tcg",
                "-drive", "if=pflash,format=raw,readonly=on,file=assets/edk2-aarch64-code.fd",
                "-drive", "if=pflash,format=raw,snapshot=on,file=assets/edk2-arm-vars.fd",
                "-drive", "file=fat:rw:esp,format=raw,if=virtio",
                "-device", "loader,file=assets/guest.bin,addr=0xC8000000,force-raw=on",
                "-device", "ramfb", "-display", "none", "-serial", "file:guest.log",
                "-global", "virtio-mmio.force-legacy=false",
                "-blockdev", JSONObject().put("driver", "file").put("filename", disk.absolutePath)
                    .put("node-name", "sysfile").put("read-only", true).toString(),
                "-blockdev", "driver=raw,file=sysfile,node-name=ios,read-only=on",
                "-device", "virtio-blk-device,drive=ios", "-nodefaults", "-no-reboot",
                "-monitor", "none", "-qmp", "stdio", "-S")
            args.addAll(metal.memory.arguments())
            SharedRam(directory, SCANOUT_MIB.toLong() shl 20, RenderMode.SOFTWARE).use { ram ->
                args.addAll(scanoutArguments(ram, 1))
                runMetalGuest(args, metal, ram, kvm, test, onPanel)
            }
        }
        if (kvm) "KVM" else "TCG"
    }

    private fun attachMetal(qmp: Qmp, metal: MetalVm) {
        val devices = qmp.command("query-memory-devices").getJSONArray("return")
        metal.memory.verify((0 until devices.length()).associate { index ->
            val item = devices.getJSONObject(index).getJSONObject("data")
            item.getString("id") to Pair(item.getLong("addr"), item.getLong("size"))
        })
        metal.memory.unlink(metal.directory)
        metal.failure()?.let { error(it) }
    }

    private fun runMetalGuest(args: List<String>, metal: MetalVm, ram: SharedRam,
                              kvm: Boolean, test: MetalGuestTest?, onPanel: (Bitmap) -> Unit) {
        val directory = metal.directory
        val errors = directory.resolve("qemu.log")
        val serial = directory.resolve("guest.log")
        val vm = ProcessBuilder(args).directory(directory).redirectError(errors).apply {
            environment()["LD_LIBRARY_PATH"] = executable.parentFile!!.absolutePath
            environment()["TMPDIR"] = directory.absolutePath
        }.start()
        process.set(vm)
        val timeout = Thread {
            try {
                if (!vm.waitFor(if (test?.observe == null) 150 else 300, java.util.concurrent.TimeUnit.SECONDS)) vm.destroyForcibly()
            } catch (_: InterruptedException) {
                return@Thread
            }
        }.apply { start() }
        try {
            if (stopped) vm.destroy()
            val qmp = Qmp(vm)
            check(qmp.command("query-kvm").getJSONObject("return").getBoolean("enabled") == kvm)
            attachMetal(qmp, metal)
            ram.unlink()
            qmp.command("cont")
            var scanout: SharedScanout? = null
            while (!stopped && vm.isAlive && metal.failure() == null) {
                metal.control.poll()
                if (serial.isFile) {
                    val text = serial.readText()
                    test?.observe?.invoke(text)
                    test?.sample?.let { sample ->
                        if (scanout == null) scanout = ram.map(text)
                        scanout?.let(sample)
                    }
                    if ("=== init: done ===" in text || "panic(" in text) break
                }
                Thread.sleep(100)
            }
            val lines = if (serial.isFile) serial.readLines() else emptyList()
            lines.filter { it.startsWith("reims: ") }.forEach { Log.i("HakiOSMetal", it) }
            check(!stopped) { "自检已停止。" }
            metal.failure()?.let { error(it) }
            check(MetalMemory.verified(lines)) { "iOS 客体未通过 Metal 设备、计算、像素或显示提交验证。" }
            val frame = checkNotNull(scanout ?: ram.map(lines.joinToString("\n"))) { "找不到 iOS 共享帧缓冲。" }
            val panel = test?.capture?.invoke(frame) ?: MetalPanel.capture(frame)
            if (test?.capture == null) Log.i("HakiOSMetal", "Verified Metal panel ${panel.width}x${panel.height} with two layers")
            onPanel(panel)
        } catch (error: Exception) {
            Log.e("HakiOSMetal", errorTail(errors, serial), error)
            throw error
        } finally {
            process.compareAndSet(vm, null)
            timeout.interrupt()
            vm.destroy()
            if (!vm.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) vm.destroyForcibly()
        }
    }

    private fun prepareAssets(directory: File, payload: String): File {
        val apk = File(context.applicationInfo.sourceDir)
        val install = "${apk.path}\n${apk.length()}\n${apk.lastModified()}"
        val cache = File(directory, "assets")
        val version = File(cache, ".install")
        if (!version.isFile || version.readText() != install) {
            check(cache.deleteRecursively() && cache.mkdirs()) { "无法创建启动文件缓存" }
            version.writeText(install)
        }
        val names = mutableListOf("edk2-aarch64-code.fd", "edk2-arm-vars.fd", "vgabios-ramfb.bin", "loader.efi", payload)
        if (payload == "ios.bin" || payload == "springboard.bin") names.add("keymaps/en-us")
        for (name in names) {
            if (stopped) return cache
            val asset = File(cache, name)
            if (asset.isFile) continue
            asset.parentFile!!.mkdirs()
            val temporary = File.createTempFile("asset-", ".tmp", asset.parentFile)
            try {
                context.assets.open(if (name == "guest.bin" || name == "springboard.bin") "reims/$name" else "qemu/$name").use { input ->
                    temporary.outputStream().use { input.copyTo(it, bufferSize = 1024 * 1024) }
                }
                Files.move(temporary.toPath(), asset.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                temporary.delete()
            }
        }
        File(cache, "loader.efi").copyTo(File(directory, "esp/EFI/BOOT/BOOTAA64.EFI"), overwrite = true)
        for (old in listOf("code.fd", "vars.fd", "vgabios-ramfb.bin", "payload.bin", "keymaps/en-us")) {
            File(directory, old).delete()
        }
        return cache
    }

    private fun launchDisplay(renderer: RfbDisplay, vm: Process, socket: File,
                              fallback: AtomicBoolean, onFrame: (Bitmap) -> Unit): Thread {
        return Thread({
            try {
                renderer.connect(socket)
                var firstFrame = true
                renderer.receive({ Log.i("HakiOS", "RFB display connected") }) { frame ->
                    if (firstFrame) {
                        firstFrame = false
                        Log.i("HakiOS", "First RFB frame ${frame.width}x${frame.height}")
                    }
                    onFrame(frame)
                }
            } catch (error: Exception) {
                if (!stopped && vm.isAlive) {
                    Log.w("HakiOS", "RFB display disconnected", error)
                    fallback.set(true)
                    monitorThread?.let(LockSupport::unpark)
                }
            } finally {
                runCatching { renderer.close() }
            }
        }, "HakiOS-display").apply {
            isDaemon = true
            start()
        }
    }

    private fun monitor(ios: Boolean, vm: Process, qmp: Qmp, serial: File, errors: File,
                        screenshot: File, fallback: AtomicBoolean, state: QemuState?, renderer: RfbDisplay?,
                        sharedRam: SharedRam?,
                        onStatus: (SessionStatus) -> Unit,
                        onFrame: (Bitmap) -> Unit, onScanout: ((SharedScanout?) -> Unit)?,
                        metal: MetalVm?, accelerator: GuestCpu, boardTest: MetalBoardTest?): String {
        val mode = sharedRam?.mode ?: RenderMode.GPU
        val started = SystemClock.elapsedRealtime()
        var deadline = started + if (ios) GuestCpu.IOS_START_MS else 90_000L
        val expected = if (ios) "systemShellDidFinishLaunching:" else "Hello from user space on Darwin!"
        var kernelDeadline = started + 45_000
        var kernelReady = false
        var shellReady = false
        var openAfter = Long.MAX_VALUE
        val batch = state?.ipa?.action as? InstallBatch
        var batchProgress = -1
        var ipaPending = state?.ipa != null && batch == null
        val appSession = state?.app?.takeIf { it.action != null }
        val launch = appSession?.action?.launchId?.let { AppLaunch(it, mode == RenderMode.METAL) }
        var launchDeadline = Long.MAX_VALUE
        var saveFailed = false
        var actionResult: String? = null
        var nextActionPoll = 0L
        val metalStartup = metal?.let { MetalStartup(accelerator) }
        var ready = false
        var wifiFrame: SharedScanout? = null
        var mappingPending = sharedRam != null && onScanout != null
        var recent = ""
        var nextFrame = 0L
        var nextSerialRead = 0L
        var pausedAt: Long? = null
        var panicAt: Long? = null
        var saveDeadline: Long? = null
        var saveRequest = 0L
        var saveForExit = false
        var nextSavePoll = 0L
        val console = RandomAccessFile(serial, "r")
        val serialBuffer = ByteArray(32768)
        fun confirmPause(paused: Boolean) {
            val notify = boardTest?.onPauseChanged ?: return
            val status = qmp.command("query-status").getJSONObject("return")
            check(status.getBoolean("running") == !paused && status.getString("status") == if (paused) "paused" else "running")
            notify(paused, vm, checkNotNull(metal))
        }
        monitorThread = Thread.currentThread()
        try {
            while (!stopped && vm.isAlive &&
                (ready || pausedAt != null || panicAt != null || SystemClock.elapsedRealtime() < deadline)) {
                val now = SystemClock.elapsedRealtime()
                if (panicAt?.let { now - it >= 3000 } == true) break
                if (metal != null) {
                    metal.failure()?.let { return it }
                    metal.control.poll()
                }
                if (batch != null && actionResult == null) {
                    val transfer = checkNotNull(state.ipa)
                    val finished = transfer.completed
                    val sent = transfer.sent > finished
                    val progress = 2 * finished + if (sent) 1 else 0
                    if (batchProgress != progress && finished == batch.items.size && batch.openTarget != null) {
                        batchProgress = progress
                        deadline = maxOf(deadline, now + GuestCpu.IOS_START_MS)
                        onStatus(SessionStatus("全部安装完成，等待桌面打开 ${batch.openTarget?.id}…"))
                    }
                    if (batchProgress != progress && finished < batch.items.size) {
                        batchProgress = progress
                        if (progress > 0) deadline = maxOf(deadline, now + GuestCpu.IOS_START_MS)
                        val stage = if (sent) "正在安装" else "准备传入"
                        onStatus(SessionStatus("$stage ${finished + 1}/${batch.items.size} · ${batch.items[finished].id}"))
                    }
                }
                if (ipaPending && state?.ipa?.status == IpaTransfer.Status.RECEIVED) {
                    ipaPending = false
                    onStatus(SessionStatus(if (appSession == null) "iOS 已接收并校验 IPA，正在启动桌面…"
                        else "iOS 已接收并校验 IPA，正在安装应用…"))
                }
                if (appSession != null && !ipaPending && actionResult == null && now >= nextActionPoll) {
                    val output = scanoutStatus.get()
                    nextActionPoll = now + 250
                    actionResult = try {
                        if (now >= openAfter && output != null && output.failure == null) appSession.desktopReady()
                        appSession.actionResult()
                    } catch (error: IllegalStateException) {
                        return error.message ?: "应用操作失败。"
                    }
                    if (actionResult != null) onStatus(SessionStatus("应用操作成功，正在等待 iOS 桌面…"))
                }
                val wantsCheckpoint = checkpointRequested && ready
                if (pausedAt != null) {
                    if (pauseRequested && !finishRequested && !wantsCheckpoint) {
                        LockSupport.parkNanos(65_000_000)
                        continue
                    }
                    metal?.control?.setPaused(false)
                    qmp.command("cont")
                    deadline += now - pausedAt
                    kernelDeadline += now - pausedAt
                    pausedAt = null
                    confirmPause(false)
                    Log.i("HakiOS", "iOS resumed")
                }
                if ((finishRequested || wantsCheckpoint) && panicAt == null && saveDeadline == null) {
                    if (!ready || state == null) return "已停止"
                    saveForExit = finishRequested
                    checkpointRequested = false
                    if (saveForExit) onStatus(SessionStatus("正在保存 iOS 数据…", SessionPhase.SAVING))
                    val request = runCatching { state.requestSave() }.getOrNull()
                    if (request != null) {
                        saveRequest = request
                        saveDeadline = now + 300_000
                        nextSavePoll = now
                    } else if (saveForExit) {
                        if (closing) return "保存 iOS 数据失败"
                        finishRequested = false
                        saveFailed = true
                        onStatus(SessionStatus("数据保存失败，iOS 仍在运行", SessionPhase.SAVE_FAILED))
                    }
                }
                if (panicAt == null && (ios || !ready || mappingPending) && now >= nextSerialRead) {
                    nextSerialRead = now + if (ready && !mappingPending) 500 else 65
                    val available = minOf(console.length() - console.filePointer, serialBuffer.size.toLong()).toInt()
                    if (available > 0) {
                        console.readFully(serialBuffer, 0, available)
                        val chunk = String(serialBuffer, 0, available, Charsets.UTF_8)
                        recent += chunk
                        if (shellReady && now < launchDeadline) launch?.append(chunk)
                        if (ios && ("\nDebugger message: panic" in recent || "\rDebugger message: panic" in recent)) {
                            panicAt = now
                            onStatus(SessionStatus("iOS 内核崩溃，正在收集诊断信息…", SessionPhase.PANIC))
                            Log.e("HakiOS", "iOS kernel panic after ${now - started} ms")
                        }
                        if (panicAt != null) continue
                        if (!shellReady && state?.ipa != null) {
                            if ("apk-install: batch connection failed" in recent) return "iOS 无法连接批量安装服务，本批更改未保存。"
                            if ("apk-ipa: failed storage" in recent) return "iOS 临时盘可用空间不足，无法接收 IPA。"
                            if ("apk-ipa: failed " in recent) return "传入 IPA 失败，请检查应用包并重试。"
                        }
                        metalStartup?.inspect(recent, shellReady)?.let { return it }
                        if (!kernelReady && "Darwin Kernel Version" in recent) kernelReady = true
                        if (mappingPending) {
                            check("ASSERT [MemoryInit]" !in recent) { "UEFI 无法使用显示共享内存启动" }
                            sharedRam?.map(recent)?.let { frame ->
                                if (mode == RenderMode.GPU) checkNotNull(frame.drawRing) { "客户机没有提供 GPU 命令队列" }
                                mappingPending = false
                                wifiFrame = frame
                                onScanout?.invoke(frame)
                            }
                        }
                        if (!shellReady && expected in recent) {
                            shellReady = true
                            openAfter = now + accelerator.openDelayMs
                            Log.i("HakiOS", "$expected ${now - started} ms")
                            if (!ios) return expected
                            val installing = actionResult == null && (batch != null || (appSession?.action as? IpaSelection)?.install == true)
                            val nextDeadline = accelerator.desktopDeadline(deadline, now, installing)
                            if (nextDeadline > deadline) {
                                deadline = nextDeadline
                                if (batch == null) onStatus(SessionStatus("桌面已启动，正在等待 iOS 完成安装…"))
                            }
                            if (appSession == null && scanoutStatus.get() == null) onStatus(SessionStatus("正在等待${mode.label}首帧…"))
                        }
                        recent = recent.takeLast(if (metalStartup?.ready == false) 1024 else if (ios || mappingPending || !kernelReady) 160 else expected.length - 1)
                    }
                }
                if (panicAt != null) {
                    LockSupport.parkNanos(65_000_000)
                    continue
                }
                saveDeadline?.let { expires ->
                    if (now >= nextSavePoll) {
                        nextSavePoll = now + 150
                        val saved = runCatching { state?.saveStatus(saveRequest) }.getOrNull()
                        if (saveForExit && saved == QemuState.SaveStatus.Saved) return "已保存 iOS 数据"
                        if (saved != QemuState.SaveStatus.Pending || now >= expires) {
                            saveDeadline = null
                            if (saveForExit) {
                                if (closing) return "保存 iOS 数据失败"
                                finishRequested = false
                                saveFailed = true
                                onStatus(SessionStatus("数据保存失败，iOS 仍在运行", SessionPhase.SAVE_FAILED))
                            } else if (saved != QemuState.SaveStatus.Saved) {
                                Log.w("HakiOS", "Background iOS checkpoint was not saved")
                            }
                        }
                    }
                }
                if (saveDeadline != null) {
                    LockSupport.parkNanos(65_000_000)
                    continue
                }
                if (!kernelReady && now >= kernelDeadline) {
                    return "${accelerator.label} 启动超时，未检测到 XNU 内核输出\n${errorTail(errors, serial)}"
                }
                if (ios) {
                    if (wifiFrame?.takeWifiRequest() == true && ready && !pauseRequested) onWifiPanel()
                    val output = scanoutStatus.get()
                    output?.failure?.let {
                        val hint = if (mode == RenderMode.GPU) "，可勾选软件渲染后重试" else ""
                        return "${mode.label}输出失败 · $it$hint"
                    }
                    if (!ready && shellReady && metalStartup?.ready != false && output != null &&
                        (appSession == null || actionResult != null || ipaPending)) {
                        when (state?.ipa?.status) {
                            IpaTransfer.Status.FAILED -> return "IPA 传输中断或校验失败，请重新选择应用包。"
                            IpaTransfer.Status.PENDING -> return "未收到 IPA 校验应答，请检查启动镜像是否支持应用包传输。"
                            else -> Unit
                        }
                        if (metal != null) check(metal.hasCompletions()) { "未收到 Metal 命令完成通知。" }
                        ready = true
                        val receipt = if (actionResult != null) "\n$actionResult" else if (state?.ipa != null) " · 已接收 IPA" else ""
                        launchDeadline = now + 90_000
                        val notice = launch?.takeNotice()?.let { "\n$it" }.orEmpty()
                        onStatus(SessionStatus("iOS 已启动 · ${accelerator.label} + ${mode.label}$receipt$notice", SessionPhase.READY))
                    }
                    if (ready && launch != null && !finishRequested && !checkpointRequested && !saveFailed &&
                        saveDeadline == null && now < launchDeadline) {
                        launch.takeNotice()?.let { notice ->
                            val receipt = actionResult?.let { "\n$it" }.orEmpty()
                            onStatus(SessionStatus("iOS 已启动 · ${accelerator.label} + ${mode.label}$receipt\n$notice", SessionPhase.READY))
                        }
                    }
                    val input = synchronized(pendingInput) { pendingInput.removeFirstOrNull() }
                    if (input != null) {
                        val pointer = input.pointer
                        if (pointer == null || renderer?.sendPointer(pointer.x, pointer.y, pointer.down) != true) {
                            qmp.command(input.command, input.args)
                        }
                    }
                    if (input == null && pauseRequested && !finishRequested) {
                        qmp.command("stop")
                        metal?.control?.setPaused(true)
                        pausedAt = now
                        confirmPause(true)
                        Log.i("HakiOS", "iOS paused")
                        continue
                    }
                    if (output == null && fallback.get() && now >= nextFrame) {
                        nextFrame = now + 600
                        fallbackFrame(qmp, screenshot)?.let(onFrame)
                    }
                }
                if (synchronized(pendingInput) { pendingInput.isEmpty() } || !ios) {
                    var wakeAt = nextSerialRead
                    if (!ready) wakeAt = minOf(wakeAt, deadline)
                    if (!kernelReady) wakeAt = minOf(wakeAt, kernelDeadline)
                    if (ios && fallback.get() && scanoutStatus.get() == null) wakeAt = minOf(wakeAt, nextFrame)
                    LockSupport.parkNanos((wakeAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L) * 1_000_000L)
                }
            }
        } finally {
            monitorThread = null
            console.close()
        }
        return when {
            stopped -> "已停止"
            panicAt != null -> "iOS 内核崩溃\n${errorTail(errors, serial)}"
            !vm.isAlive -> "虚拟机已退出\n${errorTail(errors, serial)}"
            batch != null && actionResult == null -> {
                val index = checkNotNull(state.ipa).completed.coerceAtMost(batch.items.lastIndex)
                "未确认第 ${index + 1} 项 ${batch.items[index].id} 的安装结果，本批更改未保存。请检查启动镜像。"
            }
            appSession != null && actionResult == null -> "未收到 iOS 应用操作结果，请检查启动镜像是否支持此操作。"
            shellReady && metalStartup?.ready == false -> "未确认 Metal 加速渲染器，请使用普通启动。"
            shellReady && mappingPending -> "iOS 已启动，但未收到可用的共享显示缓冲区描述\n${errorTail(errors, serial)}"
            shellReady && !ready -> "客户机已启动，但${mode.label}未在时限内完成首帧绘制\n${errorTail(errors, serial)}"
            else -> "启动超时\n${errorTail(errors, serial)}"
        }
    }

    private fun fallbackFrame(qmp: Qmp, screenshot: File): Bitmap? = runCatching {
        qmp.command("screendump", JSONObject().put("filename", screenshot.absolutePath))
        readScreen(screenshot)
    }.getOrNull()

    private fun errorTail(errors: File, serial: File) = readTail(errors).ifEmpty { readTail(serial) }

    private fun readTail(log: File): String {
        return RandomAccessFile(log, "r").use { file ->
            val length = minOf(file.length(), 1500).toInt()
            file.seek(file.length() - length)
            val bytes = ByteArray(length)
            file.readFully(bytes)
            String(bytes, Charsets.UTF_8).trim()
        }
    }

    private fun readScreen(file: File): Bitmap? {
        if (!file.isFile) return null
        file.inputStream().buffered().use { input ->
            var headerSize = 0
            fun headerByte(): Int = input.read().also { if (it >= 0) headerSize++ }
            fun token(): String {
                var byte = headerByte()
                while (byte >= 0 && byte <= 32) byte = headerByte()
                val value = StringBuilder()
                while (byte > 32 && value.length < 12) {
                    value.append(byte.toChar())
                    byte = headerByte()
                }
                return value.toString()
            }
            if (token() != "P6") return null
            val width = token().toIntOrNull() ?: return null
            val height = token().toIntOrNull() ?: return null
            if (token() != "255" || width !in 1..2048 || height !in 1..4096) return null
            val stride = (width + 1) / 2
            val rows = (height + 1) / 2
            val pixelBytes = file.length() - headerSize
            val rowBytes = pixelBytes / height
            if (pixelBytes % height != 0L || rowBytes !in (width * 3L)..(width * 3L + 3)) return null
            val row = ByteArray(rowBytes.toInt())
            val pixels = IntArray(stride * rows)
            for (y in 0 until height) {
                var offset = 0
                while (offset < row.size) {
                    val count = input.read(row, offset, row.size - offset)
                    if (count < 0) return null
                    offset += count
                }
                if (y % 2 == 0) {
                    for (x in 0 until width step 2) {
                        val i = x * 3
                        pixels[(y / 2) * stride + x / 2] = -0x1000000 or
                            ((row[i].toInt() and 255) shl 16) or ((row[i + 1].toInt() and 255) shl 8) or
                            (row[i + 2].toInt() and 255)
                    }
                }
            }
            return Bitmap.createBitmap(pixels, stride, rows, Bitmap.Config.ARGB_8888)
        }
    }

    private class Qmp(process: Process) {
        private val input = process.inputStream.bufferedReader()
        private val output = process.outputStream.bufferedWriter()

        init {
            val greeting = checkNotNull(input.readLine()) { "QEMU 没有提供控制台" }
            check(JSONObject(greeting).has("QMP")) { "QEMU 控制台格式错误" }
            command("qmp_capabilities")
        }

        fun command(name: String, args: JSONObject? = null): JSONObject {
            val request = JSONObject().put("execute", name)
            if (args != null) request.put("arguments", args)
            output.write(request.toString())
            output.newLine()
            output.flush()
            while (true) {
                val line = checkNotNull(input.readLine()) { "QEMU 控制台已关闭" }
                val reply = JSONObject(line)
                if (reply.has("return")) return reply
                if (reply.has("error")) error(reply.getJSONObject("error").getString("desc"))
            }
        }
    }

    private companion object {
        val runtimeLock = Any()
        private val userspaceLock = ReentrantLock()
        const val MAPPED_DISK_ADDRESS = 0x100000000L
        const val MAX_MAPPED_DISK_BYTES = 5L * 1024 * 1024 * 1024
        const val RAM_MIB = 2304
        const val SCANOUT_MIB = 128
    }

    private class SystemDiskMappingUnavailable(cause: Throwable) : Exception(cause)
}
