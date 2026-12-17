package com.hakios.vm

import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

internal data class IpaSelection(val id: String, val sha256: String, val installBytes: Long? = null,
                                 val openAfterInstall: Boolean = false, val plan: InstallPlan? = null,
                                 val requiresMetal: Boolean = false, val prefersMetal: Boolean = false) : AppAction {
    init {
        require(installBytes != null || (!openAfterInstall && plan == null))
    }

    val install get() = installBytes != null
}

internal sealed class AppSession(private val disk: File, val action: AppAction?) : AutoCloseable {
    protected val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }

    private var pendingHeader: ByteArray? = null
    private var readySent = false
    private var readyTime = 0L

    protected fun writeHeader(data: ByteArray, waitForDesktop: Boolean = false) {
        pendingHeader = data.takeIf { waitForDesktop }
        RandomAccessFile(disk, "rw").use {
            it.seek(1536)
            it.write(data)
        }
    }

    fun desktopReady() {
        val header = pendingHeader ?: return
        if (this is IpaTransfer && status != IpaTransfer.Status.RECEIVED) return
        RandomAccessFile(disk, "rw").use {
            it.seek(1536)
            val current = ByteArray(512)
            it.readFully(current)
            check(header.contentEquals(current)) { "应用请求已变更，取消自动打开。" }
            it.seek(1536L + if (action is SavedAppAction) 8 else 360)
            it.writeByte(1)
        }
        readyTime = System.nanoTime()
        readySent = true
        pendingHeader = null
    }

    fun actionResult(): String? {
        val request = action ?: return null
        if (request is InstallBatch) {
            check(this is IpaTransfer)
            return when (status) {
                IpaTransfer.Status.PENDING -> null
                IpaTransfer.Status.FAILED -> error(checkNotNull(batchError))
                IpaTransfer.Status.RECEIVED -> {
                    val target = request.openTarget
                    val receipt = "iOS 已注册全部 ${request.items.size} 个应用。"
                    val launch = when {
                        target == null -> ""
                        batchOpened == true && readySent -> "已请求打开 ${target.id}。"
                        batchOpened == false || (readySent && System.nanoTime() - readyTime >= 60_000_000_000L) ->
                            "未确认自动打开 ${target.id}，可从 iOS 桌面打开。"
                        else -> return null
                    }
                    "$receipt${launch}请保存并退出以保留更改。"
                }
            }
        }
        if (this is IpaTransfer && status != IpaTransfer.Status.RECEIVED) return null
        val reply = ByteArray(512)
        RandomAccessFile(disk, "r").use {
            it.seek(2048)
            it.readFully(reply)
        }
        if (String(reply, 0, 8) != "HKIRES01" || !MessageDigest.isEqual(secret, reply.copyOfRange(16, 48))) return null
        if (request is SavedAppAction && request.operation == AppOperation.OPEN) return when (reply[8].toInt()) {
            10 -> "iOS 已接受打开 ${request.id} 的请求。"
            3 -> error("iOS 打开应用服务不可用，请检查启动镜像。")
            7 -> error("不能通过此入口打开系统应用。")
            9 -> error("应用已变更，请重新选择要打开的应用。")
            else -> error("iOS 未确认打开应用，请从 iOS 桌面尝试。")
        }
        if (request is SavedAppAction) return when (reply[8].toInt()) {
            8 -> "已卸载 ${request.id}，请保存并退出以保留更改。"
            3 -> error("iOS 卸载服务不可用，请检查启动镜像。")
            7 -> error("不能卸载系统应用。")
            9 -> error("应用已变更，请重新选择要卸载的应用。")
            else -> error("iOS 未确认卸载，未保存本次更改。")
        }
        check(request is IpaSelection)
        return when (reply[8].toInt()) {
            1 -> if (request.openAfterInstall)
                "已安装 ${request.id}，未确认自动打开。可从桌面打开，请保存并退出以保留应用。"
                else "已安装 ${request.id}，请保存并退出以保留应用。"
            11 -> {
                check(request.openAfterInstall && readySent) { "iOS 返回了未请求的自动打开结果。" }
                "已安装 ${request.id}，iOS 已接受打开请求。请保存并退出以保留应用。"
            }
            else -> error(installError(reply[8].toInt(), ByteBuffer.wrap(reply).getInt(12)))
        }
    }

    protected fun installError(status: Int, code: Int) = when (status) {
        2 -> "iOS 临时盘空间不足，无法展开并安装应用。"
        3 -> "iOS 安装服务不可用，请检查系统和启动镜像。"
        4 -> "iOS 拒绝安装应用，错误码 $code。"
        5 -> "iOS 未通过应用签名校验，请检查整个应用包的签名。"
        6 -> "iOS 未确认应用注册，未保存本次安装。"
        7 -> "不能覆盖系统应用。"
        else -> "iOS 返回了未知的安装结果。"
    }
}

internal class SavedAppSession private constructor(disk: File, request: SavedAppAction) : AppSession(disk, request) {
    private val header = ByteBuffer.allocate(512).apply {
        put(request.operation.command.toByteArray())
        position(24)
        put(secret)
        position(104)
        put(request.id.toByteArray())
        position(320)
        put(request.container.toByteArray())
    }.array()

    override fun close() = writeHeader(ByteArray(1024))

    companion object {
        fun open(state: QemuState, request: SavedAppAction, cancelled: () -> Boolean): SavedAppSession {
            check(request.image == state.image.sha256 &&
                SavedApps.read(state.disk, state.image.sha256, cancelled).singleOrNull { it.info.id == request.id }?.request(request.operation) == request) {
                "系统镜像或应用已变更，请重新选择应用。"
            }
            state.image.checkUnchanged()
            val session = SavedAppSession(state.disk, request)
            try {
                session.writeHeader(session.header, request.operation == AppOperation.OPEN)
                return session
            } catch (error: Throwable) {
                session.close()
                throw error
            }
        }
    }
}

internal class IpaTransfer private constructor(disk: File, private val sources: List<Source>, request: AppAction?) :
    AppSession(disk, request) {
    private class Source(val input: FileInputStream, val digest: ByteArray) {
        fun header(selection: IpaSelection?): ByteArray {
            val buffer = ByteBuffer.allocate(512)
            buffer.put("HKIPA001".toByteArray())
            buffer.position(16)
            buffer.putLong(input.channel.size())
            buffer.position(56)
            buffer.put(digest)
            if (selection != null) {
                require(selection.id.length in 1..200 && selection.id.matches(Regex("[A-Za-z0-9.-]+")))
                require(checkNotNull(selection.installBytes) in 1..(2L shl 30))
                buffer.put("INST".toByteArray())
                if (selection.openAfterInstall) buffer.put("OPEN".toByteArray())
                buffer.position(96)
                buffer.putLong(selection.installBytes).put(selection.id.toByteArray())
            }
            return buffer.array()
        }
    }

    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    @Volatile private var peer: Socket? = null
    enum class Status { PENDING, RECEIVED, FAILED }
    @Volatile var status = Status.PENDING
        private set
    private var worker: Thread? = null

    @Volatile var completed = 0
        private set
    @Volatile var batchOpened: Boolean? = null
        private set
    var batchError: String? = null
        private set
    @Volatile var sent = 0
        private set

    private fun start() {
        val batch = action as? InstallBatch
        val single = action as? IpaSelection
        val manifest = batch?.let {
            val data = ByteBuffer.allocate(sources.size * 512)
            for ((index, source) in sources.withIndex()) {
                val item = it.items[index]
                data.put(source.header(if (index == it.openIndex) item.copy(openAfterInstall = true) else item))
            }
            data.array()
        }
        val header = if (manifest == null) ByteBuffer.wrap(sources.single().header(single)) else {
            ByteBuffer.allocate(512).apply {
                put("HKIBAT01".toByteArray())
                put(10, sources.size.toByte())
                position(56)
                put(MessageDigest.getInstance("SHA-256").digest(manifest))
            }
        }
        header.putShort(8, server.localPort.toShort())
        header.position(24)
        header.put(secret)
        writeHeader(header.array(), single?.openAfterInstall == true || batch?.openIndex != null)
        worker = thread(name = "HakiOS-IPA", isDaemon = true) {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        peer = socket
                        if (server.isClosed) return@thread
                        socket.soTimeout = 2000
                        val reader = DataInputStream(socket.getInputStream())
                        val token = ByteArray(secret.size)
                        try {
                            reader.readFully(token)
                        } catch (_: IOException) {
                            return@use
                        }
                        if (!MessageDigest.isEqual(secret, token)) return@use
                        server.close()
                        socket.soTimeout = if (manifest == null) 300_000 else 0
                        val out = socket.getOutputStream()
                        if (manifest == null) {
                            val source = sources.single()
                            source.input.copyTo(out, 128 * 1024)
                            val reply = ByteArray(source.digest.size)
                            reader.readFully(reply)
                            check(MessageDigest.isEqual(source.digest, reply))
                        } else {
                            out.write(manifest)
                            for ((index, source) in sources.withIndex()) {
                                acknowledge(reader, source, 0)
                                source.input.copyTo(out, 128 * 1024)
                                sent = index + 1
                                acknowledge(reader, source, 1)
                                completed = index + 1
                            }
                        }
                        status = Status.RECEIVED
                        val target = batch?.openIndex
                        if (target != null) {
                            batchOpened = try {
                                acknowledge(reader, sources[target], 11)
                                true
                            } catch (_: IOException) {
                                false
                            } catch (_: IllegalStateException) {
                                false
                            }
                        }
                    }
                    peer = null
                }
            } catch (e: Exception) {
                if (status == Status.PENDING) {
                    if (batch != null) {
                        val reason = if (e is IllegalStateException) e.message else "传输中断或未收到安装结果。"
                        val index = completed.coerceAtMost(batch.items.lastIndex)
                        batchError = "批量安装在第 ${index + 1} 项 ${batch.items[index].id} 停止。$reason 本批更改未保存。"
                    }
                    status = Status.FAILED
                }
            } finally {
                server.close()
                sources.forEach { it.input.close() }
            }
        }
    }

    private fun acknowledge(reader: DataInputStream, source: Source, expected: Int) {
        val result = reader.readInt()
        val code = reader.readInt()
        val digest = ByteArray(32)
        reader.readFully(digest)
        check(MessageDigest.isEqual(source.digest, digest)) { "安装应答与应用包不符。" }
        check(result == expected) { installError(result, code) }
    }

    override fun close() {
        server.close()
        peer?.close()
        sources.forEach { it.input.close() }
        writeHeader(ByteArray(if (action != null) 1024 else 512))
        worker?.join(2000)
    }

    companion object {
        fun open(disk: File, source: File, expected: String, installation: IpaSelection? = null,
                 cancelled: () -> Boolean): IpaTransfer =
            prepare(disk, listOf(source), listOf(expected), installation, cancelled)

        fun openBatch(disk: File, files: List<File>, batch: InstallBatch, cancelled: () -> Boolean): IpaTransfer =
            prepare(disk, files, batch.items.map { it.sha256 }, batch, cancelled)

        private fun prepare(disk: File, files: List<File>, expected: List<String>, action: AppAction?,
                            cancelled: () -> Boolean): IpaTransfer {
            require(files.size == expected.size)
            val sources = mutableListOf<Source>()
            try {
                for ((index, file) in files.withIndex()) {
                    val input = file.inputStream()
                    try {
                        val digest = hash(input, cancelled)
                        val id = (action as? InstallBatch)?.items?.get(index)?.id
                        check(digest.hex() == expected[index]) { "所选 IPA ${id.orEmpty()}已变更，请重新选择。" }
                        input.channel.position(0)
                        sources.add(Source(input, digest))
                    } catch (error: Throwable) {
                        input.close()
                        throw error
                    }
                }
                val transfer = IpaTransfer(disk, sources, action)
                try {
                    transfer.start()
                    return transfer
                } catch (error: Throwable) {
                    transfer.close()
                    throw error
                }
            } catch (error: Throwable) {
                sources.forEach { it.input.close() }
                throw error
            }
        }

        fun hash(input: InputStream, cancelled: () -> Boolean): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(256 * 1024)
            while (true) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                val length = input.read(buffer)
                if (length < 0) return digest.digest()
                digest.update(buffer, 0, length)
            }
        }
    }
}
