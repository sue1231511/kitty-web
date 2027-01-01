package app.kitty.band.proto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * 鉴权握手与链路加解密，照搬 Gadgetbridge 的 service/devices/xiaomi/XiaomiAuthService.java
 * （标签 2026.11.1）里的算法部分，由 Java 改写为 Kotlin。
 *
 *   Copyright (C) 2023-2024 Andreas Shimokawa, José Rebelo, Yoran Vulker
 *   本文件是 Gadgetbridge 的一部分，按 GNU Affero General Public License 第 3 版或更新版发布。
 */

internal class XiaomiCrypto(private val secretKey: ByteArray, private val device: CompanionDevice) {
    /** 鉴权通过后才为 true，之前的加密内容原样传递。 */
    var initialized = false

    private val phoneNonce = ByteArray(16)
    private val encryptionKey = ByteArray(16)
    private val decryptionKey = ByteArray(16)
    private val encryptionNonce = ByteArray(4)
    private val decryptionNonce = ByteArray(4)

    /** 每次握手重新取随机数，返回第一条鉴权命令。 */
    fun beginHandshake(): Command {
        initialized = false
        SecureRandom().nextBytes(phoneNonce)
        return Command(Command.TYPE_AUTH, CMD_NONCE, auth = Account(appVerify = AppVerify(phoneNonce)))
    }

    /**
     * 手环回了它的随机数和 HMAC：核对 HMAC，推出收发密钥，返回第二条鉴权命令。
     * HMAC 对不上（通常是密钥不对）时返回 null。
     */
    fun handleWatchNonce(verify: DeviceVerify): Command? {
        val step2 = computeAuthStep3Hmac(secretKey, phoneNonce, verify.nonce)
        step2.copyInto(decryptionKey, 0, 0, 16)
        step2.copyInto(encryptionKey, 0, 16, 32)
        step2.copyInto(decryptionNonce, 0, 32, 36)
        step2.copyInto(encryptionNonce, 0, 36, 40)
        if (!hmacSHA256(decryptionKey, verify.nonce + phoneNonce).contentEquals(verify.hmac)) return null
        val info = WireWriter().also { device.writeTo(it) }.toByteArray()
        return Command(Command.TYPE_AUTH, CMD_AUTH, auth = Account(appConfirm = AppConfirm(
            encryptedNonces = hmacSHA256(encryptionKey, phoneNonce + verify.nonce),
            encryptedInfo = encryptV1(info, 0),
        )))
    }

    /** 第一版链路和鉴权第二步用的加密：随机数后拼两个小端整数，其中第二个是包序号。 */
    fun encryptV1(data: ByteArray, packetIndex: Int): ByteArray {
        val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).put(encryptionNonce).putInt(0).putInt(packetIndex).array()
        return Ccm.encrypt(encryptionKey, nonce, data)
    }

    fun decryptV1(data: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).put(decryptionNonce).putInt(0).putInt(0).array()
        return Ccm.decrypt(decryptionKey, nonce, data)
    }

    /** 第二版链路：AES 计数器模式，密钥同时当初始向量。上游对此的注释是 "I wish I were kidding"。 */
    fun encryptV2(data: ByteArray) = ctr(Cipher.ENCRYPT_MODE, encryptionKey, data)

    fun decryptV2(data: ByteArray) = ctr(Cipher.DECRYPT_MODE, decryptionKey, data)

    private fun ctr(mode: Int, key: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CTR/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(key)) }
            .doFinal(data)

    companion object {
        const val CMD_NONCE = 26L
        const val CMD_AUTH = 27L

        /**
         * 把填写的密钥变成 16 字节，做法同 Gadgetbridge 的 getSecretKey：34 位且以 0x 开头就去掉前缀，
         * 按两位一字节解析后靠左放进 16 字节，后面补零（旧机型的纯数字账号不足 16 字节）。
         * 不是十六进制时得到全零，握手自然不会通过。
         */
        fun keyBytes(raw: String): ByteArray {
            val out = ByteArray(16)
            val text = raw.trim()
            val hex = if (text.length == 34 && text.startsWith("0x")) text.substring(2) else text
            if (hex.isEmpty() || hex.length % 2 != 0) return out
            val src = ByteArray(hex.length / 2)
            for (i in src.indices) {
                src[i] = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: return out
            }
            System.arraycopy(src, 0, out, 0, minOf(src.size, out.size))
            return out
        }

        /** 从密钥和两边的随机数推出 64 字节：解密钥、加密钥、解密随机数、加密随机数各占一段。 */
        fun computeAuthStep3Hmac(secretKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(phoneNonce + watchNonce, "HmacSHA256"))
            mac.init(SecretKeySpec(mac.doFinal(secretKey), "HmacSHA256"))
            val miwear = "miwear-auth".toByteArray()
            val output = ByteArray(64)
            var previous = ByteArray(0)
            var round: Byte = 1
            var i = 0
            while (i < output.size) {
                mac.update(previous)
                mac.update(miwear)
                mac.update(round)
                previous = mac.doFinal()
                for (b in previous) {
                    if (i >= output.size) break
                    output[i++] = b
                }
                round++
            }
            return output
        }

        fun hmacSHA256(key: ByteArray, input: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(input)
    }
}
