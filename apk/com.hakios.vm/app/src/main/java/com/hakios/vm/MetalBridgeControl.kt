package com.hakios.vm

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

internal class MetalBridgeControl(
    private val input: InputStream,
    private val output: OutputStream,
    private val failure: () -> String?
) {
    private enum class State { STARTING, LEGACY, RUNNING, PAUSED }
    private var state = State.STARTING

    private fun receive(deadline: Long): Char {
        while (input.available() == 0) {
            failure()?.let { error(it) }
            check(System.nanoTime() - deadline < 0) { "等待 Metal 通信进程确认超时。" }
            Thread.sleep(5)
        }
        val value = input.read()
        check(value >= 0) { "Metal 控制通道已关闭。" }
        return value.toChar()
    }

    fun connect(): MetalMemory {
        check(state == State.STARTING)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val message = buildString {
            while (true) {
                val byte = receive(deadline)
                if (byte == '\n') break
                check(length < 192 && byte in ' '..'~') { "Metal 启动消息无效。" }
                append(byte)
            }
        }
        check(message.startsWith("reims vm ready ")) { "Metal 通信进程未就绪。" }
        val memory = MetalMemory.parse(message.removeSuffix(" pause=1"))
        state = if (message.endsWith(" pause=1")) State.RUNNING else State.LEGACY
        return memory
    }

    fun setPaused(paused: Boolean) {
        check(state != State.STARTING)
        if (state == State.LEGACY) return
        val target = if (paused) State.PAUSED else State.RUNNING
        if (state == target) return
        val command = if (paused) 'P' else 'R'
        output.write(command.code)
        output.flush()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (paused) 30 else 5)
        check(receive(deadline) == command) { "Metal 通信进程的暂停状态不匹配。" }
        state = target
    }
}
