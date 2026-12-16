package com.hakios.vm

import java.io.File

internal class AppDataReset private constructor(
    val app: SavedApp, private val head: SavedApps.Header, val contents: Contents
) {
    data class Contents(val files: Int, val folders: Int, val links: Int, val bytes: Long)

    fun save(disk: File, request: InstallRequest, checkImage: () -> Unit = {}) {
        SaveEditor.update(disk, app, head, request, checkImage) { root ->
            check(scan(disk, head, root, request, ::remove) == contents) { "数据已变化，请重新确认。" }
        }
    }

    companion object {
        private const val METADATA = ".com.apple.mobile_container_manager.metadata.plist"
        private val directories = listOf("Documents", "Library", "Library/Preferences", "Library/Caches", "SystemData", "tmp")
            .associateBy(SavedTree::key)

        fun prepare(disk: File, app: SavedApp, storage: SaveStorage, request: InstallRequest): AppDataReset {
            checkNotNull(storage[app].data) { "无法确认应用数据目录。" }
            val (head, root) = SavedApps.documentTarget(disk, app, request)
            check(head == storage.head) { "存档已变化，请重新查看明细。" }
            val contents = scan(disk, head, root, request) {}
            check(contents.files + contents.folders + contents.links > 0) { "没有可重置的私有数据。" }
            return AppDataReset(app, head, contents)
        }

        private fun scan(disk: File, head: SavedApps.Header, root: String, request: InstallRequest,
                         discard: (SavedApps.Record) -> Unit): Contents {
            var files = 0
            var folders = 0
            var links = 0
            var bytes = 0L
            SavedTree.visit(disk, head, root, request) { record ->
                val path = record.name.substring(root.length + 1)
                if (path == METADATA) {
                    check(record.kind == 2) { "应用容器标识异常。" }
                    return@visit
                }
                val directory = directories[SavedTree.key(path)]
                if (directory != null) {
                    check(path == directory && (record.kind == 1 || record.kind == 5)) { "应用基础目录异常。" }
                    return@visit
                }
                when (record.kind) {
                    1 -> folders++
                    2 -> {
                        files++
                        bytes += record.size
                    }
                    3, 4 -> links++
                }
                discard(record)
            }
            return Contents(files, folders, links, bytes)
        }
    }
}
