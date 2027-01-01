package app.kitty.band

import app.kitty.band.proto.Account
import app.kitty.band.proto.AppVerify
import app.kitty.band.proto.Battery
import app.kitty.band.proto.Ccm
import app.kitty.band.proto.Channel
import app.kitty.band.proto.Command
import app.kitty.band.proto.DeviceInfo
import app.kitty.band.proto.DeviceVerify
import app.kitty.band.proto.Health
import app.kitty.band.proto.RealTimeStats
import app.kitty.band.proto.SystemMsg
import app.kitty.band.proto.WireWriter
import app.kitty.band.proto.XiaomiCrypto
import app.kitty.band.proto.readFields
import app.kitty.band.spp.BandLink
import app.kitty.band.spp.LinkHost
import app.kitty.band.spp.SendWindow
import app.kitty.band.spp.SppV1
import app.kitty.band.spp.SppV2
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun hex(text: String): ByteArray =
    text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal fun ctr(key: ByteArray, data: ByteArray): ByteArray =
    Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key)) }
        .doFinal(data)

/** 照搬 Gadgetbridge 的 XiaomiSppPacketV2Test 和 XiaomiSppV2SendWindowTest，再加第一版封包的样例。 */
class SppTest {
    private fun emptyFrame(type: Int, sequence: Int) =
        byteArrayOf(0xa5.toByte(), 0xa5.toByte(), type.toByte(), sequence.toByte(), 0, 0, 0, 0)

    @Test fun decodesAck() {
        val packet = SppV2.decode(emptyFrame(SppV2.TYPE_ACK, 0xf2))
        assertNotNull(packet)
        assertEquals(SppV2.TYPE_ACK, packet!!.type)
        assertEquals(0xf2, packet.sequence)
        assertTrue(packet is SppV2.Ack)
    }

    @Test fun decodesNack() {
        // 抓自 Mi Band 10：类型 0，序号是手环期待的下一个，内容为空
        val packet = SppV2.decode(hex("a5a500f600000000"))
        assertNotNull(packet)
        assertEquals(SppV2.TYPE_NACK, packet!!.type)
        assertEquals(0xf6, packet.sequence)
        assertTrue(packet is SppV2.Nack)
    }

    @Test fun rejectsShortBuffer() {
        assertNull(SppV2.decode(hex("a5a501")))
    }

    @Test fun rejectsTruncatedPayload() {
        // 声明有 6 字节内容，实际一个都没带
        assertNull(SppV2.decode(hex("a5a5030106000000")))
    }

    @Test fun rejectsChecksumMismatch() {
        assertNull(SppV2.decode(hex("a5a503010200ffff0102")))
    }

    @Test fun frameCarriesItsChecksum() {
        assertEquals(0, SppV2.checksum(ByteArray(0)))
        // 鉴权通道明文发送：内容头是通道号 1 和操作码 1
        val payload = SppV2.dataPayload(Channel.Authentication, hex("010203"), null)
        assertArrayEquals(hex("0101010203"), payload)
        val packet = SppV2.decode(SppV2.encodeFrame(SppV2.TYPE_DATA, 0x7f, payload)) as SppV2.Data
        assertEquals(0x7f, packet.sequence)
        assertEquals(SppV2.OP_PLAINTEXT, packet.opCode)
        assertArrayEquals(hex("010203"), packet.payload)
    }

    @Test fun sessionConfigMatchesTheOfficialAppCapture() {
        // 版本 01.00.00、最大帧 0xfc00、发送窗口 0x0020、超时 0x2710，每项是“类型、长度、值”
        assertArrayEquals(
            hex("01 010300 010000 020200 00fc 030200 2000 040200 1027"),
            SppV2.sessionConfig(SppV2.OP_START_SESSION_REQUEST),
        )
    }

    @Test fun versionRequestIsTheElevenBytePlainPacket() {
        assertArrayEquals(hex("badcfe 00 c0 0300 00 00 00 ef"), SppV1.versionRequest())
        val reply = SppV1.decode(hex("badcfe 00 80 0400 00 00 00 02 ef"))!!
        assertEquals(Channel.Version, reply.channel)
        assertTrue(reply.flag)
        assertFalse(reply.needsResponse)
        assertArrayEquals(hex("02"), reply.payload)
    }

    private fun send(window: SendWindow, count: Int) {
        repeat(count) {
            val sequence = window.nextSequenceNumber()
            window.onSent(sequence, byteArrayOf(sequence.toByte()))
        }
    }

    @Test fun ackIsCumulative() {
        val window = SendWindow()
        send(window, 5)
        assertEquals(3, window.onAck(2))
        assertEquals(3, window.oldestUnacked())
        assertEquals(2, window.unackedFrames().size)
    }

    @Test fun ignoresAnAckForNoUnackedFrame() {
        val window = SendWindow()
        send(window, 5)
        window.onAck(2)
        assertEquals(0, window.onAck(1))
        assertEquals(0, window.onAck(9))
        assertEquals(3, window.oldestUnacked())
    }

    @Test fun sequenceNumbersWrap() {
        val window = SendWindow()
        send(window, 254)
        window.onAck(253)
        send(window, 4)
        assertEquals(254, window.oldestUnacked())
        assertEquals(3, window.onAck(0))
        assertEquals(1, window.oldestUnacked())
        assertEquals(2, window.nextSequenceNumber())
    }

    @Test fun forgetsTheOldestFramesPastTheLimit() {
        val window = SendWindow()
        send(window, SendWindow.MAX_TRACKED_FRAMES + 2)
        assertEquals(2, window.oldestUnacked())
        assertEquals(SendWindow.MAX_TRACKED_FRAMES, window.unackedFrames().size)
    }

    @Test fun clearRestartsTheSequence() {
        val window = SendWindow()
        send(window, 3)
        window.clear()
        assertTrue(window.isEmpty())
        assertEquals(-1, window.oldestUnacked())
        assertEquals(0, window.nextSequenceNumber())
    }
}

/** 照搬 Gadgetbridge 的 XiaomiAuthServiceTest，再补几条手环回包的解析。 */
class ProtoTest {
    private val nonce = hex("00112233445566778899aabbccddeeff")

    @Test fun nonceCommandWithoutDeviceIdIsUnchangedOnTheWire() {
        // 与上游 XiaomiAuthServiceTest 的第二条同义：不带设备标识时，线上只有随机数一个字段
        val command = Command(Command.TYPE_AUTH, XiaomiCrypto.CMD_NONCE, auth = Account(appVerify = AppVerify(nonce)))
        assertArrayEquals(hex("0801101a1a15f201120a10") + nonce, command.encode())
        // 反过来解出来的随机数不变
        assertArrayEquals(nonce, Command.parse(command.encode()).auth!!.appVerify!!.nonce)
    }

    @Test fun deviceVerifyRoundTrips() {
        val hmac = ByteArray(32) { it.toByte() }
        val command = Command(Command.TYPE_AUTH, XiaomiCrypto.CMD_NONCE, auth = Account(deviceVerify = DeviceVerify(nonce, hmac)))
        val verify = Command.parse(command.encode()).auth!!.deviceVerify!!
        assertArrayEquals(nonce, verify.nonce)
        assertArrayEquals(hmac, verify.hmac)
    }

    @Test fun nonceCommandCarriesDeviceIdOnlyWhenSet() {
        val withId = AppVerify(nonce, "0123456789abcdef0123456789abcdef")
        val bytes = WireWriter().also { withId.writeTo(it) }.toByteArray()
        assertArrayEquals(hex("0a10") + nonce + hex("1220") + "0123456789abcdef0123456789abcdef".toByteArray(), bytes)
        val parsed = AppVerify.parse(bytes)
        assertEquals("0123456789abcdef0123456789abcdef", parsed.deviceId)
        assertArrayEquals(nonce, parsed.nonce)
    }

    @Test fun fetchAndRealtimeRequestsHaveTheExpectedBytes() {
        val today = Command(Command.TYPE_HEALTH, 1, health = Health(requestToday = true)).encode()
        assertArrayEquals(hex("0808 1001 5204 2a02 0800"), today)
        assertTrue(Command.parse(today).health!!.requestToday)

        val file = Command(Command.TYPE_HEALTH, 3, health = Health(fileIds = hex("01020304050607"))).encode()
        assertArrayEquals(hex("0808 1003 5209 1207 01020304050607"), file)
        assertArrayEquals(hex("01020304050607"), Command.parse(file).health!!.fileIds)

        // 回确认：上游 XiaomiProto 的 Health 里 activitySyncAckFileIds 是 3 号字段，命令子类型 5
        val ack = Command(Command.TYPE_HEALTH, 5, health = Health(ackFileIds = hex("01020304050607"))).encode()
        assertArrayEquals(hex("0808 1005 5209 1a07 01020304050607"), ack)
        assertArrayEquals(hex("01020304050607"), Command.parse(ack).health!!.ackFileIds)
        assertNull(Command.parse(file).health!!.ackFileIds)

        assertArrayEquals(hex("0808102d"), Command(Command.TYPE_HEALTH, 45).encode())
    }

    @Test fun readsMonitoringWithoutChangingSettingsOrAssumingMissingFlagsAreOff() {
        val get = Command(Command.TYPE_HEALTH, app.kitty.band.sync.BandSession.SUBTYPE_GET_MONITORING)
        assertArrayEquals(hex("0808 100a"), get.encode())
        val reply = Command.parse(hex("0808 100a 520e 420c 0800 100a 2a02 0801 4801 5802"))
        assertEquals("连续心率：每 10 分钟 · 高精度睡眠：开 · 睡眠呼吸监测：关", reply.health!!.monitoring!!.description())
        val partial = Command.parse(hex("0808 100a 5204 4202 4801"))
        assertEquals("连续心率：未知 · 高精度睡眠：未知 · 睡眠呼吸监测：未知", partial.health!!.monitoring!!.description())
    }

    @Test fun parsesBandReplies() {
        val list = WireWriter().apply {
            uint32(1, 8); uint32(2, 1)
            message(10) { bytes(2, hex("0102030405060708090a0b0c0d0e")) }
        }.toByteArray()
        assertEquals(1L, Command.parse(list).subtype)
        assertArrayEquals(hex("0102030405060708090a0b0c0d0e"), Command.parse(list).health!!.fileIds)

        val stats = WireWriter().apply {
            uint32(1, 8); uint32(2, 47)
            message(10) { message(39) { uint32(1, 120); uint32(4, 72) } }
        }.toByteArray()
        val realtime = Command.parse(stats).health!!.realtime!!
        assertEquals(120L, realtime.steps)
        assertEquals(72L, realtime.heartRate)

        val battery = WireWriter().apply {
            uint32(1, 2); uint32(2, 1); message(4) { message(2) { message(1) { uint32(1, 80) } } }
        }.toByteArray()
        assertEquals(80L, Command.parse(battery).system!!.battery!!.level)

        val info = WireWriter().apply {
            uint32(1, 2); uint32(2, 2)
            message(4) { message(3) { string(1, "SN123"); string(2, "1.2.3.4"); string(4, "M2345B1") } }
        }.toByteArray()
        assertEquals("1.2.3.4", Command.parse(info).system!!.deviceInfo!!.firmware)

        val status = Command(Command.TYPE_AUTH, 27, auth = Account(status = 1)).encode()
        assertArrayEquals(hex("0801 101b 1a02 4001"), status)
        assertEquals(1L, Command.parse(status).auth!!.status)
    }

    @Test fun bandRepliesEncodeBackToTheSameBytes() {
        // 上面三种回包由自己再写一遍，字节要和线上的写法一模一样
        val battery = WireWriter().apply {
            uint32(1, 2); uint32(2, 1); message(4) { message(2) { message(1) { uint32(1, 80) } } }
        }.toByteArray()
        assertArrayEquals(battery, Command(Command.TYPE_SYSTEM, 1, system = SystemMsg(battery = Battery(80))).encode())

        val info = WireWriter().apply {
            uint32(1, 2); uint32(2, 2)
            message(4) { message(3) { string(1, "SN123"); string(2, "1.2.3.4"); string(4, "M2345B1") } }
        }.toByteArray()
        val device = DeviceInfo("SN123", "1.2.3.4", "M2345B1")
        assertArrayEquals(info, Command(Command.TYPE_SYSTEM, 2, system = SystemMsg(deviceInfo = device)).encode())

        val stats = WireWriter().apply {
            uint32(1, 8); uint32(2, 47); message(10) { message(39) { uint32(1, 120); uint32(4, 72) } }
        }.toByteArray()
        assertArrayEquals(stats, Command(Command.TYPE_HEALTH, 47, health = Health(realtime = RealTimeStats(120, 0, 72))).encode())
        // 为 0 的字段不占位置（proto2 的 optional），只剩一个空的实时统计：字段号 39 的标签要两个字节
        val zero = Command(Command.TYPE_HEALTH, 47, health = Health(realtime = RealTimeStats())).encode()
        assertArrayEquals(hex("0808 102f 5203 ba02 00"), zero)
        assertEquals(0L, Command.parse(zero).health!!.realtime!!.heartRate)
    }

    @Test fun unknownFieldsAreSkipped() {
        val bytes = WireWriter().apply {
            uint32(1, 8); uint32(2, 47)
            bytes(99, hex("deadbeef"))
            message(10) { message(39) { uint32(4, 65); float(2, 1.5f) } }
            uint32(100, 0)
        }.toByteArray()
        assertEquals(65L, Command.parse(bytes).health!!.realtime!!.heartRate)
    }

    @Test fun keyBytesAcceptBothSpellingsAndRejectGarbage() {
        assertArrayEquals(nonce, XiaomiCrypto.keyBytes("0x00112233445566778899aabbccddeeff"))
        assertArrayEquals(nonce, XiaomiCrypto.keyBytes(" 00112233445566778899aabbccddeeff "))
        assertArrayEquals(ByteArray(16), XiaomiCrypto.keyBytes("nope"))
        assertArrayEquals(ByteArray(16), XiaomiCrypto.keyBytes(""))
        // 旧机型的纯数字账号：照上游的做法靠左放进 16 字节，后面补零
        assertArrayEquals(byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x90.toByte()) + ByteArray(11), XiaomiCrypto.keyBytes("1234567890"))
    }
}

class CryptoTest {
    private val key = hex("000102030405060708090a0b0c0d0e0f")
    private val nonce = hex("a0a1a2a3a4a5a6a7a8a9aaab")

    @Test fun ccmRoundTripsEveryBoundary() {
        for (size in listOf(0, 1, 15, 16, 17, 31, 32, 100)) {
            val payload = ByteArray(size) { it.toByte() }
            val sealed = Ccm.encrypt(key, nonce, payload)
            assertEquals(size + 4, sealed.size)
            assertArrayEquals(payload, Ccm.decrypt(key, nonce, sealed))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun ccmRejectsATamperedByte() {
        val sealed = Ccm.encrypt(key, nonce, hex("0102030405"))
        sealed[1] = 0
        Ccm.decrypt(key, nonce, sealed)
    }

    @Test(expected = IllegalArgumentException::class)
    fun ccmRejectsATamperedTag() {
        val sealed = Ccm.encrypt(key, nonce, hex("0102030405"))
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        Ccm.decrypt(key, nonce, sealed)
    }

    @Test fun ccmSealedBytesDependOnKeyNonceAndPayload() {
        val a = Ccm.encrypt(key, nonce, hex("aa"))
        assertFalse(a.contentEquals(Ccm.encrypt(key, hex("b0b1b2b3b4b5b6b7b8b9babbbcbc"), hex("aa"))))
        assertFalse(a.contentEquals(Ccm.encrypt(hex("ffffffffffffffffffffffffffffffff"), nonce, hex("aa"))))
        assertFalse(a.contentEquals(Ccm.encrypt(key, nonce, hex("ab"))))
        // 同一把密钥和随机数下密钥流一样，所以前一个字节的密文相同
        val longer = Ccm.encrypt(key, nonce, hex("aabbccdd"))
        assertArrayEquals(a.copyOf(1), longer.copyOf(1))
    }
}

/** 线程出口的同步替身：post 立即执行，定时任务攒着由测试决定什么时候触发。 */
internal class FakeHost : LinkHost {
    private val queue = ArrayDeque<() -> Unit>()
    private var draining = false
    val timers = mutableListOf<() -> Unit>()

    override fun post(task: () -> Unit) {
        queue.addLast(task)
        if (draining) return
        draining = true
        try {
            while (queue.isNotEmpty()) queue.removeFirst()()
        } finally {
            draining = false
        }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
        timers.add(task)
        return { timers.remove(task) }
    }

    fun fireTimers() {
        val due = timers.toList()
        timers.clear()
        due.forEach { it() }
    }
}

private class Events(private val trace: MutableList<String> = mutableListOf()) : BandLink.Listener {
    var authenticated = false
    var authFailed = false
    var dead = 0
    val commands = mutableListOf<Command>()
    val chunks = mutableListOf<ByteArray>()

    override fun onAuthenticated() { authenticated = true; trace.add("手机: 鉴权通过") }
    override fun onAuthFailed() { authFailed = true; trace.add("手机: 鉴权失败") }
    override fun onDead() { dead++; trace.add("手机: 链路断开") }
    override fun onCommand(command: Command) { commands.add(command); trace.add("手机: 命令 ${command.type}/${command.subtype}") }
    override fun onActivityChunk(chunk: ByteArray) { chunks.add(chunk); trace.add("手机: 文件块 ${chunk.size} 字节") }
}

/** 假手环：按真实流程回应。全在内存里，不碰蓝牙；密钥、随机数、命令都是测试里现编的。 */
private class FakeBand(
    private val secret: ByteArray,
    private val acks: Boolean,
    private val authStatus: Long = 1,
    private val trace: MutableList<String> = mutableListOf(),
) {
    lateinit var link: BandLink
    val commands = mutableListOf<Command>()
    val seen = mutableListOf<Int>()
    var deviceInfo: ByteArray? = null
    var noncesOk = false

    private var phoneNonce = ByteArray(0)
    private var watchNonce = ByteArray(0)
    private var sendKey = ByteArray(16)
    private var receiveKey = ByteArray(16)
    private var phoneSendNonce = ByteArray(4)

    /** 手环回给手机的明文数据包。 */
    private fun plain(command: Command) = SppV2.encodeFrame(
        SppV2.TYPE_DATA, 250,
        byteArrayOf(SppV2.CH_PROTOBUF.toByte(), SppV2.OP_PLAINTEXT.toByte()) + command.encode(),
    )

    /** 手环回给手机的加密数据包。 */
    private fun sealed(channel: Int, body: ByteArray) = SppV2.encodeFrame(
        SppV2.TYPE_DATA, 251,
        byteArrayOf(channel.toByte(), SppV2.OP_ENCRYPTED.toByte()) + ctr(sendKey, body),
    )

    /** 收到手机写出的一帧。 */
    fun onPhoneFrame(frame: ByteArray) {
        if (frame.contentEquals(SppV1.versionRequest())) {
            trace.add("band: 版本请求，回版本 2")
            link.receive(hex("badcfe 00 80 0400 00 00 00 02 ef"))
            return
        }
        if (!frame.copyOfRange(0, 2).contentEquals(SppV2.PREAMBLE)) {
            trace.add("band: 不认识的 ${frame.size} 字节包")
            return
        }
        when (frame[2].toInt() and 0xf) {
            SppV2.TYPE_SESSION_CONFIG -> {
                trace.add("band: 会话配置")
                link.receive(SppV2.encodeFrame(SppV2.TYPE_SESSION_CONFIG, 0, SppV2.sessionConfig(2)))
            }
            SppV2.TYPE_DATA -> {
                val sequence = frame[3].toInt() and 0xff
                seen.add(sequence)
                data(sequence, frame.copyOfRange(8, frame.size))
            }
        }
    }

    private fun data(sequence: Int, payload: ByteArray) {
        val isPlain = payload[1].toInt() == SppV2.OP_PLAINTEXT
        val body = if (isPlain) payload.copyOfRange(2, payload.size) else ctr(receiveKey, payload.copyOfRange(2, payload.size))
        val command = Command.parse(body)
        trace.add("band: 命令 ${command.type}/${command.subtype} 明文=$isPlain")
        if (isPlain && command.subtype == XiaomiCrypto.CMD_NONCE) {
            phoneNonce = command.auth!!.appVerify!!.nonce
            watchNonce = ByteArray(16) { (it * 7 + 3).toByte() }
            val step2 = XiaomiCrypto.computeAuthStep3Hmac(secret, phoneNonce, watchNonce)
            sendKey = step2.copyOfRange(0, 16)
            receiveKey = step2.copyOfRange(16, 32)
            phoneSendNonce = step2.copyOfRange(36, 40)
            val hmac = XiaomiCrypto.hmacSHA256(sendKey, watchNonce + phoneNonce)
            val verify = Command(Command.TYPE_AUTH, XiaomiCrypto.CMD_NONCE, auth = Account(deviceVerify = DeviceVerify(watchNonce, hmac)))
            link.receive(plain(verify))
            return
        }
        if (isPlain && command.subtype == XiaomiCrypto.CMD_AUTH) {
            val confirm = command.auth!!.appConfirm!!
            noncesOk = confirm.encryptedNonces.contentEquals(XiaomiCrypto.hmacSHA256(receiveKey, phoneNonce + watchNonce))
            deviceInfo = Ccm.decrypt(receiveKey, phoneSendNonce + ByteArray(8), confirm.encryptedInfo)
            val status = Command(Command.TYPE_AUTH, XiaomiCrypto.CMD_AUTH, auth = Account(status = authStatus))
            link.receive(plain(status))
            return
        }
        commands.add(command)
        if (acks) link.receive(SppV2.ack(sequence))
    }

    fun ack(sequence: Int) {
        trace.add("band: 确认 $sequence")
        link.receive(SppV2.ack(sequence))
    }

    fun reply(command: Command) = link.receive(sealed(SppV2.CH_PROTOBUF, command.encode()))

    fun activityChunk(chunk: ByteArray) = link.receive(sealed(SppV2.CH_ACTIVITY, chunk))
}

private fun nack(sequence: Int) = byteArrayOf(0xa5.toByte(), 0xa5.toByte(), 0, sequence.toByte(), 0, 0, 0, 0)

class LinkTest {
    private val secret = XiaomiCrypto.keyBytes("0x00112233445566778899aabbccddeeff")
    private lateinit var host: FakeHost
    private lateinit var events: Events
    private lateinit var link: BandLink
    private lateinit var band: FakeBand
    private val written = mutableListOf<ByteArray>()
    private val trace = mutableListOf<String>()
    private var dropOutbound = false

    private fun note(frame: ByteArray) {
        val kind = when {
            frame.contentEquals(SppV1.versionRequest()) -> "v1 版本请求"
            frame.size >= 8 && frame[0] == 0xa5.toByte() && frame[1] == 0xa5.toByte() ->
                "v2 类型${frame[2].toInt() and 0xf} 序号${frame[3].toInt() and 0xff} 长${(frame[4].toInt() and 0xff) or ((frame[5].toInt() and 0xff) shl 8)}"
            else -> "${frame.size} 字节"
        }
        trace.add("手机发出 $kind")
    }

    /**
     * 走完握手，并把握手那两帧确认掉，让后面每条重发测试都从空的发送窗口开始。
     * 所以测试里发出的第一帧序号是 2，不是 0。
     */
    private fun start(key: ByteArray = secret, acks: Boolean = true, authStatus: Long = 1) {
        host = FakeHost()
        events = Events(trace)
        written.clear()
        trace.clear()
        dropOutbound = false
        band = FakeBand(secret, acks, authStatus, trace)
        val crypto = XiaomiCrypto(key, BandLink.device(33, "测试手机", "zh"))
        link = BandLink(crypto, { frame ->
            if (dropOutbound) return@BandLink true
            note(frame)
            written.add(frame)
            band.onPhoneFrame(frame)
            true
        }, host, events)
        band.link = link
        link.start()
        link.receive(SppV2.ack(0) + SppV2.ack(1))
        host.timers.clear()
        written.clear()
    }

    private fun sendCommands(count: Int) {
        repeat(count) { link.sendCommand(Command(Command.TYPE_HEALTH, 3, health = Health(fileIds = ByteArray(7)))) }
    }

    private fun dataFrames() =
        written.filter { it.size > 3 && it[0] == 0xa5.toByte() && (it[2].toInt() and 0xf) == SppV2.TYPE_DATA }
    private fun sequenceOf(frame: ByteArray) = frame[3].toInt() and 0xff

    private fun deviceFields(bytes: ByteArray): Map<Int, Any> {
        val out = mutableMapOf<Int, Any>()
        readFields(bytes) { field, wire, reader ->
            out[field] = when (wire) {
                0 -> reader.varint()
                5 -> java.lang.Float.intBitsToFloat(reader.fixed32().toInt())
                else -> String(reader.bytes(), Charsets.UTF_8)
            }
        }
        return out
    }

    /** 失败时报出来的一串现场：手机发了什么、手环看到什么、链路报了什么。 */
    private fun scene() = "authed=${events.authenticated} failed=${events.authFailed} dead=${events.dead} " +
        "noncesOk=${band.noncesOk} 经过=" + trace.joinToString(" | ")

    @Test fun handshakeAuthenticatesWithTheRightKey() {
        start()
        assertTrue(scene(), events.authenticated)
        assertFalse(events.authFailed)
        assertTrue(band.noncesOk)
        assertEquals(0, events.dead)
        // 手机信息解得开：系统版本号 33、型号，外加上游写死的 224 和两位大写的语言代码
        val info = deviceFields(band.deviceInfo!!)
        assertEquals(33f, info[2])
        assertEquals("测试手机", info[3])
        assertEquals(224L, info[4])
        assertEquals("ZH", info[5])
    }

    @Test fun wrongKeyFailsTheHandshake() {
        start(key = XiaomiCrypto.keyBytes("0xffffffffffffffffffffffffffffffff"))
        assertTrue(scene(), events.authFailed)
        assertFalse(events.authenticated)
    }

    @Test fun authReplyCountsAsSuccessWhateverStatusItCarries() {
        // 上游不看状态码：手环肯回第二条就是通过。随机数对不上的假手环会被上一条拦下
        start(authStatus = 7)
        assertTrue(scene(), events.authenticated)
        assertFalse(events.authFailed)
    }

    @Test fun commandsTravelEncryptedBothWays() {
        start()
        link.sendCommand(Command(Command.TYPE_HEALTH, 1, health = Health(requestToday = true)))
        band.reply(Command(Command.TYPE_HEALTH, 1, health = Health(fileIds = hex("0102030405060708090a0b0c0d0e"))))
        // 手环回的清单手机解得开
        assertArrayEquals(hex("0102030405060708090a0b0c0d0e"), events.commands.single().health!!.fileIds)
        // 手机发出的命令在线上看不到明文，手环却解得开
        assertFalse(written.first().hex().contains("08081001"))
        assertEquals(Command.TYPE_HEALTH, band.commands.single().type)
        assertEquals(1L, band.commands.single().subtype)
    }

    @Test fun activityChunksAreDeliveredDecrypted() {
        start()
        val chunks = listOf(hex("0200" + "0100" + "aabb"), hex("0200" + "0200" + "cc"))
        chunks.forEach { band.activityChunk(it) }
        assertEquals(chunks.size, events.chunks.size)
        assertArrayEquals(chunks[0], events.chunks[0])
        assertArrayEquals(chunks[1], events.chunks[1])
    }

    @Test fun resendsFromThePacketTheWatchExpectsAfterANack() {
        start(acks = false)
        sendCommands(21)
        val sent = dataFrames()
        assertEquals(21, sent.size)
        written.clear()

        // 对应 Redmi Watch 6 的日志（确认 8、9，再说期待的是 17），这里序号整体加 2
        link.receive(SppV2.ack(10) + SppV2.ack(11) + nack(19))
        assertArrayEquals(sent[17], dataFrames()[0])
        assertEquals(listOf(19, 20, 21, 22), dataFrames().map { sequenceOf(it) })
        written.clear()

        // 接着确认 17、说期待 18：从 18 起重发，17 不再发
        link.receive(SppV2.ack(19) + nack(20))
        assertEquals(listOf(20, 21, 22), dataFrames().map { sequenceOf(it) })
    }

    @Test fun ignoresANackForAPacketNotPending() {
        start(acks = false)
        sendCommands(3)
        written.clear()
        link.receive(nack(5))
        assertTrue(written.isEmpty())
    }

    @Test fun resendsOnTimeoutAndDropsTheConnectionWhenNothingIsAcked() {
        start(acks = false)
        sendCommands(2)
        val sent = dataFrames()
        written.clear()

        host.fireTimers()
        assertEquals(sent.size, dataFrames().size)
        written.clear()
        host.fireTimers()
        assertEquals(sent.size, dataFrames().size)
        assertEquals(0, events.dead)
        written.clear()
        host.fireTimers()
        assertTrue(written.isEmpty())
        assertEquals(1, events.dead)
    }

    @Test fun anAckRestartsTheTimeoutCount() {
        start(acks = false)
        sendCommands(3)
        host.fireTimers()
        host.fireTimers()
        link.receive(SppV2.ack(2))
        host.fireTimers()
        host.fireTimers()
        assertEquals(0, events.dead)
    }

    @Test fun staysQuietOnceEverythingIsAcked() {
        start(acks = false)
        sendCommands(3)
        written.clear()
        link.receive(SppV2.ack(4))
        repeat(5) { host.fireTimers() }
        assertTrue(written.isEmpty())
        assertEquals(0, events.dead)
    }

    @Test fun resendsDataPacketsLostOnTheWayOut() {
        start(acks = false)
        dropOutbound = true
        sendCommands(3)
        assertTrue(dataFrames().isEmpty())
        dropOutbound = false
        // 手环什么都没收到，说它期待的下一帧是 2
        link.receive(nack(2))
        assertEquals(listOf(2, 3, 4), dataFrames().map { sequenceOf(it) })
    }

    @Test fun ignoresAnAckLostOnTheWayIn() {
        start(acks = false)
        sendCommands(3)
        val sent = dataFrames()
        written.clear()
        // 确认在路上丢了，手机这边只能等超时后重发
        host.fireTimers()
        assertArrayEquals(sent[0], dataFrames()[0])
        assertEquals(3, dataFrames().size)
    }

    @Test fun splitsCoalescedFramesAndResyncsAfterGarbage() {
        start()
        val one = SppV2.ack(5)
        val two = SppV2.ack(6)
        link.receive(hex("ffff") + one + two.copyOfRange(0, 3))
        link.receive(two.copyOfRange(3, two.size))
        link.sendCommand(Command(Command.TYPE_HEALTH, 1, health = Health(requestToday = true)))
        assertEquals(1L, band.commands.single().subtype)
        assertEquals(0, events.dead)
    }

    @Test fun versionOneBandGetsAFirstFormatNonceCommand() {
        host = FakeHost()
        events = Events()
        written.clear()
        val crypto = XiaomiCrypto(secret, BandLink.device(33, "phone", "zh"))
        link = BandLink(crypto, { frame -> written.add(frame); true }, host, events)
        link.start()
        written.clear()
        link.receive(hex("badcfe 00 80 0400 00 00 00 01 ef"))
        val packet = SppV1.decode(written.single())!!
        // 第一版封包收发都走同一条命令通道，靠数据类型区分鉴权
        assertEquals(Channel.ProtobufCommand, packet.channel)
        assertEquals(SppV1.DATA_AUTH, packet.dataType)
        assertEquals(XiaomiCrypto.CMD_NONCE, Command.parse(packet.payload).subtype)
    }
}
