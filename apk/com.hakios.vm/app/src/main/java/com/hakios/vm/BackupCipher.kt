package com.hakios.vm

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal class BackupCipher private constructor(password: CharArray, salt: ByteArray) {
    private val key: SecretKeySpec
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var sequence = 0L

    init {
        val spec = PBEKeySpec(password, salt, 600000, 256)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            key = try {
                SecretKeySpec(raw, "AES")
            } finally {
                raw.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    private fun next(mode: Int): Cipher {
        val nonce = ByteBuffer.allocate(12).putInt(1).putLong(sequence++).array()
        cipher.init(mode, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(magic)
        return cipher
    }

    fun write(out: DataOutputStream, data: ByteArray, size: Int = data.size) {
        require(size in 0..BLOCK)
        val block = next(Cipher.ENCRYPT_MODE).doFinal(data, 0, size)
        out.writeInt(block.size)
        out.write(block)
    }

    fun read(input: DataInputStream, limit: Int): ByteArray {
        val size = input.readInt()
        require(size in 16..limit + 16) { "备份数据块长度异常。" }
        val block = ByteArray(size)
        input.readFully(block)
        return next(Cipher.DECRYPT_MODE).doFinal(block)
    }

    companion object {
        const val BLOCK = 65536
        private val magic = "HKAPDATA01".toByteArray()

        fun create(out: DataOutputStream, password: CharArray): BackupCipher {
            require(password.size in 8..256) { "请输入 8 至 256 位备份密码。" }
            val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
            out.write(magic)
            out.write(salt)
            return BackupCipher(password, salt)
        }

        fun open(input: DataInputStream, password: CharArray): BackupCipher {
            val header = ByteArray(magic.size)
            input.readFully(header)
            require(header.contentEquals(magic)) { "请选择 HakiOS 应用数据备份文件。" }
            val salt = ByteArray(32)
            input.readFully(salt)
            return BackupCipher(password, salt)
        }
    }
}
