package com.hakios.vm

import android.hardware.HardwareBuffer
import android.opengl.EGL14.*
import android.opengl.EGLExt.EGL_OPENGL_ES3_BIT_KHR
import android.opengl.GLES30.*
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer

internal object ScanoutProgram {
    private val VERTEX = """#version 300 es
        out vec2 samplePosition;
        void main() {
            vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
            samplePosition = vec2(p.x, 1.0 - p.y);
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
    """.trimIndent()
    private val FRAGMENT = """#version 300 es
        precision mediump float;
        in vec2 samplePosition;
        uniform sampler2D scanout;
        uniform bool swapRedBlue;
        out vec4 color;
        void main() {
            vec4 pixel = texture(scanout, samplePosition);
            color = vec4(swapRedBlue ? pixel.bgr : pixel.rgb, 1.0);
        }
    """.trimIndent()

    fun create(): Int {
        val program = glCreateProgram()
        check(program != 0) { "无法分配显示程序" }
        val status = IntArray(1)
        fun attach(type: Int, name: String, source: String) {
            val shader = glCreateShader(type)
            check(shader != 0) { "无法分配${name}着色器" }
            try {
                glShaderSource(shader, source)
                glCompileShader(shader)
                glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
                check(status[0] == GL_TRUE) { "${name}着色器编译失败 ${glGetShaderInfoLog(shader).orEmpty().take(240)}" }
                glAttachShader(program, shader)
            } finally {
                glDeleteShader(shader)
            }
        }
        try {
            attach(GL_VERTEX_SHADER, "顶点", VERTEX)
            attach(GL_FRAGMENT_SHADER, "片段", FRAGMENT)
            glLinkProgram(program)
            glGetProgramiv(program, GL_LINK_STATUS, status, 0)
            check(status[0] == GL_TRUE) { "显示程序链接失败 ${glGetProgramInfoLog(program).orEmpty().take(240)}" }
            return program
        } catch (error: Throwable) {
            glDeleteProgram(program)
            throw error
        }
    }
}

internal fun softwareRenderer(renderer: String) =
    listOf("SwiftShader", "llvmpipe", "softpipe", "Software Rasterizer").any { renderer.contains(it, true) }

internal enum class RenderMode(val label: String) {
    GPU("GPU"), SOFTWARE("软件渲染"), METAL("Metal → Vulkan");

    fun configure(args: MutableList<String>, refreshRate: Float?) {
        if (this == SOFTWARE) {
            args.addAll(listOf("-fw_cfg", "name=opt/hakios/software-rendering,string=1"))
        }
        val rate = if (this == SOFTWARE) minOf(guestRefreshHz(refreshRate) ?: SOFTWARE_HZ, SOFTWARE_HZ).toFloat() else refreshRate
        guestDisplayConfig(rate)?.let { args.addAll(listOf("-fw_cfg", it)) }
    }

    companion object {
        const val SOFTWARE_HZ = 30
    }
}

internal data class GpuReport(
    val renderer: String,
    val version: String,
    val failure: String? = null,
    val framebufferFetch: Boolean = false,
    val bufferImport: Boolean = false
) {
    val issue: String? get() = when {
        failure != null -> failure
        renderer.isBlank() -> "无法识别 OpenGL ES 渲染器"
        softwareRenderer(renderer) -> "检测到软件渲染器，无法使用硬件加速。"
        else -> null
    }

    fun description(): String = listOfNotNull(
        renderer.ifBlank { null }, version.ifBlank { null },
        failure ?: "GPU 队列、绘制和像素回读通过",
        if (failure == null) "帧缓冲取色 ${if (framebufferFetch) "可用" else "未启用"} · ${if (bufferImport) "硬件缓冲导入通过" else "可用 EGL 输出"}" else null,
        if (failure == null) issue else null
    ).joinToString("\n")
}

internal object GpuProbe {
    fun checkDevice(gles: Int, packaged: Boolean = BuildConfig.GUEST_GPU): GpuReport {
        if (!packaged) return GpuReport("", "", "此构建未包含 GPU 命令翻译组件。")
        if (gles < 0x30000) return GpuReport("", "", "设备声明的 OpenGL ES 版本低于 3.0。")
        var renderer = ""
        var version = ""
        var stage = "加载 GPU 命令翻译组件"
        return try {
            System.loadLibrary("hakios_scanout")
            stage = "初始化 EGL"
            withContext {
                stage = "读取驱动信息"
                renderer = glGetString(GL_RENDERER).orEmpty()
                version = glGetString(GL_VERSION).orEmpty()
                check(renderer.isNotBlank() && version.isNotBlank()) { "驱动标识为空" }
                val major = IntArray(1)
                glGetIntegerv(GL_MAJOR_VERSION, major, 0)
                check(major[0] >= 3) { "驱动未提供 OpenGL ES 3 上下文" }
                stage = "编译显示着色器"
                val program = ScanoutProgram.create()
                stage = "初始化 GPU 命令队列"
                val gpu = GuestGpu(ByteBuffer.allocateDirect(0x110000))
                val handle = gpu.create(4, 4)
                check(handle != 0L) { "无法创建客户机渲染器" }
                try {
                    stage = "执行 GPU 命令"
                    val frame = gpu.probeFrame(handle)
                    check(frame.toInt() != 0) { "未生成测试纹理" }
                    stage = "验证绘制结果"
                    drawAndRead(program, frame.toInt())
                    val imported = canImportBuffer(gpu, handle)
                    GpuReport(renderer, version, framebufferFetch = frame ushr 32 != 0L, bufferImport = imported)
                } finally {
                    gpu.release(handle, true)
                    glDeleteProgram(program)
                }
            }
        } catch (error: Throwable) {
            if (error !is Exception && error !is LinkageError) throw error
            Log.w("HakiOS", "GPU probe failed at $stage on $renderer", error)
            GpuReport(renderer, version, "${stage}失败 · ${(error.message ?: error.javaClass.simpleName).take(256)}")
        }
    }

    private fun withContext(test: () -> GpuReport): GpuReport {
        check(eglGetCurrentContext() == EGL_NO_CONTEXT) { "当前线程已绑定 EGL 上下文" }
        fun problem(step: String) = "$step EGL 0x${eglGetError().toString(16)}"
        val display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
        check(display != EGL_NO_DISPLAY) { problem("获取显示设备") }
        check(eglInitialize(display, null, 0, null, 0)) { problem("初始化显示设备") }
        var surface = EGL_NO_SURFACE
        var context = EGL_NO_CONTEXT
        try {
            val attributes = intArrayOf(EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE)
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val count = IntArray(1)
            check(eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0)) { problem("选择配置") }
            check(count[0] > 0) { "没有支持 GLES 3 的 RGBA8 离屏配置" }
            context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT,
                intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE), 0)
            check(context != EGL_NO_CONTEXT) { problem("创建 GLES 3 上下文") }
            surface = eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL_WIDTH, 4, EGL_HEIGHT, 4, EGL_NONE), 0)
            check(surface != EGL_NO_SURFACE) { problem("创建离屏画面") }
            check(eglMakeCurrent(display, surface, surface, context)) { problem("绑定离屏画面") }
            return test()
        } finally {
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
            if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface)
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context)
            eglTerminate(display)
            eglReleaseThread()
        }
    }

    private fun drawAndRead(program: Int, texture: Int) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glBindVertexArray(0)
        glViewport(0, 0, 4, 4)
        glUseProgram(program)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, texture)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        val swap = glGetUniformLocation(program, "swapRedBlue")
        val pixels = ByteBuffer.allocateDirect(64)
        for (pass in 0..1) {
            glUniform1i(swap, pass)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
            glReadPixels(0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
            val error = glGetError()
            check(error == GL_NO_ERROR) { "GL 0x${error.toString(16)}" }
            for (index in 0 until 16) {
                val rgba = pixels.getInt(index * 4)
                val expected = if (pass == 0) 0xff0000ff.toInt() else 0x0000ffff
                check(rgba == expected) { "像素 $index 预期 ${expected.toUInt().toString(16)}，实际 ${rgba.toUInt().toString(16)}" }
            }
        }
    }

    private fun canImportBuffer(gpu: GuestGpu, handle: Long): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val extensions = eglQueryString(eglGetCurrentDisplay(), EGL_EXTENSIONS).orEmpty().split(' ')
        if ("EGL_ANDROID_native_fence_sync" !in extensions) return false
        return try {
            val usage = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                HardwareBuffer.USAGE_COMPOSER_OVERLAY
            HardwareBuffer.create(4, 4, HardwareBuffer.RGBA_8888, 1, usage).use { gpu.importOutput(handle, 0, it) }
        } catch (error: RuntimeException) {
            Log.i("HakiOS", "Optional GPU buffer import unavailable", error)
            false
        }
    }
}
