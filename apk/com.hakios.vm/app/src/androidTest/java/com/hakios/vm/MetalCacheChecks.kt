package com.hakios.vm

import android.app.Instrumentation
import android.content.ContextWrapper
import java.nio.file.Files

internal fun Instrumentation.verifyMetalCache() {
    val scratch = Files.createTempDirectory(targetContext.cacheDir.toPath(), "mc").toFile()
    try {
        val sessions = scratch.resolve("s").apply { check(mkdir()) }
        val store = scratch.resolve("compiled").apply { check(mkdir()) }
        val context = object : ContextWrapper(targetContext) {
            override fun getCacheDir() = sessions
            override fun getCodeCacheDir() = store
        }
        fun render(): MetalCacheStats {
            val stats = MetalHost.verify(context)
            check(sessions.listFiles()?.isEmpty() == true)
            check(store.walkTopDown().none {
                it.name.endsWith(".log") || it.name == "gpu.sock" || it.name == "metal-data"
            })
            return stats
        }
        val cold = render()
        check(cold.translated > 0 && cold.written > 0) { "Cold cache $cold" }
        fun warm() {
            val hit = render()
            check(hit.translated < cold.translated && hit.loaded > 0 && hit.records > 0) { "Warm cache $hit" }
        }
        warm()
        val entries = store.walkTopDown().filter { it.isFile && it.name != "state" }.toList()
        check(entries.isNotEmpty())
        entries.forEach { it.writeBytes(byteArrayOf(1, 2, 3)) }
        val recovered = render()
        check(recovered.translated > 0 && recovered.written > 0) { "Damaged cache $recovered" }
        warm()
        check(store.deleteRecursively() && store.createNewFile())
        check(render().translated > 0)
    } finally {
        scratch.deleteRecursively()
    }
}
