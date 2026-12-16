package com.hakios.vm

import java.io.File
import java.text.Normalizer
import java.util.Locale

internal object AppCache {
    private fun key(path: String) = Normalizer.normalize(path, Normalizer.Form.NFD).uppercase(Locale.ROOT)

    fun clear(disk: File, app: SavedApp, storage: SaveStorage, request: InstallRequest, checkImage: () -> Unit = {}): Int {
        val expected = checkNotNull(storage[app].data) { "无法确认应用数据目录。" }.caches
        check(expected > 0) { "没有可清理的缓存。" }
        var removed = 0
        SaveEditor.update(disk, app, storage.head, request, checkImage) { root ->
            val cache = "$root/Library/Caches"
            val prefix = key(cache) + "/"
            val parents = generateSequence(cache) { it.substringBeforeLast('/', "").ifEmpty { null } }.associateBy(::key)
            val directories = mutableSetOf<String>()
            val names = mutableSetOf<String>()
            var bytes = 0L
            SavedApps.visit(disk, storage.head, request) { record ->
                record.link?.let {
                    check(!key(it).startsWith(prefix)) { "缓存文件存在硬链接，已取消清理。" }
                }
                val name = record.name
                val normalized = key(name)
                val parent = parents[normalized]
                if (parent == null && !normalized.startsWith(prefix)) return@visit
                check(record.flags and 6 == 0) { "缓存文件或目录受写入保护，已取消清理。" }
                if (parent != null) {
                    check(name == parent && record.kind in setOf(1, 5)) { "缓存目录异常，已取消清理。" }
                } else {
                    check(name.startsWith("$cache/") && name.substringBeforeLast('/') in directories &&
                        name.substringAfterLast('/') !in listOf("", ".", "..") &&
                        name.none { it == '\\' || it == ':' || it == '\uFFFD' || it.isISOControl() }) {
                        "缓存路径异常，已取消清理。"
                    }
                }
                if (record.kind == 5) {
                    check(name in directories) { "缓存目录记录异常。" }
                    return@visit
                }
                check(names.add(normalized)) { "缓存路径重复，已取消清理。" }
                if (record.kind == 1) directories.add(name)
                if (record.kind == 2) {
                    remove(record)
                    bytes += record.size
                    removed++
                }
            }
            check(directories.containsAll(parents.values) && bytes == expected) { "缓存目录或大小已变化，请重新查看明细。" }
        }
        return removed
    }
}
