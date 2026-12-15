package com.hakios.vm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

object VmTry {
    private const val FEATURE = "android.software.virtualization_framework"
    private const val MANAGE = "android.permission.MANAGE_VIRTUAL_MACHINE"
    private const val CUSTOM = "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"
    private const val API = "android.system.virtualmachine."
    private const val IMAGE = "avf-probe.bin"
    private const val MARKER = "HAKIOS_AVF_BOOTSTUB_READY"

    fun unavailable(context: Context): String? {
        if ("arm64-v8a" !in Build.SUPPORTED_64_BIT_ABIS) {
            return "当前设备不支持 ARM64 客户机探测。"
        }
        if (!context.packageManager.hasSystemFeature(FEATURE)) {
            return "当前设备未提供 Android 虚拟化框架（AVF）。"
        }
        if (context.checkSelfPermission(MANAGE) != PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(CUSTOM) != PackageManager.PERMISSION_GRANTED
        ) {
            return "当前系统未向 HakiOS 授予自定义虚拟机权限。"
        }
        return null
    }

    fun run(context: Context, onStage: (String) -> Unit): String {
        unavailable(context)?.let { return it }

        var stage = "连接 Android 虚拟化服务"
        fun advance(message: String) {
            stage = message
            onStage(message)
        }
        return try {
            advance(stage)
            val managerClass = Class.forName(API + "VirtualMachineManager")
            val manager = checkNotNull(context.getSystemService(managerClass)) {
                "系统没有提供 VirtualMachineManager"
            }
            val capabilities = managerClass.getMethod("getCapabilities").invoke(manager) as Int
            val nonProtected = managerClass.getField("CAPABILITY_NON_PROTECTED_VM").getInt(null)
            check(capabilities and nonProtected != 0) { "设备不支持非保护虚拟机" }

            advance("准备启动镜像")
            val path = File(context.filesDir, IMAGE)
            val atomicImage = AtomicFile(path)
            val output = atomicImage.startWrite()
            try {
                context.assets.open(IMAGE).use { it.copyTo(output) }
                atomicImage.finishWrite(output)
            } catch (error: Exception) {
                atomicImage.failWrite(output)
                throw error
            }

            advance("配置自定义虚拟机")
            val imageBuilderClass = Class.forName(API + "VirtualMachineCustomImageConfig\$Builder")
            val imageBuilder = imageBuilderClass.getConstructor().newInstance()
            imageBuilderClass.getMethod("setName", String::class.java).invoke(imageBuilder, "hakios-probe")
            imageBuilderClass.getMethod("setKernelPath", String::class.java)
                .invoke(imageBuilder, path.absolutePath)
            val image = imageBuilderClass.getMethod("build").invoke(imageBuilder)

            val configClass = Class.forName(API + "VirtualMachineConfig")
            val configBuilderClass = Class.forName(API + "VirtualMachineConfig\$Builder")
            val configBuilder = configBuilderClass.getConstructor(Context::class.java).newInstance(context)
            configBuilderClass.getMethod("setProtectedVm", Boolean::class.javaPrimitiveType)
                .invoke(configBuilder, false)
            configBuilderClass.getMethod("setMemoryBytes", Long::class.javaPrimitiveType)
                .invoke(configBuilder, 256L * 1024 * 1024)
            configBuilderClass.getMethod("setDebugLevel", Int::class.javaPrimitiveType)
                .invoke(configBuilder, configClass.getField("DEBUG_LEVEL_FULL").getInt(null))
            configBuilderClass.getMethod("setVmOutputCaptured", Boolean::class.javaPrimitiveType)
                .invoke(configBuilder, true)
            configBuilderClass.getMethod("setCustomImageConfig", image.javaClass)
                .invoke(configBuilder, image)
            val config = configBuilderClass.getMethod("build").invoke(configBuilder)

            advance("启动 Android 虚拟机")
            val vm = managerClass.getMethod("getOrCreate", String::class.java, configClass)
                .invoke(manager, "hakios-avf-probe", config)
            val vmClass = vm.javaClass
            val getStatus = vmClass.getMethod("getStatus")
            val statusRunning = vmClass.getField("STATUS_RUNNING").getInt(null)
            check(getStatus.invoke(vm) != statusRunning) { "上一次探测仍在运行" }

            vmClass.getMethod("run").invoke(vm)
            try {
                advance("读取客户机串口")
                (vmClass.getMethod("getConsoleOutput").invoke(vm) as InputStream).use { console ->
                    readConsole(console) { getStatus.invoke(vm) == statusRunning }
                }
            } finally {
                if (getStatus.invoke(vm) == statusRunning) {
                    vmClass.getMethod("stop").invoke(vm)
                }
            }
        } catch (error: Exception) {
            val cause = error.cause ?: error
            "$stage 失败\n${cause.message ?: cause.javaClass.simpleName}"
        }
    }

    private fun readConsole(console: InputStream, running: () -> Boolean): String {
        val output = ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline && output.size() < 16_384) {
            val available = minOf(console.available(), chunk.size, 16_384 - output.size())
            if (available > 0) {
                val size = console.read(chunk, 0, available)
                if (size < 0) break
                output.write(chunk, 0, size)
                val log = output.toString(Charsets.UTF_8.name())
                if (MARKER in log) return "AVF 客户机已执行 bootstub。\n\n${log.trim()}"
            } else {
                if (!running()) break
                Thread.sleep(50)
            }
        }
        val log = output.toString(Charsets.UTF_8.name()).trim()
        val result = "未收到 bootstub 的串口标记。"
        return if (log.isEmpty()) result else "$result\n\n$log"
    }
}
