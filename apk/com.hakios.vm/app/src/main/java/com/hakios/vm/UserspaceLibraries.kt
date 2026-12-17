package com.hakios.vm

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class UserspaceLibraries(
    private val folder: File, index: JSONArray, private val cancelled: () -> Boolean
) {
    private companion object {
        const val CACHE = "System/Cryptexes/OS/System/Library/Caches/com.apple.dyld/"
        val cacheFile = Regex("""dyld_shared_cache_arm64(?:\.\d+(?:\.dyld(?:data|linkedit))?)?""")
        val required = setOf(
            "usr/lib/dyld",
            CACHE + "dyld_shared_cache_arm64",
            "System/Library/Fonts/CoreUI/SFUI.ttf",
            "System/Library/Fonts/Core/Helvetica.ttc",
            "System/Library/Fonts/LanguageSupport/PingFang.ttc"
        )
    }

    private inner class Entry(val info: JSONObject) {
        val name = info.getString("name")
        val size = info.getInt("size")
        val digest = info.getString("prepared")
        init {
            require(name in required || name.startsWith(CACHE) && cacheFile.matches(name.removePrefix(CACHE)))
            require(size > 0 && digest.matches(Regex("[0-9a-f]{64}")))
        }

        fun matches(file: Path): Boolean {
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) != size.toLong()) return false
            return Files.newInputStream(file, NOFOLLOW_LINKS).use { IpaTransfer.hash(it, cancelled).hex() } == digest
        }

        fun extract(cache: UserspaceCache, file: File) {
            val reads = info.getJSONArray("reads")
            cache.unpack(file, info.getLong("offset"), info.getLong("length"), size,
                info.getString("sha256"), IntArray(reads.length()) { reads.getInt(it) })
            val slides = info.getJSONArray("slides")
            if (slides.length() > 0) RandomAccessFile(file, "rw").use { mapped ->
                for (j in 0 until slides.length()) {
                    val slide = slides.getJSONArray(j)
                    cache.rebase(mapped, slide.getLong(0), slide.getLong(1), slide.getInt(2))
                }
            }
            check(matches(file.toPath())) { "系统库处理结果与构建记录不符 · $name" }
            check(file.setReadOnly()) { "无法保护系统库 · $name" }
        }
    }

    private val entries = List(index.length()) { Entry(index.getJSONObject(it)) }

    init {
        val names = entries.map { it.name }.toSet()
        require(names.size == entries.size && names.containsAll(required)) { "运行时系统库索引不完整。" }
    }

    private fun prepareCache() {
        val directory = folder.toPath()
        if (Files.notExists(directory, NOFOLLOW_LINKS)) Files.createDirectory(directory)
        check(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "系统库缓存目录异常。" }
        val wanted = entries.mapTo(mutableSetOf()) { it.digest }
        Files.newDirectoryStream(directory).use { files ->
            for (file in files) {
                val name = file.fileName.toString()
                if (name !in wanted && name.matches(Regex("[0-9a-f]{64}"))) Files.deleteIfExists(file)
            }
        }
    }

    private fun reuse(entry: Entry, cached: Path, target: Path): Boolean {
        if (Files.notExists(cached, NOFOLLOW_LINKS)) return false
        try {
            Files.createLink(target, cached)
        } catch (error: IOException) {
            if (Files.notExists(cached, NOFOLLOW_LINKS)) return false
            Files.move(cached, target)
        }
        if (entry.matches(target) && target.toFile().setReadOnly()) return true
        Files.delete(target)
        Files.deleteIfExists(cached)
        return false
    }

    fun install(disk: File, root: File, progress: (String) -> Unit) {
        prepareCache()
        val missing = mutableListOf<Entry>()
        for ((i, entry) in entries.withIndex()) {
            if (cancelled()) throw java.io.InterruptedIOException()
            progress("核对 iOS 16.5 系统库和字体 · ${i + 1}/${entries.size}")
            val file = root.resolve(entry.name)
            check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
            if (!reuse(entry, folder.resolve(entry.digest).toPath(), file.toPath())) missing.add(entry)
        }
        val bytes = missing.sumOf { it.size.toLong() } + (128L shl 20)
        check(root.usableSpace >= bytes) { "准备系统库需要 ${(bytes + 1048575) shr 20} MiB 可用空间。" }
        if (missing.isEmpty()) return
        RandomAccessFile(disk, "r").use { source ->
            UserspaceCache(source, cancelled).use { cache ->
                for ((i, entry) in missing.withIndex()) {
                    progress("准备 iOS 16.5 系统库和字体 · ${i + 1}/${missing.size}")
                    val file = root.resolve(entry.name)
                    entry.extract(cache, file)
                    try {
                        Files.createLink(folder.resolve(entry.digest).toPath(), file.toPath())
                    } catch (_: IOException) {
                        continue
                    }
                }
            }
        }
    }
}
