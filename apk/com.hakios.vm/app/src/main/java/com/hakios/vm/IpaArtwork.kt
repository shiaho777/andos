package com.hakios.vm

import android.graphics.Bitmap
import java.io.DataInputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal class IpaArtwork {
    private val images = mutableMapOf<File, Bitmap>()
    private var remaining = 16 shl 20

    operator fun get(file: File) = images[file]

    fun collect(file: File, zip: ZipFile, root: String, names: Set<String>, plist: ByteArray) {
        if (remaining <= 0 || images.size >= 96) return
        val entries = mutableMapOf<String, String?>()
        for (name in names) {
            if (!name.startsWith(root) || !name.endsWith(".png", true)) continue
            val relative = name.substring(root.length)
            if ('/' in relative) continue
            if (entries.size >= 8192) return
            val key = relative.lowercase()
            entries[key] = if (key in entries) null else name
        }
        if (entries.isEmpty()) return
        val groups = IpaPlist.iconFiles(plist).ifEmpty { listOf(listOf("Icon", "Icon-60")) }
        val header = ByteArray(40)
        for (group in groups) {
            val candidates = iconCandidates(group) { entries[it]?.let(zip::getEntry) }
            val ranked = candidates.mapNotNull { entry ->
                if (entry.size !in 45..AppIcon.MAX_BYTES) return@mapNotNull null
                val side = runCatching {
                    DataInputStream(zip.getInputStream(entry)).use { it.readFully(header) }
                    AppIcon.side(header)
                }.getOrDefault(0)
                if (side > 0) entry to side else null
            }.sortedByDescending { it.second }
            for ((entry, _) in ranked) {
                if (entry.size > remaining) continue
                remaining -= entry.size.toInt()
                val bitmap = runCatching { decode(zip, entry) }.getOrNull() ?: continue
                images[file] = bitmap
                return
            }
        }
    }

    private fun decode(zip: ZipFile, entry: ZipEntry): Bitmap? {
        val bytes = ByteArray(entry.size.toInt())
        DataInputStream(zip.getInputStream(entry)).use {
            it.readFully(bytes)
            if (it.read() != -1) return null
        }
        if (CRC32().apply { update(bytes) }.value != entry.crc) return null
        return AppIcon.decode(bytes)
    }
}
