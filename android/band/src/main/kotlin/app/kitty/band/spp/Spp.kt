package app.kitty.band.spp

import app.kitty.band.proto.Channel
import app.kitty.band.proto.XiaomiCrypto
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/*
 * 小米手环经典蓝牙串口（SPP）的封包，照搬 Gadgetbridge 的
 * service/devices/xiaomi/XiaomiSppPacketV1.java、XiaomiSppPacketV2.java、
 * XiaomiSppProtocolV1.java、XiaomiSppProtocolV2.java 和 XiaomiSppV2SendWindow.java
 * （标签 2026.11.1），由 Java 逐行改写为 Kotlin。
 *
 *   Copyright (C) 2023-2024 José Rebelo, Yoran Vulker
 *   Copyright (C) 2024 Yoran Vulker
 *   本文件是 Gadgetbridge 的一部分，按 GNU Affero General Public License 第 3 版或更新版发布。
 */

/** 第一版封包：ba dc fe | 通道 | 标志 | 长度 | 操作码 | 帧序号 | 数据类型 | 内容 | ef。 */
internal object SppV1 {
    val PREAMBLE = byteArrayOf(0xba.toByte(), 0xdc.toByte(), 0xfe.toByte())
    val EPILOGUE = byteArrayOf(0xef.toByte())

    const val CHANNEL_VERSION = 0
    const val CHANNEL_PROTO_RX = 1
    const val CHANNEL_PROTO_TX = 2
    const val CHANNEL_FITNESS = 3
    const val CHANNEL_MASS = 5

    const val DATA_PLAIN = 0
    const val DATA_ENCRYPTED = 1
    const val DATA_AUTH = 2

    const val OP_READ = 0
    const val OP_SEND = 2

    class Packet(
        val channel: Channel,
        val flag: Boolean,
        val needsResponse: Boolean,
        val opCode: Int,
        val frameSerial: Int,
        val dataType: Int,
        val payload: ByteArray,
    )

    fun rawChannel(channel: Channel, tx: Boolean): Int = when (channel) {
        Channel.Version -> CHANNEL_VERSION
        Channel.Authentication, Channel.ProtobufCommand -> if (tx) CHANNEL_PROTO_TX else CHANNEL_PROTO_RX
        Channel.Activity -> CHANNEL_FITNESS
        Channel.Data -> CHANNEL_MASS
        else -> -1
    }

    fun channel(raw: Int): Channel = when (raw and 0xff) {
        CHANNEL_PROTO_RX, CHANNEL_PROTO_TX -> Channel.ProtobufCommand
        CHANNEL_FITNESS -> Channel.Activity
        CHANNEL_MASS -> Channel.Data
        CHANNEL_VERSION -> Channel.Version
        else -> Channel.Unknown
    }

    fun dataTypeFor(channel: Channel): Int = when (channel) {
        Channel.Authentication -> DATA_AUTH
        Channel.ProtobufCommand, Channel.Version, Channel.Data -> DATA_ENCRYPTED
        else -> DATA_PLAIN
    }

    fun decode(packet: ByteArray): Packet? {
        if (packet.size < 11) return null
        val buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val preamble = ByteArray(PREAMBLE.size).also { buffer.get(it) }
        if (!PREAMBLE.contentEquals(preamble)) return null

        var raw = buffer.get().toInt()
        if (raw and 0xf0 != 0) raw = 0x0f
        val flags = buffer.get().toInt()
        val flag = flags and 0x80 != 0
        val needsResponse = flags and 0x40 != 0

        // 长度里含 3 字节的内容头
        val payloadLength = (buffer.short.toInt() and 0xffff) - 3
        if (payloadLength + 11 > packet.size) return null

        val opCode = buffer.get().toInt() and 0xff
        val frameSerial = buffer.get().toInt() and 0xff
        val dataType = buffer.get().toInt() and 0xff
        val payload = ByteArray(payloadLength).also { buffer.get(it) }
        val epilogue = ByteArray(EPILOGUE.size).also { buffer.get(it) }
        if (!EPILOGUE.contentEquals(epilogue)) return null
        return Packet(channel(raw), flag, needsResponse, opCode, frameSerial, dataType, payload)
    }

    fun encode(packet: Packet, crypto: XiaomiCrypto?, encryptionCounter: AtomicInteger?): ByteArray {
        var payload = packet.payload
        if (packet.dataType == DATA_ENCRYPTED && packet.channel == Channel.ProtobufCommand) {
            val counter = encryptionCounter!!.incrementAndGet()
            payload = crypto!!.encryptV1(payload, counter)
            payload = ByteBuffer.allocate(payload.size + 2).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(counter.toShort()).put(payload).array()
        } else if (packet.dataType == DATA_ENCRYPTED) {
            payload = crypto!!.encryptV1(payload, 0)
        }
        return ByteBuffer.allocate(11 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(PREAMBLE)
            put((rawChannel(packet.channel, true) and 0xf).toByte())
            put(((if (packet.flag) 0x80 else 0) or (if (packet.needsResponse) 0x40 else 0)).toByte())
            putShort((payload.size + 3).toShort())
            put((packet.opCode and 0xff).toByte())
            put((packet.frameSerial and 0xff).toByte())
            put((packet.dataType and 0xff).toByte())
            put(payload)
            put(EPILOGUE)
        }.array()
    }

    /** 已加密的内容在手环鉴权完成前原样返回，之后解开；其余原样返回。 */
    fun plaintext(packet: Packet, crypto: XiaomiCrypto): ByteArray = when {
        packet.dataType != DATA_ENCRYPTED -> packet.payload
        !crypto.initialized -> packet.payload
        else -> crypto.decryptV1(packet.payload)
    }

    /** 连接后读协议版本的那一包：版本通道、读操作、明文、空内容。 */
    fun versionRequest(): ByteArray = encode(
        Packet(Channel.Version, true, true, OP_READ, 0, DATA_PLAIN, ByteArray(0)), null, null,
    )
}

/** 第二版封包：a5 a5 | 类型 | 序号 | 长度 | 校验 | 内容。 */
internal object SppV2 {
    val PREAMBLE = byteArrayOf(0xa5.toByte(), 0xa5.toByte())

    const val TYPE_NACK = 0
    const val TYPE_ACK = 1
    const val TYPE_SESSION_CONFIG = 2
    const val TYPE_DATA = 3

    const val OP_START_SESSION_REQUEST = 1
    const val OP_PLAINTEXT = 1
    const val OP_ENCRYPTED = 2

    const val CH_PROTOBUF = 1
    const val CH_DATA = 2
    const val CH_ACTIVITY = 5

    sealed class Packet(val type: Int, val sequence: Int)

    class Ack(sequence: Int) : Packet(TYPE_ACK, sequence)
    class Nack(sequence: Int) : Packet(TYPE_NACK, sequence)
    class SessionConfig(sequence: Int, val opCode: Int) : Packet(TYPE_SESSION_CONFIG, sequence)
    class Data(sequence: Int, val channel: Channel, val opCode: Int, val payload: ByteArray) :
        Packet(TYPE_DATA, sequence)

    private fun rawChannel(channel: Channel): Int = when (channel) {
        Channel.Authentication, Channel.ProtobufCommand -> CH_PROTOBUF
        Channel.Data -> CH_DATA
        Channel.Activity -> CH_ACTIVITY
        else -> -1
    }

    private fun channel(raw: Int): Channel = when (raw) {
        CH_PROTOBUF -> Channel.ProtobufCommand
        CH_ACTIVITY -> Channel.Activity
        CH_DATA -> Channel.Data
        else -> Channel.Unknown
    }

    /** 鉴权和数据通道明文发送，命令和运动数据通道加密发送。 */
    fun opCodeFor(channel: Channel): Int = when (channel) {
        Channel.Authentication, Channel.Data -> OP_PLAINTEXT
        Channel.ProtobufCommand, Channel.Activity -> OP_ENCRYPTED
        else -> -1
    }

    /** 校验只覆盖内容，CRC-16/ARC（多项式 0x8005，初值 0，输入输出都反射）。 */
    fun checksum(payload: ByteArray): Int {
        var crc = 0
        for (b in payload) {
            for (j in 0 until 8) {
                crc = crc shl 1
                if ((((crc shr 16) and 1) xor ((b.toInt() shr j) and 1)) == 1) crc = crc xor 0x8005
            }
        }
        return Integer.reverse(crc) ushr 16
    }

    fun encodeFrame(type: Int, sequence: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(PREAMBLE)
            put((type and 0xf).toByte())
            put((sequence and 0xff).toByte())
            putShort(payload.size.toShort())
            putShort(checksum(payload).toShort())
            put(payload)
        }.array()

    /** 来自官方 App 抓包的会话配置：版本 1.0.0、最大帧 64512、发送窗口 32、超时 10000 毫秒。 */
    fun sessionConfig(opCode: Int): ByteArray = byteArrayOf(
        opCode.toByte(),
        1, 3, 0, 1, 0, 0,
        2, 2, 0, 0, 0xfc.toByte(),
        3, 2, 0, 0x20, 0,
        4, 2, 0, 0x10, 0x27,
    )

    fun ack(sequence: Int): ByteArray = encodeFrame(TYPE_ACK, sequence, ByteArray(0))

    fun dataPayload(channel: Channel, body: ByteArray, crypto: XiaomiCrypto?): ByteArray {
        val opCode = opCodeFor(channel)
        val content = if (opCode == OP_ENCRYPTED) crypto!!.encryptV2(body) else body
        return ByteBuffer.allocate(2 + content.size).put((rawChannel(channel) and 0xf).toByte())
            .put(opCode.toByte()).put(content).array()
    }

    fun decode(packetBytes: ByteArray): Packet? {
        if (packetBytes.size < 8) return null
        val buffer = ByteBuffer.wrap(packetBytes).order(ByteOrder.LITTLE_ENDIAN)
        val preamble = ByteArray(PREAMBLE.size).also { buffer.get(it) }
        if (!PREAMBLE.contentEquals(preamble)) return null

        val type = buffer.get().toInt() and 0xf
        val sequence = buffer.get().toInt() and 0xff
        val length = buffer.short.toInt() and 0xffff
        val given = buffer.short.toInt() and 0xffff
        if (buffer.remaining() < length) return null

        val payload = ByteArray(length).also { buffer.get(it) }
        if (checksum(payload) != given) return null

        return when (type) {
            TYPE_SESSION_CONFIG -> if (payload.isEmpty()) null
            else SessionConfig(sequence, payload[0].toInt() and 0xff)
            TYPE_DATA -> {
                if (payload.size < 2) null else {
                    val inner = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                    val raw = inner.get().toInt() and 0xf
                    val opCode = inner.get().toInt() and 0xff
                    val body = ByteArray(inner.remaining()).also { inner.get(it) }
                    Data(sequence, channel(raw), opCode, body)
                }
            }
            TYPE_ACK -> Ack(sequence)
            TYPE_NACK -> Nack(sequence)
            else -> null
        }
    }

    /** 收到的数据包：加密的内容解开后返回，明文的原样返回。 */
    fun plaintext(packet: Data, crypto: XiaomiCrypto): ByteArray =
        if (packet.opCode == OP_ENCRYPTED) crypto.decryptV2(packet.payload) else packet.payload
}

/**
 * 发出去但还没被确认的数据帧。序号 8 位会回绕；确认是累积的，确认某个序号就释放它和它之前的全部帧。
 */
internal class SendWindow {
    private class Frame(val sequence: Int, val bytes: ByteArray)

    private val unacked = ArrayDeque<Frame>()
    private var next = 0

    @Synchronized fun nextSequenceNumber(): Int = next.also { next = (next + 1) and 0xff }

    /** 记下一帧，直到被确认。超过上限时最早的一帧被忘掉，不能再重发。 */
    @Synchronized fun onSent(sequence: Int, frame: ByteArray) {
        unacked.addLast(Frame(sequence, frame))
        while (unacked.size > MAX_TRACKED_FRAMES) unacked.removeFirst()
    }

    /** 返回被释放的帧数；序号对不上任何未确认的帧时返回 0。 */
    @Synchronized fun onAck(sequence: Int): Int {
        if (unacked.none { it.sequence == sequence }) return 0
        var released = 0
        do {
            val frame = unacked.removeFirst()
            released++
        } while (frame.sequence != sequence)
        return released
    }

    /** 最早一帧未确认的序号；全部确认完时返回 -1。 */
    @Synchronized fun oldestUnacked(): Int = unacked.firstOrNull()?.sequence ?: -1

    @Synchronized fun isEmpty(): Boolean = unacked.isEmpty()

    /** 未确认的帧，按发出的先后。 */
    @Synchronized fun unackedFrames(): List<ByteArray> = unacked.map { it.bytes }

    @Synchronized fun clear() {
        unacked.clear()
        next = 0
    }

    companion object {
        /** 序号空间的一半，保证一个序号最多对应一帧。 */
        const val MAX_TRACKED_FRAMES = 128
    }
}
