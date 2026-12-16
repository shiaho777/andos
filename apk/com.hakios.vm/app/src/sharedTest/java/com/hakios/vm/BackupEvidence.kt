package com.hakios.vm

import java.io.DataInputStream
import java.util.Base64

internal fun verifyBackupCipher() {
    val raw = Base64.getDecoder().decode(
        "SEtBUERBVEEwMQABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fAAAAFlDKUPvZy0xoSJ1kznlXg/+t" +
        "r4CNbvUAAAAQgXk64n0ILz+2Sc8gEFypxwAAABabbmmVQlqG3BrlrDxpZ56B+8oYXdEi")
    val stream = DataInputStream(raw.inputStream())
    val cipher = BackupCipher.open(stream, "归档证据 🔐".toCharArray())
    check(cipher.read(stream, 6).contentEquals("record".toByteArray()))
    check(cipher.read(stream, 0).isEmpty())
    check(cipher.read(stream, 6).contentEquals("日志".toByteArray()))
    check(stream.read() == -1)
}
