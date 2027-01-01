package app.kitty.band.spp

import app.kitty.band.BandTrace
import app.kitty.band.proto.Channel
import app.kitty.band.proto.Command
import app.kitty.band.proto.CompanionDevice
import app.kitty.band.proto.XiaomiCrypto
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/*
 * 经典蓝牙串口上的小米链路：收包、拆包、握手、确认与重发。
 * 照搬 Gadgetbridge 的 service/devices/xiaomi/XiaomiSppSupport.java、
 * XiaomiSppProtocolV1.java、XiaomiSppProtocolV2.java（标签 2026.11.1），由 Java 改写为 Kotlin。
 *
 *   Copyright (C) 2023-2024 José Rebelo, Yoran Vulker
 *   本文件是 Gadgetbridge 的一部分，按 GNU Affero General Public License 第 3 版或更新版发布。
 *
 * 所有状态只在 host.post 的那条线程上读写，所以不用加锁。
 */

/** 线程和定时器的出口：正式环境是单线程队列加调度器，测试里换成同步执行。 */
internal interface LinkHost {
    fun post(task: () -> Unit)

    /** 延迟后执行，返回取消函数。 */
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit
}

internal class BandLink(
    private val crypto: XiaomiCrypto,
    private val write: (ByteArray) -> Boolean,
    private val host: LinkHost,
    private val listener: Listener,
) {
    interface Listener {
        fun onAuthenticated()
        fun onAuthFailed()

        /** 鉴权之外的业务命令。 */
        fun onCommand(command: Command)

        /** 运动数据通道上的一块文件内容，格式是 [总块数 u16][当前块号 u16][数据]。 */
        fun onActivityChunk(chunk: ByteArray)

        /** 写不出去，或者连续三次没等到手环确认；只会回调一次。 */
        fun onDead()
    }

    private val rx = ByteArrayOutputStream()
    private var v2 = false
    private var frameCounter = 0
    private val encryptionCounter = AtomicInteger(0)
    private val window = SendWindow()
    private var versionTimer: (() -> Unit)? = null
    private var resendTimer: (() -> Unit)? = null
    private var resendPending = false
    private var timeoutsWithoutAck = 0
    private var open = false
    private var deadReported = false

    /** socket 连上后调用一次：清状态，发读协议版本的那一包。 */
    fun start() = host.post {
        open = true
        deadReported = false
        rx.reset()
        v2 = false
        frameCounter = 0
        encryptionCounter.set(0)
        window.clear()
        stopResendTimer()
        timeoutsWithoutAck = 0
        if (send(SppV1.versionRequest())) {
            versionTimer = host.schedule(VERSION_TIMEOUT_MILLIS) {
                versionTimer = null
                onVersion(ByteArray(0))
            }
        }
    }

    fun receive(data: ByteArray) = host.post {
        if (!open) return@post
        rx.write(data)
        processBuffer()
    }

    fun sendCommand(command: Command) = host.post {
        if (open) writeCommand(command) else traceWrite(command, "closed")
    }

    private fun traceWrite(command: Command, status: String) {
        val health = command.health ?: return
        val id = health.ackFileIds ?: health.fileIds ?: return
        val action = if (health.ackFileIds != null) "ACK" else "REQUEST"
        BandTrace.event("WRITE action=$action id=${BandTrace.id(id)} status=$status")
    }

    /** 不再收发，也不再等确认。 */
    fun close() = host.post {
        open = false
        versionTimer?.invoke()
        versionTimer = null
        stopResendTimer()
        window.clear()
    }

    private fun processBuffer() {
        while (true) {
            val buffer = rx.toByteArray()
            val result = if (v2) processV2(buffer) else processV1(buffer)
            val skip = when (result.first) {
                INCOMPLETE -> 0
                COMPLETE -> result.second
                else -> nextOffset(buffer).let { if (it < 0) buffer.size else it }
            }
            if (skip <= 0) return
            val rest = buffer.copyOfRange(skip, buffer.size)
            rx.reset()
            rx.write(rest)
        }
    }

    /** 从第二个字节起找下一个包的开头；processPacket 会再核对完整的魔数。 */
    private fun nextOffset(buffer: ByteArray): Int {
        val first = (if (v2) SppV2.PREAMBLE else SppV1.PREAMBLE)[0]
        for (i in 1 until buffer.size) if (buffer[i] == first) return i
        return -1
    }

    private fun processV1(buffer: ByteArray): Pair<Int, Int> {
        if (buffer.size < 11) return INCOMPLETE to 0
        if (!SppV1.PREAMBLE.contentEquals(buffer.copyOfRange(0, 3))) return INVALID to 0
        val packetSize = ((buffer[6].toInt() and 0xff) shl 8 or (buffer[5].toInt() and 0xff)) + 8
        if (buffer.size < packetSize) return INCOMPLETE to 0
        val packet = SppV1.decode(buffer.copyOfRange(0, packetSize)) ?: return INVALID to 0
        deliver(packet.channel, SppV1.plaintext(packet, crypto))
        return COMPLETE to packetSize
    }

    private fun processV2(buffer: ByteArray): Pair<Int, Int> {
        if (buffer.size < 8) return INCOMPLETE to 0
        if (!SppV2.PREAMBLE.contentEquals(buffer.copyOfRange(0, 2))) return INVALID to 0
        val packetSize = 8 + ((buffer[5].toInt() and 0xff) shl 8 or (buffer[4].toInt() and 0xff))
        if (buffer.size < packetSize) return INCOMPLETE to 0
        when (val packet = SppV2.decode(buffer.copyOfRange(0, packetSize))) {
            is SppV2.SessionConfig -> writeCommand(crypto.beginHandshake())
            is SppV2.Data -> {
                try {
                    deliver(packet.channel, SppV2.plaintext(packet, crypto))
                } catch (_: Exception) {
                    // 解不开的那一包丢掉，照常确认，免得手环一直重发
                }
                send(SppV2.ack(packet.sequence))
            }
            is SppV2.Ack -> onAck(packet.sequence)
            is SppV2.Nack -> onNack(packet.sequence)
            null -> Unit
        }
        return COMPLETE to packetSize
    }

    private fun deliver(channel: Channel, payload: ByteArray) {
        when (channel) {
            Channel.Version -> onVersion(payload)
            Channel.ProtobufCommand -> {
                val command = try {
                    Command.parse(payload)
                } catch (_: Exception) {
                    return
                }
                onCommand(command)
            }
            Channel.Activity -> listener.onActivityChunk(payload)
            else -> Unit
        }
    }

    private fun onVersion(payload: ByteArray) {
        if (payload.isNotEmpty() && payload[0].toInt() and 0xff >= 2) v2 = true
        if (!v2) {
            writeCommand(crypto.beginHandshake())
            return
        }
        // 发会话配置，等手环也回一条会话配置才开始握手
        stopResendTimer()
        timeoutsWithoutAck = 0
        send(SppV2.encodeFrame(SppV2.TYPE_SESSION_CONFIG, 0, SppV2.sessionConfig(SppV2.OP_START_SESSION_REQUEST)))
    }

    private fun onCommand(command: Command) {
        if (command.type == Command.TYPE_AUTH && !crypto.initialized) {
            when (command.subtype) {
                XiaomiCrypto.CMD_NONCE -> {
                    val verify = command.auth?.deviceVerify
                    val reply = if (verify == null) null else crypto.handleWatchNonce(verify)
                    if (reply == null) {
                        open = false
                        listener.onAuthFailed()
                    } else {
                        writeCommand(reply)
                    }
                }
                XiaomiCrypto.CMD_AUTH -> {
                    // 和上游一样不看状态码：密钥不对在上一条（随机数）就核出来并断开了，能等到这一条就是通过
                    crypto.initialized = true
                    listener.onAuthenticated()
                }
                else -> Unit
            }
            return
        }
        listener.onCommand(command)
    }

    private fun writeCommand(command: Command) {
        val bytes = command.encode()
        // 鉴权命令走鉴权通道，其余走命令通道
        val channel = if (command.type == Command.TYPE_AUTH) Channel.Authentication else Channel.ProtobufCommand
        if (v2) {
            // 内容在这里加密，序号等到真正写出时才取
            val payload = SppV2.dataPayload(channel, bytes, crypto)
            val sequence = window.nextSequenceNumber()
            val frame = SppV2.encodeFrame(SppV2.TYPE_DATA, sequence, payload)
            window.onSent(sequence, frame)
            val written = send(frame)
            traceWrite(command, if (written) "ok" else "failed")
            armResend()
        } else {
            val packet = SppV1.Packet(
                channel, true, false, SppV1.OP_SEND, frameCounter++ and 0xff,
                SppV1.dataTypeFor(channel), bytes,
            )
            val written = send(SppV1.encode(packet, crypto, encryptionCounter))
            traceWrite(command, if (written) "ok" else "failed")
        }
    }

    private fun onAck(sequence: Int) {
        if (window.onAck(sequence) > 0) onAckProgress()
    }

    private fun onNack(expected: Int) {
        onAck((expected - 1) and 0xff)
        if (window.oldestUnacked() != expected) return
        resend()
    }

    private fun resend() {
        window.unackedFrames().forEach { if (!send(it)) return }
        armResend()
    }

    private fun onAckProgress() {
        timeoutsWithoutAck = 0
        stopResendTimer()
        if (!window.isEmpty()) armResend()
    }

    private fun armResend() {
        if (resendPending) return
        resendPending = true
        resendTimer = host.schedule(RESEND_TIMEOUT_MILLIS) { onResendTimeout() }
    }

    private fun stopResendTimer() {
        resendTimer?.invoke()
        resendTimer = null
        resendPending = false
    }

    private fun onResendTimeout() {
        resendTimer = null
        resendPending = false
        if (window.isEmpty()) {
            timeoutsWithoutAck = 0
            return
        }
        val timeouts = ++timeoutsWithoutAck
        if (timeouts >= MAX_TIMEOUTS_WITHOUT_ACK) {
            BandTrace.event("LINK dead reason=transport_ack_timeout")
            dead()
            return
        }
        resend()
    }

    private fun send(frame: ByteArray): Boolean {
        if (!open) return false
        val ok = write(frame)
        if (!ok) {
            BandTrace.event("LINK dead reason=write_failed")
            dead()
        }
        return ok
    }

    private fun dead() {
        if (deadReported) return
        deadReported = true
        open = false
        versionTimer?.invoke()
        versionTimer = null
        stopResendTimer()
        window.clear()
        listener.onDead()
    }

    companion object {
        /** 手环 5 秒内不回协议版本，就按空版本处理，也就是走第一版。 */
        const val VERSION_TIMEOUT_MILLIS = 5_000L

        /// 和会话配置里声明的一样
        const val RESEND_TIMEOUT_MILLIS = 10_000L

        /// 连续这么多次超时都没等到任何确认，就当链路已经断了
        const val MAX_TIMEOUTS_WITHOUT_ACK = 3

        const val INCOMPLETE = 0
        const val COMPLETE = 1
        const val INVALID = 2

        /** 上游 XiaomiSupport 用的设备信息：手机型号、系统版本号、两位大写的语言代码。 */
        fun device(apiLevel: Int, phoneName: String, language: String) =
            CompanionDevice(apiLevel.toFloat(), phoneName, language.take(2).uppercase())
    }
}
