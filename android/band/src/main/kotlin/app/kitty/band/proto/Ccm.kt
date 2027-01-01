package app.kitty.band.proto

import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/*
 * AES-CCM，只用系统自带的 AES 原语实现。
 * 算法照搬 Gadgetbridge 内置的 Bouncy Castle CCMBlockCipher
 * （app/src/main/java/org/bouncycastle/shaded/crypto/modes/CCMBlockCipher.java，标签 2026.11.1），由 Java 改写为 Kotlin。
 * 版权与许可是上游随包附带的 bc-java.txt 里的那一份：
 *   Copyright (c) 2000-2024 The Legion of the Bouncy Castle Inc. (https://www.bouncycastle.org)
 *   MIT 许可，全文见 band/src/main/res/raw/bouncycastle_license.txt。
 * 只支持这里用得到的参数：12 字节随机数、4 字节标签、没有附加数据。
 */

/** AES-CCM：校验标签 4 字节，没有附加数据。 */
internal object Ccm {
    private const val BLOCK = 16
    private const val MAC_SIZE = 4

    private fun cipher(key: ByteArray): Cipher =
        Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }

    /** 计数块：首字节是 L-1，其后是随机数，最后 q 个字节是大端的计数。 */
    private fun counter(nonce: ByteArray, value: Int): ByteArray {
        val q = 15 - nonce.size
        val out = ByteBuffer.allocate(BLOCK).put((q - 1).toByte()).put(nonce).array()
        var rest = value
        for (i in 1..q) {
            out[BLOCK - i] = (rest and 0xff).toByte()
            rest = rest ushr 8
        }
        return out
    }

    /** CBC-MAC，末尾补零，取前 MAC_SIZE 字节；输入前面先拼上 B0。 */
    private fun mac(cipher: Cipher, nonce: ByteArray, data: ByteArray): ByteArray {
        val q = 15 - nonce.size
        val b0 = ByteBuffer.allocate(BLOCK)
            .put(((((MAC_SIZE - 2) / 2) and 7) shl 3 or (q - 1)).toByte()).put(nonce).array()
        var length = data.size
        var count = 1
        while (length > 0) {
            b0[BLOCK - count] = (length and 0xff).toByte()
            length = length ushr 8
            count++
        }
        val input = ByteBuffer.allocate(BLOCK + (data.size + BLOCK - 1) / BLOCK * BLOCK).put(b0).put(data).array()
        var running = ByteArray(BLOCK)
        for (offset in input.indices step BLOCK) {
            val mixed = ByteArray(BLOCK) { (input[offset + it].toInt() xor running[it].toInt()).toByte() }
            running = cipher.doFinal(mixed)
        }
        return running
    }

    private fun keystream(cipher: Cipher, nonce: ByteArray, source: ByteArray, target: ByteArray) {
        var offset = 0
        var value = 1
        while (offset < source.size) {
            val stream = cipher.doFinal(counter(nonce, value++))
            for (i in 0 until minOf(BLOCK, source.size - offset)) {
                target[offset + i] = (source[offset + i].toInt() xor stream[i].toInt()).toByte()
            }
            offset += BLOCK
        }
    }

    /** 返回密文，后面跟 4 字节标签。 */
    fun encrypt(key: ByteArray, nonce: ByteArray, payload: ByteArray): ByteArray {
        val cipher = cipher(key)
        val tag = mac(cipher, nonce, payload)
        val out = ByteArray(payload.size + MAC_SIZE)
        keystream(cipher, nonce, payload, out)
        val s0 = cipher.doFinal(counter(nonce, 0))
        for (i in 0 until MAC_SIZE) out[payload.size + i] = (tag[i].toInt() xor s0[i].toInt()).toByte()
        return out
    }

    /** 校验标签，不对就抛 IllegalArgumentException。 */
    fun decrypt(key: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray {
        require(data.size >= MAC_SIZE) { "data too short for CCM" }
        val cipher = cipher(key)
        val size = data.size - MAC_SIZE
        val out = ByteArray(size)
        keystream(cipher, nonce, data.copyOf(size), out)
        val s0 = cipher.doFinal(counter(nonce, 0))
        val expected = mac(cipher, nonce, out)
        var diff = 0
        for (i in 0 until MAC_SIZE) {
            val given = data[size + i].toInt() xor s0[i].toInt()
            diff = diff or (given xor expected[i].toInt())
        }
        if (diff != 0) throw IllegalArgumentException("mac check in CCM failed")
        return out
    }
}
