package com.hakios.vm

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class DocumentExport(val app: SavedApp, count: Int, bytes: Long, input: FileInputStream) :
    PreparedExport(app.info.name, count, bytes, input)

internal open class PreparedExport(val title: String, val count: Int, val bytes: Long,
                                   private val input: FileInputStream) : Closeable {
    fun writeTo(output: OutputStream, request: InstallRequest) {
        val buffer = ByteArray(65536)
        while (true) {
            request.checkActive()
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
        }
        output.flush()
        request.commit()
    }

    override fun close() = input.close()
}

internal class AppDocuments private constructor(root: String, private val zip: ZipOutputStream) {
    private val prefix = "$root/Documents/"
    private val names = mutableSetOf<String>()
    private var pathBytes = 0
    private var bytes = 0L

    fun begin(path: String, size: Long): OutputStream? {
        if (!path.startsWith(prefix)) return null
        val name = "Documents/" + path.substring(prefix.length)
        check(name.none { it == '\\' || it == ':' || it.isISOControl() || it == '\uFFFD' } &&
            name.split('/').none { it.isEmpty() || it == "." || it == ".." } && names.add(name)) {
            "文档路径无效或重复，已停止导出。"
        }
        pathBytes += name.toByteArray().size
        check(names.size < 65535 && pathBytes <= 8 * 1024 * 1024) { "文档数量或路径总长度超出导出限制。" }
        bytes += size
        zip.putNextEntry(ZipEntry(name))
        return zip
    }

    companion object {
        fun prepare(app: SavedApp, root: String, cache: File, collect: (AppDocuments) -> Unit): DocumentExport {
            val temp = File.createTempFile("documents-", ".zip", cache)
            try {
                val input = temp.inputStream()
                try {
                    val docs = ZipOutputStream(temp.outputStream().buffered()).use { zip ->
                        check(temp.delete()) { "无法创建临时文档副本。" }
                        AppDocuments(root, zip).also(collect)
                    }
                    check(docs.names.isNotEmpty()) { "此应用的 Documents 目录中没有可导出的文件。" }
                    return DocumentExport(app, docs.names.size, docs.bytes, input)
                } catch (error: Throwable) {
                    input.close()
                    throw error
                }
            } finally {
                temp.delete()
            }
        }
    }
}
