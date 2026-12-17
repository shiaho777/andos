package com.hakios.vm

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InterruptedIOException
import java.nio.ByteBuffer

internal class MetalUsage(private val cancelled: () -> Boolean) {
    private val libraries = mutableSetOf<String>()
    private val linked = mutableSetOf<String>()
    private val executables = mutableMapOf<SavedApp, String>()
    private val bundles = mutableMapOf<SavedApp, String>()
    private var budget = 16 shl 20

    fun declare(app: SavedApp, path: String, executable: String?) {
        val root = path.substringBeforeLast('/') + "/"
        bundles[app] = root
        if (!executable.isNullOrBlank() && '/' !in executable) executables[app] = root + executable
    }

    fun prefix(path: String, size: Long): Int {
        if (size < 4 || !path.startsWith(BASE)) return 0
        val tail = path.substring(BASE.length).substringAfter('/', "")
        if (!tail.substringBefore('/').endsWith(".app")) return 0
        val part = tail.substringAfter('/', "")
        if (library(part)) return 4
        if (budget <= 0 || size < 32 || part.isEmpty()) return 0
        if ('/' in part && !(part.startsWith("Frameworks/") &&
            (part.endsWith(".dylib") || part.substringBeforeLast('/').endsWith(".framework")))) return 0
        return minOf(size, 65536L, budget.toLong()).toInt()
    }

    fun observe(path: String, data: ByteArray, n: Int, size: Long) {
        if (n < 4) return
        val magic = ByteBuffer.wrap(data).int
        if (signature(path, magic, size)) {
            if (libraries.size < 4096) libraries.add(path.substringBefore(".app/") + ".app/")
            return
        }
        if (n < 32 || magic !in MACH) return
        budget -= n
        val framework = "/Frameworks/" in path
        val image = try {
            IpaExecutable(ByteArrayInputStream(data, 0, n), size) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
            }.inspect(framework)
        } catch (_: EOFException) {
            return
        } catch (_: IllegalArgumentException) {
            return
        }
        if (image.metalLinked && linked.size < 4096) {
            linked.add(if (framework) path.substringBefore(".app/") + ".app/" else path)
        }
    }

    fun resolve(app: SavedApp): SavedApp {
        val root = bundles[app] ?: return app
        if (app.info.requiresMetal || (root !in libraries && root !in linked && executables[app]?.let(linked::contains) != true)) return app
        return app.copy(info = app.info.copy(prefersMetal = true))
    }

    companion object {
        private const val MAGIC = 0x4d544c42
        private const val PIPELINES = ".pipelinelib/pipelines.desc"
        private const val FUNCTIONS = ".pipelinelib/functions"

        fun signature(name: String, magic: Int, size: Long) = when {
            name.endsWith(".metallib", true) -> magic == MAGIC
            name.endsWith(PIPELINES, true) -> size >= 48 && magic == 0x0b000000
            name.endsWith(FUNCTIONS, true) -> size >= 40 && magic == 0x4c50504d
            else -> false
        }

        private const val BASE = "containers/Bundle/Application/"
        private val MACH = setOf(0xcffaedfe.toInt(), 0xcafebabe.toInt(), 0xcafebabf.toInt())

        fun library(relative: String): Boolean =
            (relative.endsWith(".metallib", true) || relative.endsWith(PIPELINES, true) || relative.endsWith(FUNCTIONS, true)) &&
            !relative.startsWith("PlugIns/") && !relative.startsWith("Watch/") &&
            !relative.startsWith("AppClips/") && !relative.contains(".appex/")
    }
}
