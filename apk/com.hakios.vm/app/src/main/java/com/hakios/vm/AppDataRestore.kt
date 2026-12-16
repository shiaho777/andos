package com.hakios.vm

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

internal class AppDataRestore private constructor(
    val app: SavedApp, private val head: SavedApps.Header, private val previous: SavedApps.Header,
    val current: Contents, val source: Contents
) {
    data class Contents(val files: Int, val bytes: Long, val folders: Int, val links: Int,
                        val first: Long, val stored: Long, val digest: String)

    fun save(disk: File, request: InstallRequest, checkImage: () -> Unit = {}) {
        SaveEditor.update(disk, app, head, request, checkImage, verify = { stage, next, root ->
            val written = inspect(stage, next, root, request)
            check(written.digest == source.digest) { "恢复后的应用数据校验失败。" }
        }) { root ->
            check(SavedApps.previousData(disk, app, head, root, request) == previous) {
                "上一代存档已变化，请重新确认。"
            }
            SavedTree.privateData(disk, previous, root, request) { insert(current.first, previous, it) }
            SavedTree.privateData(disk, head, root, request, action = ::remove)
        }
    }

    companion object {
        fun prepare(disk: File, app: SavedApp, storage: SaveStorage, request: InstallRequest): AppDataRestore {
            checkNotNull(storage[app].data) { "无法确认应用数据目录。" }
            val (head, root) = SavedApps.documentTarget(disk, app, request)
            check(head == storage.head) { "存档已变化，请重新选择应用。" }
            val previous = SavedApps.previousData(disk, app, head, root, request)
            val source = inspect(disk, previous, root, request)
            val current = inspect(disk, head, root, request)
            check(source.digest != current.digest) { "两代存档中的应用私有数据相同，无需恢复。" }
            check(source.stored <= storage.free + current.stored) { "恢复此应用后将超出 iOS 存档容量。" }
            return AppDataRestore(app, head, previous, current, source)
        }

        private fun inspect(disk: File, head: SavedApps.Header, root: String, request: InstallRequest): Contents {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            var files = 0
            var folders = 0
            var links = 0
            var bytes = 0L
            var first = head.size
            var stored = 0L
            RandomAccessFile(disk, "r").use { input ->
                SavedTree.privateData(disk, head, root, request) { record ->
                    when (record.kind) {
                        1 -> folders++
                        2 -> {
                            files++
                            bytes += record.size
                        }
                        3 -> {
                            check(record.size in 1..1023) { "应用符号链接异常，无法恢复。" }
                            links++
                        }
                        4 -> error("应用数据包含硬链接，无法单独恢复。")
                    }
                    first = minOf(first, record.start)
                    input.seek(head.offset + record.start)
                    var left = SaveEditor.aligned(record.data + record.size) - record.start
                    stored += left
                    while (left > 0) {
                        request.checkActive()
                        val count = minOf(left, buffer.size.toLong()).toInt()
                        input.readFully(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        left -= count
                    }
                }
            }
            return Contents(files, bytes, folders, links, first, stored, digest.digest().hex())
        }
    }
}
