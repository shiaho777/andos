package com.hakios.vm

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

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
        val optionalFonts = setOf(
            "System/Library/Fonts/Core/HelveticaNeue.ttc",
            "System/Library/Fonts/CoreAddition/AppleColorEmoji-160px.ttc"
        )
    }

    private inner class Entry(val info: JSONObject) {
        val name = info.getString("name")
        val size = info.getInt("size")
        val digest = info.getString("prepared")
        var prepared: File? = null
        init {
            require(name in required || name in optionalFonts ||
                name.startsWith(CACHE) && cacheFile.matches(name.removePrefix(CACHE)))
            require(size > 0 && digest.matches(Regex("[0-9a-f]{64}")))
        }

        fun matches(file: Path, stopped: () -> Boolean = cancelled): Boolean {
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) != size.toLong()) return false
            return Files.newInputStream(file, NOFOLLOW_LINKS).use { IpaTransfer.hash(it, stopped).hex() } == digest
        }

        fun extract(cache: UserspaceCache, file: File, stopped: () -> Boolean) {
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
            check(matches(file.toPath(), stopped)) { "系统库处理结果与构建记录不符 · $name" }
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
        if (!Files.isRegularFile(cached, NOFOLLOW_LINKS)) return false
        try {
            Files.move(cached, target, ATOMIC_MOVE)
        } catch (_: NoSuchFileException) {
            return false
        }
        if (entry.matches(target) && target.toFile().setReadOnly()) return true
        Files.delete(target)
        return false
    }

    fun install(disk: File, root: File, progress: (String) -> Unit) {
        prepareCache()
        val base = root.canonicalFile
        val missing = mutableListOf<Entry>()
        for ((i, entry) in entries.withIndex()) {
            if (cancelled()) throw InterruptedIOException()
            progress("核对 iOS 16.5 系统库和字体 · ${i + 1}/${entries.size}")
            val file = base.resolve(entry.name)
            check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
            if (reuse(entry, folder.resolve(entry.digest).toPath(), file.toPath())) entry.prepared = file
            else missing.add(entry)
        }
        if (missing.isEmpty()) return
        val bytes = missing.sumOf { it.size.toLong() } + (128L shl 20)
        check(root.usableSpace >= bytes) { "准备系统库需要 ${(bytes + 1048575) shr 20} MiB 可用空间。" }
        missing.sortByDescending { it.size }
        prepareLibraries(missing.size, cancelled, { done ->
            progress("准备 iOS 16.5 系统库和字体 · $done/${missing.size}")
        }) { i, stopped ->
            val entry = missing[i]
            val file = base.resolve(entry.name)
            RandomAccessFile(disk, "r").use { source ->
                UserspaceCache(source, stopped).use { cache -> entry.extract(cache, file, stopped) }
            }
            entry.prepared = file
        }
    }

    fun release() {
        if (!Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS)) return
        for (entry in entries) {
            val file = entry.prepared ?: continue
            entry.prepared = null
            try {
                if (file.canonicalFile != file || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) ||
                    file.length() != entry.size.toLong()) continue
                Files.move(file.toPath(), folder.resolve(entry.digest).toPath(), ATOMIC_MOVE)
            } catch (_: IOException) {
                continue
            }
        }
    }
}

internal fun prepareLibraries(count: Int, cancelled: () -> Boolean, progress: (Int) -> Unit,
                              extract: (Int, () -> Boolean) -> Unit) {
    val failure = AtomicReference<Throwable?>()
    val owner = Thread.currentThread()
    val stopped = { failure.get() != null || owner.isInterrupted || cancelled() }
    var next = 0
    var done = 0
    fun work() {
        try {
            while (true) {
                val index = synchronized(failure) {
                    if (stopped()) throw InterruptedIOException()
                    if (next == count) return
                    next++
                }
                extract(index, stopped)
                synchronized(failure) {
                    if (stopped()) throw InterruptedIOException()
                    progress(++done)
                }
            }
        } catch (error: Throwable) {
            failure.compareAndSet(null, error)
        }
    }
    progress(0)
    val worker = if (count > 1) thread(name = "HakiOS-libraries") { work() } else null
    work()
    var interrupted = false
    while (worker?.isAlive == true) {
        try {
            worker.join()
        } catch (_: InterruptedException) {
            interrupted = true
            failure.compareAndSet(null, InterruptedIOException())
        }
    }
    if (interrupted) owner.interrupt()
    failure.get()?.let { throw it }
}
