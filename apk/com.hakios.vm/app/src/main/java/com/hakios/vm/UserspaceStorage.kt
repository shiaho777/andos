package com.hakios.vm

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal data class UserspaceUsage(val data: Long, val cache: Long)
internal data class UserspaceInventory(val homes: Map<String, UserspaceUsage>, val libraries: Long)

internal class UserspaceStorage(base: File) {
    private val apps = base.toPath().resolve("userspace-apps")
    private val restores = base.toPath().resolve("userspace-restores")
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

    private fun recoverRestores() {
        if (Files.notExists(restores, NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(directory(restores)).use { entries ->
            for (entry in entries) {
                val bundle = entry.fileName.toString()
                if (!WindowApp.validBundle(bundle)) continue
                val old = directory(entry).resolve("old")
                if (Files.exists(old, NOFOLLOW_LINKS)) {
                    val target = home(bundle, createParent = true)
                    if (Files.notExists(target, NOFOLLOW_LINKS)) {
                        check(Files.isDirectory(old, NOFOLLOW_LINKS))
                        Files.move(old, target, ATOMIC_MOVE)
                    } else check(Files.isDirectory(target, NOFOLLOW_LINKS))
                }
                remove(entry)
            }
        }
    }

    fun home(bundle: String, createParent: Boolean = false): Path {
        val work = location(bundle)
        val target = work.resolve("root$HOME")
        for (parent in listOf(apps, work, work.resolve("root"), work.resolve("root/var"))) {
            if (createParent) directory(parent)
            else if (Files.notExists(parent, NOFOLLOW_LINKS)) return target
            else check(Files.isDirectory(parent, NOFOLLOW_LINKS)) { "应用主目录路径异常。" }
        }
        check(Files.notExists(target, NOFOLLOW_LINKS) || Files.isDirectory(target, NOFOLLOW_LINKS)) {
            "应用主目录异常。"
        }
        return target
    }

    fun replaceHome(bundle: String, request: InstallRequest, build: (Path) -> Unit) {
        val target = home(bundle, createParent = true)
        val transaction = directory(restores).resolve(bundle)
        Files.createDirectory(transaction)
        val old = transaction.resolve("old")
        val staged = transaction.resolve("next")
        try {
            build(Files.createDirectory(staged))
            directory(staged.resolve("Documents"))
            val library = directory(staged.resolve("Library"))
            for (name in listOf("Application Support", "Caches", "Preferences")) directory(library.resolve(name))
            request.commit()
            if (Files.exists(target, NOFOLLOW_LINKS)) Files.move(target, old, ATOMIC_MOVE)
            Files.move(staged, target, ATOMIC_MOVE)
        } finally {
            recoverRestores()
        }
    }

    fun recover(): List<String> {
        recoverRestores()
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

    fun inventory(cache: File, request: InstallRequest): UserspaceInventory {
        fun measure(root: Path): UserspaceUsage {
            if (Files.notExists(root, NOFOLLOW_LINKS)) return UserspaceUsage(0, 0)
            var data = 0L
            var temporary = 0L
            val caches = root.resolve("Library/Caches")
            val tmp = root.resolve("tmp")
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    request.checkActive()
                    if (attrs.isRegularFile) {
                        if (file.startsWith(caches) || file.startsWith(tmp)) temporary += attrs.size()
                        else data += attrs.size()
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            return UserspaceUsage(data, temporary)
        }
        val saved = recover().associateWith { measure(home(it)) }
        val libraries = measure(cache.toPath().resolve("userspace-libraries"))
        return UserspaceInventory(saved, libraries.data + libraries.cache)
    }

    fun clearCache(bundle: String?, cache: File) {
        recoverRestores()
        if (bundle == null) {
            remove(cache.toPath().resolve("userspace-libraries"))
            return
        }
        val home = home(bundle)
        if (Files.notExists(home, NOFOLLOW_LINKS)) return
        val library = directory(home.resolve("Library"))
        remove(library.resolve("Caches"))
        directory(library.resolve("Caches"))
        remove(home.resolve("tmp"))
    }

    fun clear(bundle: String) {
        recoverRestores()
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
