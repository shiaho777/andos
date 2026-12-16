package com.hakios.vm

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class IpaImportJournal(private val folder: File) {
    private val pending = folder.resolve(".importing")
    private val committed = folder.resolve(".imported")

    fun recover() {
        if (committed.exists()) committed.deleteRecursively()
        if (!pending.exists()) return
        val backups = checkNotNull(pending.listFiles()) { "无法读取导入记录。" }
        for (file in backups) {
            val name = file.name.removeSuffix(".absent")
            check(name.endsWith(".ipa") && file.isFile) { "导入记录损坏，无法恢复应用包。" }
            val target = folder.resolve(name).toPath()
            if (name == file.name) {
                Files.move(file.toPath(), target, ATOMIC_MOVE, REPLACE_EXISTING)
            } else {
                Files.deleteIfExists(target)
                Files.delete(file.toPath())
            }
        }
        Files.delete(pending.toPath())
    }

    fun publish(targets: List<File>, write: (Int) -> Unit) {
        require(targets.size in 2..InstallBatch.LIMIT && targets.distinct().size == targets.size)
        require(targets.all { it.parentFile == folder && it.extension == "ipa" })
        check(!committed.exists() && pending.mkdir()) { "无法准备批量导入，请检查可用空间。" }
        try {
            for ((index, file) in targets.withIndex()) {
                if (file.exists()) {
                    Files.move(file.toPath(), pending.resolve(file.name).toPath(), ATOMIC_MOVE)
                } else {
                    Files.createFile(pending.resolve(file.name + ".absent").toPath())
                }
                write(index)
            }
            Files.move(pending.toPath(), committed.toPath(), ATOMIC_MOVE)
        } catch (error: Throwable) {
            recover()
            throw error
        }
        committed.deleteRecursively()
    }
}
