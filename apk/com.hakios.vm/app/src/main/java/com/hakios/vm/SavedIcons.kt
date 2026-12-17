package com.hakios.vm

import java.io.File
import java.io.InterruptedIOException
import java.io.RandomAccessFile

internal class SavedIcons {
    private data class Entry(val offset: Long, val size: Int)
    private data class Bundle(val root: String, val names: List<List<String>>)
    private val files = mutableMapOf<String, Entry?>()
    private val bundles = mutableMapOf<SavedApp, Bundle>()
    private var overflow = false

    fun record(name: String, kind: Int, offset: Long, size: Long) {
        if (overflow || !name.endsWith(".png", true) || !name.startsWith("containers/Bundle/Application/")) return
        if (!name.substringBeforeLast('/').endsWith(".app") || name.count { it == '/' } != 5) return
        if (files.size >= 8192) {
            overflow = true
            return
        }
        val key = name.lowercase()
        files[key] = if (kind == 2 && size in 45..AppIcon.MAX_BYTES && key !in files) Entry(offset, size.toInt()) else null
    }

    fun declare(app: SavedApp, path: String, plist: ByteArray) {
        if (!overflow && bundles.size < 256) {
            bundles[app] = Bundle(path.substringBeforeLast('/').lowercase(), IpaPlist.iconFiles(plist))
        }
    }

    fun load(disk: File, apps: List<SavedApp>, cancelled: () -> Boolean, accept: (SavedApp, ByteArray) -> Boolean) {
        if (overflow || files.isEmpty()) return
        val byContainer = apps.associateBy { it.container }
        val ids = apps.groupingBy { it.info.id.lowercase() }.eachCount()
        val containers = apps.groupingBy { it.container.lowercase() }.eachCount()
        var budget = 16 shl 20
        var loaded = 0
        RandomAccessFile(disk, "r").use { file ->
            val header = ByteArray(40)
            nextApp@ for ((declared, bundle) in bundles) {
                val app = byContainer[declared.container] ?: continue
                if (loaded >= 96 || budget <= 0) break
                if (ids[app.info.id.lowercase()] != 1 || containers[app.container.lowercase()] != 1) continue
                for (group in bundle.names.ifEmpty { listOf(listOf("Icon", "Icon-60")) }) {
                    val entries = iconCandidates(group) { files["${bundle.root}/$it"] }.mapNotNull {
                        if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
                        file.seek(it.offset)
                        file.readFully(header)
                        val side = AppIcon.side(header)
                        if (side > 0) it to side else null
                    }.sortedByDescending { it.second }
                    for ((entry, _) in entries) {
                        if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
                        if (entry.size > budget) continue
                        budget -= entry.size
                        file.seek(entry.offset)
                        val bytes = ByteArray(entry.size)
                        file.readFully(bytes)
                        if (accept(app, bytes)) {
                            loaded++
                            continue@nextApp
                        }
                    }
                }
            }
        }
    }
}

internal fun <T : Any> iconCandidates(names: List<String>, lookup: (String) -> T?): List<T> {
    val matches = linkedSetOf<T>()
    for (name in names) {
        val stem = name.lowercase().removeSuffix(".png")
        for (scale in listOf("@3x", "@2x", "", "@1x")) {
            for (device in listOf("~iphone", "", "~ipad")) {
                lookup("$stem$scale$device.png")?.let(matches::add)
                if (matches.size == 16) return matches.toList()
            }
        }
    }
    return matches.toList()
}
