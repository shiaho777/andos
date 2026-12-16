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

internal data class IpaSelection(override val id: String, val sha256: String, val installBytes: Long? = null,
                                 val openAfterInstall: Boolean = false, val plan: InstallPlan? = null,
                                 override val requiresMetal: Boolean = false) : AppAction {
    init {
        require(installBytes != null || (!openAfterInstall && plan == null))
    }

    val install get() = installBytes != null
}

internal sealed class AppSession(private val disk: File, val action: AppAction?) : AutoCloseable {
    protected val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }

    private var pendingHeader: ByteArray? = null
    private var readySent = false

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
            it.seek(1536L + if (action is IpaSelection) 360 else 8)
            it.writeByte(1)
        }
        readySent = true
        pendingHeader = null
    }

    fun actionResult(): String? {
        val request = action ?: return null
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
        return when (reply[8].toInt()) {
            1 -> if (request is IpaSelection && request.openAfterInstall)
                "已安装 ${request.id}，未确认自动打开。可从桌面打开，请保存并退出以保留应用。"
                else "已安装 ${request.id}，请保存并退出以保留应用。"
            11 -> {
                check(request is IpaSelection && request.openAfterInstall && readySent) { "iOS 返回了未请求的自动打开结果。" }
                "已安装 ${request.id}，iOS 已接受打开请求。请保存并退出以保留应用。"
            }
            2 -> error("iOS 临时盘空间不足，无法展开并安装应用。")
            3 -> error("iOS 安装服务不可用，请检查系统和启动镜像。")
            4 -> error("iOS 拒绝安装应用，错误码 ${ByteBuffer.wrap(reply).getInt(12)}。")
            5 -> error("iOS 未通过应用签名校验，请检查整个应用包的签名。")
            6 -> error("iOS 未确认应用注册，未保存本次安装。")
            7 -> error("不能覆盖系统应用。")
            else -> error("iOS 返回了未知的安装结果。")
        }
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

internal class IpaTransfer private constructor(disk: File, private val input: FileInputStream,
                                              private val digest: ByteArray, private val installation: IpaSelection?) : AppSession(disk, installation) {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    @Volatile private var peer: Socket? = null
    enum class Status { PENDING, RECEIVED, FAILED }
    @Volatile var status = Status.PENDING
        private set
    private var worker: Thread? = null

    private fun start() {
        val header = ByteBuffer.allocate(512)
            .put("HKIPA001".toByteArray()).putShort(server.localPort.toShort())
        header.position(16)
        header.putLong(input.channel.size()).put(secret).put(digest)
        installation?.let {
            require(it.id.length in 1..200 && it.id.matches(Regex("[A-Za-z0-9.-]+")))
            require(checkNotNull(it.installBytes) in 1..(2L shl 30))
            header.put("INST".toByteArray())
            if (it.openAfterInstall) header.put("OPEN".toByteArray())
            header.position(96)
            header.putLong(it.installBytes).put(it.id.toByteArray())
        }
        writeHeader(header.array(), installation?.openAfterInstall == true)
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
                        socket.soTimeout = 300_000
                        input.copyTo(socket.getOutputStream(), 128 * 1024)
                        val reply = ByteArray(digest.size)
                        reader.readFully(reply)
                        status = if (MessageDigest.isEqual(digest, reply)) Status.RECEIVED else Status.FAILED
                    }
                    peer = null
                }
            } catch (_: IOException) {
                if (status == Status.PENDING) status = Status.FAILED
            } finally {
                server.close()
                input.close()
            }
        }
    }

    override fun close() {
        server.close()
        peer?.close()
        input.close()
        writeHeader(ByteArray(if (installation != null) 1024 else 512))
        worker?.join(2000)
    }

    companion object {
        fun open(disk: File, source: File, expected: String, installation: IpaSelection? = null,
                 cancelled: () -> Boolean): IpaTransfer {
            val input = source.inputStream()
            try {
                val digest = hash(input, cancelled)
                check(digest.hex() == expected) { "所选 IPA 已变更，请重新选择。" }
                input.channel.position(0)
                val transfer = IpaTransfer(disk, input, digest, installation)
                try {
                    transfer.start()
                    return transfer
                } catch (error: Throwable) {
                    transfer.close()
                    throw error
                }
            } catch (error: Throwable) {
                input.close()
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
