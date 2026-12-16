package com.hakios.vm

import java.io.File

internal object AppCache {
    fun clear(disk: File, app: SavedApp, storage: SaveStorage, request: InstallRequest, checkImage: () -> Unit = {}): Int {
        val expected = checkNotNull(storage[app].data) { "无法确认应用数据目录。" }.caches
        check(expected > 0) { "没有可清理的缓存。" }
        var removed = 0
        SaveEditor.update(disk, app, storage.head, request, checkImage) { root ->
            var bytes = 0L
            SavedTree.visit(disk, storage.head, "$root/Library/Caches", request) { record ->
                if (record.kind == 2) {
                    remove(record)
                    bytes += record.size
                    removed++
                }
            }
            check(bytes == expected) { "缓存目录或大小已变化，请重新查看明细。" }
        }
        return removed
    }
}
