package com.hakios.vm

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal class UserspaceStorage(base: File) {
    private val apps = base.toPath().resolve("userspace-apps")
    private val probe = base.toPath().resolve("userspace-probe")

    companion object {
        const val HOME = "/var/root"
        private val kept = "root$HOME".split('/')

        private fun remove(path: Path) {
            if (Files.notExists(path, NOFOLLOW_LINKS)) return
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                    if (error != null) throw error
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        private fun directory(path: Path): Path {
            if (Files.notExists(path, NOFOLLOW_LINKS)) Files.createDirectory(path)
            check(Files.isDirectory(path, NOFOLLOW_LINKS)) { "应用数据目录异常，已停止写入。" }
            return path
        }
    }

    private fun location(bundle: String): Path {
        require(WindowApp.validBundle(bundle))
        return apps.resolve(bundle)
    }

    private fun cleanSession(work: Path) {
        var parent = work
        for (name in kept) {
            if (Files.notExists(parent, NOFOLLOW_LINKS)) return
            check(Files.isDirectory(parent, NOFOLLOW_LINKS)) { "无法安全清理应用临时目录。" }
            Files.newDirectoryStream(parent).use { files ->
                for (file in files) if (file.fileName.toString() != name) remove(file)
            }
            parent = parent.resolve(name)
        }
    }

    fun recover(): List<String> {
        remove(probe)
        if (Files.notExists(apps, NOFOLLOW_LINKS)) return emptyList()
        val saved = mutableListOf<String>()
        Files.newDirectoryStream(directory(apps)).use { entries ->
            for (work in entries) {
                val bundle = work.fileName.toString()
                if (!WindowApp.validBundle(bundle)) continue
                cleanSession(work)
                if (Files.isDirectory(work.resolve("root$HOME"), NOFOLLOW_LINKS)) saved.add(bundle)
            }
        }
        return saved.sorted()
    }

    fun clear(bundle: String) {
        directory(apps)
        remove(location(bundle))
    }

    fun start(persistent: WindowApp?): File {
        recover()
        if (persistent == null) return directory(probe).toFile()
        require(!persistent.sample)
        directory(apps)
        return directory(location(persistent.bundle)).toFile()
    }

    fun prepareHome(root: File) {
        val path = directory(root.toPath())
        val home = kept.drop(1).fold(path) { dir, name -> directory(dir.resolve(name)) }
        directory(home.resolve("Documents"))
        val library = directory(home.resolve("Library"))
        for (name in listOf("Application Support", "Caches", "Preferences")) directory(library.resolve(name))
        directory(path.resolve("tmp"))
    }

    fun finish(persistent: WindowApp?) {
        if (persistent == null) remove(probe) else cleanSession(location(persistent.bundle))
    }
}
