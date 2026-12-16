package com.hakios.vm

import java.io.File
import java.text.Normalizer
import java.util.Locale

internal object SavedTree {
    fun key(path: String) = Normalizer.normalize(path, Normalizer.Form.NFD).uppercase(Locale.ROOT)

    fun visit(disk: File, head: SavedApps.Header, root: String, request: InstallRequest,
              visitChild: (SavedApps.Record) -> Unit) {
        val prefix = key(root) + "/"
        val parents = generateSequence(root) { it.substringBeforeLast('/', "").ifEmpty { null } }.associateBy(::key)
        val directories = mutableSetOf<String>()
        val names = mutableSetOf<String>()
        val timestamps = mutableSetOf<String>()
        SavedApps.visit(disk, head, request) record@{ record ->
            record.link?.let {
                check(!key(it).startsWith(prefix)) { "目标目录中有文件被硬链接引用，已取消操作。" }
            }
            val name = record.name
            val normalized = key(name)
            val parent = parents[normalized]
            if (parent == null && !normalized.startsWith(prefix)) return@record
            check(record.flags and 6 == 0) { "文件或目录受写入保护，已取消操作。" }
            if (parent != null) {
                check(name == parent && (record.kind == 1 || record.kind == 5)) { "存档目录异常，已取消操作。" }
            } else {
                check(name.startsWith("$root/") && name.substringBeforeLast('/') in directories &&
                    name.substringAfterLast('/') !in listOf("", ".", "..") &&
                    name.none { it == '\\' || it == ':' || it == '\uFFFD' || it.isISOControl() }) {
                    "存档路径异常，已取消操作。"
                }
            }
            when (record.kind) {
                1, 5 -> check(record.size == 0L) { "存档目录记录异常。" }
            }
            if (record.kind == 5) {
                check(name in directories && timestamps.add(name)) { "存档目录时间记录异常。" }
            } else {
                check(names.add(normalized)) { "存档路径重复，已取消操作。" }
                if (record.kind == 1) directories.add(name)
            }
            if (parent == null) visitChild(record)
        }
        check(directories.containsAll(parents.values)) { "存档目录不完整，请重新查看明细。" }
    }
}
