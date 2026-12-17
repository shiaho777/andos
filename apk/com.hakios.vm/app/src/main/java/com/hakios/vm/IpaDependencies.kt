package com.hakios.vm

import java.io.EOFException
import java.util.ArrayDeque
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal class IpaDependencies(private val zip: ZipFile, private val app: String, private val checkActive: () -> Unit) {
    private data class Link(val name: String, val loader: String, val paths: List<String>)

    private val pending = ArrayDeque<Link>()
    private val loaded = mutableSetOf<String>()
    private val rejected = mutableMapOf<String, String>()
    private var references = 0
    private var lookups = 0
    private var issue: String? = null

    fun inspect(info: IpaInfo, executable: ZipEntry): IpaInfo {
        val main = read(executable, false)
        if (main.unsupportedPlatform != null) return info.copy(unsupportedPlatform = main.unsupportedPlatform)
        var metal = info.prefersMetal || main.metalLinked
        var encrypted = main.encrypted
        var minimum = info.minimumOS
        var source: String? = null
        if (main.minimum != null && (compareVersions(main.minimum, minimum) ?: 1) > 0) minimum = main.minimum
        try {
            enqueue(main, "", emptyList())
            while (pending.isNotEmpty()) {
                checkActive()
                val link = pending.removeFirst()
                val (path, image) = resolve(link) ?: continue
                loaded.add(path)
                metal = metal || image.metalLinked
                encrypted = encrypted || image.encrypted
                if (image.minimum != null && (compareVersions(image.minimum, minimum) ?: 1) > 0) {
                    minimum = image.minimum
                    source = label(path)
                }
                enqueue(image, path.substringBeforeLast('/', ""), link.paths)
            }
        } catch (_: LimitReached) {
            if (issue == null) issue = "依赖项过多，未能检查全部内嵌库。"
        }
        return info.copy(minimumOS = minimum, minimumLibrary = source, libraryCount = loaded.size, libraryIssue = issue,
            prefersMetal = metal && !info.requiresMetal, encrypted = encrypted)
    }

    private fun read(entry: ZipEntry, library: Boolean) = zip.getInputStream(entry).buffered().use {
        IpaExecutable(it, entry.size, checkActive).inspect(library)
    }

    private fun enqueue(image: IpaExecutable.Image, loader: String, inherited: List<String>) {
        references += image.libraries.size + image.runPaths.size
        if (image.truncated || references > 4096) throw LimitReached()
        val paths = (image.runPaths.mapNotNull { expand(it, loader) } + inherited).distinct()
        for (name in image.libraries) pending.addLast(Link(name, loader, paths))
    }

    private fun resolve(link: Link): Pair<String, IpaExecutable.Image>? {
        val name = link.name
        val candidates = if (name.startsWith("@rpath/")) {
            val tail = name.removePrefix("@rpath/")
            link.paths.asSequence().mapNotNull { relative(it, tail) }
        } else sequenceOf(expand(name, link.loader)).filterNotNull()
        var problem: String? = null
        var local = false
        for (path in candidates) {
            if (path in loaded) return null
            local = true
            if (path in rejected) {
                problem = rejected.getValue(path)
                continue
            }
            val entry = zip.getEntry(app + path)?.takeUnless { it.isDirectory } ?: continue
            if (loaded.size + rejected.size >= 512) throw LimitReached()
            val image = try {
                read(entry, true)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: EOFException) {
                null
            }
            if (image != null && image.unsupportedPlatform == null) return path to image
            problem = if (image == null) "无法读取「${label(path)}」的 ARM64 动态库"
                else "依赖库「${label(path)}」面向 ${image.unsupportedPlatform}"
            rejected[path] = problem
        }
        if (local && issue == null) {
            if (problem == null && name.startsWith("@rpath/libswift") && name.endsWith(".dylib")) return null
            issue = (problem ?: "未在应用包中找到依赖库「${label(name)}」") + "，应用可能无法打开。"
        }
        return null
    }

    private fun expand(path: String, loader: String): String? {
        val base = when (path.substringBefore('/')) {
            "@loader_path" -> loader
            "@executable_path" -> ""
            else -> return null
        }
        return relative(base, path.substringAfter('/', ""))
    }

    private fun relative(base: String, suffix: String): String? {
        checkActive()
        if (++lookups > 16384) throw LimitReached()
        val parts = mutableListOf<String>()
        for (part in "$base/$suffix".split('/')) {
            when (part) {
                "", "." -> continue
                ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/").takeIf { it.length <= 1024 }
    }

    private fun label(path: String) = path.substringAfterLast('/')
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.take(96)

    private class LimitReached : Exception()
}
