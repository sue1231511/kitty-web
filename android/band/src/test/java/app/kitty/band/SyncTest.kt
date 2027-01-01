package app.kitty.band

import app.kitty.band.data.BandStore
import app.kitty.band.data.DailyRow
import app.kitty.band.data.ManualRow
import app.kitty.band.data.MinuteRate
import app.kitty.band.data.MinuteRow
import app.kitty.band.data.MinuteStage
import app.kitty.band.data.SleepRow
import app.kitty.band.data.StoredFile
import app.kitty.band.data.WorkoutRow
import app.kitty.band.data.heartRatePerMinute
import app.kitty.band.data.hexKey
import app.kitty.band.proto.Account
import app.kitty.band.proto.Battery
import app.kitty.band.proto.Command
import app.kitty.band.proto.DeviceInfo
import app.kitty.band.proto.DeviceVerify
import app.kitty.band.proto.Health
import app.kitty.band.proto.RealTimeStats
import app.kitty.band.proto.SystemMsg
import app.kitty.band.proto.XiaomiCrypto
import app.kitty.band.spp.BandLink
import app.kitty.band.spp.SppV1
import app.kitty.band.spp.SppV2
import app.kitty.band.sync.BandListener
import app.kitty.band.sync.BandSession
import app.kitty.band.sync.SyncResult
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Date
import java.util.zip.CRC32

/** 内存里的存储，给同步状态机做测试用。 */
internal class MemoryBandStore : BandStore {
    private val meta = HashMap<String, String>()
    val daily = LinkedHashMap<Long, DailyRow>()
    val sleeps = LinkedHashMap<Long, SleepRow>()
    val stages = ArrayList<MinuteStage>()
    val heart = ArrayList<Pair<Long, MinuteRate>>()
    val breath = ArrayList<Pair<Long, MinuteRate>>()
    val manual = LinkedHashMap<Long, ManualRow>()
    val workouts = LinkedHashMap<Long, WorkoutRow>()
    val minutes = LinkedHashMap<Long, MinuteRow>()

    /** 和 SQLite 一样按编号覆盖最后一次回确认的结果。 */
    val synced = LinkedHashMap<String, StoredFile>()

    override fun meta(key: String): String? = meta[key]

    override fun setMeta(key: String, value: String?) {
        if (value == null) meta.remove(key) else meta[key] = value
    }

    override fun apply(file: StoredFile) {
        synced[file.fileId.hexKey()] = file
        for (sample in file.daily) {
            daily[sample.timestamp] = DailyRow(
                sample.timestamp, sample.timezone, sample.steps, sample.activeCalories, sample.calories, sample.hrResting,
                sample.hrAvg, sample.hrMin, sample.hrMax, sample.standing, sample.spo2Avg, sample.spo2Min, sample.spo2Max,
                sample.stressAvg, sample.stressMax, sample.stressMin, sample.recoveryHours, sample.trainingLoadDay,
                sample.trainingLoadWeek, sample.trainingLoadLevel, sample.vitalityIncreaseLight,
                sample.vitalityIncreaseModerate, sample.vitalityIncreaseHigh, sample.vitalityCurrent,
            )
        }
        for (sample in file.sleeps) {
            val old = sleeps[sample.timestamp]
            if (old == null || old.wakeup <= sample.wakeupTime) {
                sleeps[sample.timestamp] = SleepRow(
                    sample.timestamp, sample.wakeupTime, sample.totalDuration, sample.deepSleepDuration,
                    sample.lightSleepDuration, sample.remSleepDuration, sample.awakeDuration, sample.intoBedTime,
                    unfinished = sample.isAwake,
                )
            }
        }
        for ((_, stage) in file.stages) {
            stages.removeAll { it.ts == stage.timestamp }
            stages.add(MinuteStage(stage.timestamp, stage.stage))
        }
        for ((sleep, rates) in file.heartRate) rates.forEach { heart.add(sleep to it) }
        for (rate in file.breathing) breath.add(rate)
        for (sample in file.manual) manual[sample.timestamp] = ManualRow(sample.timestamp, sample.type, sample.value)
        for (summary in file.workouts) {
            val start = summary.startTime.time
            workouts[start] = WorkoutRow(start, summary.endTime.time, summary.activityKind, summary.summaryData ?: "{}")
        }
        for (row in file.minutes) minutes[row.ts] = row
    }

    override fun daily(from: Long, to: Long) = daily.values.filter { it.ts >= from && it.ts < to }.sortedBy { it.ts }

    override fun sleeps(from: Long, to: Long) = sleeps.values.filter {
        val end = if (it.unfinished && it.wakeup == 0L) it.ts else it.wakeup
        it.ts < to && end >= from
    }.sortedBy { it.ts }

    override fun stages(sleepTs: Long) = stages.sortedBy { it.ts }

    override fun heartRate(sleepTs: Long) = heart.filter { it.first == sleepTs }.map { it.second }

    override fun breathing(sleepTs: Long) = breath.filter { it.first == sleepTs }.map { it.second }

    override fun manual(from: Long, to: Long) = manual.values.filter { it.ts >= from && it.ts < to }.sortedBy { it.ts }

    override fun workouts(from: Long, to: Long) = workouts.values.filter { it.ts >= from && it.ts < to }.sortedBy { it.ts }

    override fun minutes(from: Long, to: Long) = minutes.values.filter { it.ts >= from && it.ts < to }.sortedBy { it.ts }

    override fun wipe() {
        meta.clear()
        daily.clear(); sleeps.clear(); stages.clear(); heart.clear(); breath.clear(); manual.clear(); workouts.clear()
        minutes.clear(); synced.clear()
    }
}

/** 把状态机报上来的事情记下来。 */
private class Recorder : BandListener {
    var authenticated = false
    var authFailed = false
    var dead = 0
    val battery = ArrayList<Int>()
    val info = ArrayList<String>()
    var passiveUpdates = 0
    override fun onPassiveUpdate() { passiveUpdates++ }
    val progress = ArrayList<String>()
    val results = ArrayList<SyncResult>()

    override fun onAuthenticated() { authenticated = true }
    override fun onAuthFailed() { authFailed = true }
    override fun onDead() { dead++ }
    override fun onBattery(level: Int) { battery.add(level) }
    override fun onDeviceInfo(firmware: String, model: String, serial: String) { info.add("$firmware $model $serial") }
    override fun onSyncProgress(done: Int, total: Int) { progress.add("$done/$total") }
    override fun onSyncFinished(result: SyncResult) { results.add(result) }
}

/**
 * 带数据的假手环：会握手，会报电量和固件，会给清单，会把文件分块发过来，收到回确认就把那份文件删掉。
 * 密钥、随机数、清单和文件内容全是这里现编的，不碰蓝牙。
 */
private class BandWithData(private val secret: ByteArray) {
    lateinit var link: BandLink

    /** 手环上还留着的文件：文件编号的十六进制到整个文件的字节。回确认一个删一个。 */
    val files = LinkedHashMap<String, ByteArray>()

    /** 两份清单：文件编号各一个列表。手环只把还没被回确认的列在清单里。 */
    val today = ArrayList<ByteArray>()
    val past = ArrayList<ByteArray>()

    /** 回确认的记录，按先后：文件编号的十六进制。 */
    val acked = ArrayList<String>()

    /** 请求了也不发的文件。 */
    val silent = HashSet<String>()

    /** 发出去之前把内容弄坏，校验就不对了。 */
    val corrupt = HashSet<String>()

    /** 收到取文件的请求时，不等回答先把这几个文件各推一遍（手环没等我们要就往外送文件的情形）。 */
    val pushFirst = ArrayList<ByteArray>()

    var battery = 80L
    var firmware = "1.2.3.4"
    var model = "M2345B1"
    var heartRate = 72L
    var acks = true

    /** 手环收到并照办的命令，按先后。握手的那两条不算。 */
    val commands = ArrayList<Command>()

    private var outgoing = 240
    private var handshaken = false
    private var phoneNonce = ByteArray(0)
    private var watchNonce = ByteArray(0)
    private var sendKey = ByteArray(16)
    private var receiveKey = ByteArray(16)
    private var phoneSendNonce = ByteArray(4)

    /** 手环发出的命令一律走加密的命令通道；握手那两条是明文。 */
    private fun send(command: Command, plain: Boolean = false) {
        val payload = if (plain) {
            byteArrayOf(SppV2.CH_PROTOBUF.toByte(), SppV2.OP_PLAINTEXT.toByte()) + command.encode()
        } else {
            byteArrayOf(SppV2.CH_PROTOBUF.toByte(), SppV2.OP_ENCRYPTED.toByte()) + ctr(sendKey, command.encode())
        }
        link.receive(SppV2.encodeFrame(SppV2.TYPE_DATA, outgoing++ and 0xff, payload))
    }

    fun onPhoneFrame(frame: ByteArray) {
        if (frame.contentEquals(SppV1.versionRequest())) {
            link.receive(hex("badcfe 00 80 0400 00 00 00 02 ef"))
            return
        }
        if (!frame.copyOfRange(0, 2).contentEquals(SppV2.PREAMBLE)) return
        when (frame[2].toInt() and 0xf) {
            SppV2.TYPE_SESSION_CONFIG -> link.receive(SppV2.encodeFrame(SppV2.TYPE_SESSION_CONFIG, 0, SppV2.sessionConfig(2)))
            SppV2.TYPE_DATA -> receive(frame[3].toInt() and 0xff, frame.copyOfRange(8, frame.size))
        }
    }

    private fun receive(sequence: Int, payload: ByteArray) {
        val isPlain = payload[1].toInt() == SppV2.OP_PLAINTEXT
        val body = if (isPlain) payload.copyOfRange(2, payload.size) else ctr(receiveKey, payload.copyOfRange(2, payload.size))
        val command = Command.parse(body)
        // 通过之前收到的鉴权命令都是握手
        if (!handshaken && isPlain && command.type == Command.TYPE_AUTH) {
            handshake(command)
            return
        }
        commands.add(command)
        if (acks) link.receive(SppV2.ack(sequence))
        answer(command)
    }

    private fun handshake(command: Command) {
        if (command.subtype == XiaomiCrypto.CMD_NONCE) {
            phoneNonce = command.auth!!.appVerify!!.nonce
            watchNonce = ByteArray(16) { (it * 7 + 3).toByte() }
            val step2 = XiaomiCrypto.computeAuthStep3Hmac(secret, phoneNonce, watchNonce)
            sendKey = step2.copyOfRange(0, 16)
            receiveKey = step2.copyOfRange(16, 32)
            phoneSendNonce = step2.copyOfRange(36, 40)
            val hmac = XiaomiCrypto.hmacSHA256(sendKey, watchNonce + phoneNonce)
            send(Command(Command.TYPE_AUTH, XiaomiCrypto.CMD_NONCE, auth = Account(deviceVerify = DeviceVerify(watchNonce, hmac))), plain = true)
            return
        }
        // 第二条鉴权命令：手环肯回就算通过
        handshaken = true
        send(Command(Command.TYPE_AUTH, XiaomiCrypto.CMD_AUTH, auth = Account(status = 1)), plain = true)
    }

    private fun answer(command: Command) {
        val subtype = command.subtype
        when {
            command.type == Command.TYPE_SYSTEM && subtype == BandSession.SUBTYPE_BATTERY ->
                send(Command(Command.TYPE_SYSTEM, subtype, system = SystemMsg(battery = Battery(battery))))
            command.type == Command.TYPE_SYSTEM && subtype == BandSession.SUBTYPE_DEVICE_INFO ->
                send(Command(Command.TYPE_SYSTEM, subtype, system = SystemMsg(deviceInfo = DeviceInfo("SN123", firmware, model))))
            command.type == Command.TYPE_HEALTH && subtype == BandSession.SUBTYPE_FETCH_TODAY ->
                send(Command(Command.TYPE_HEALTH, subtype, health = Health(fileIds = today.flatMap { it.asList() }.toByteArray())))
            command.type == Command.TYPE_HEALTH && subtype == BandSession.SUBTYPE_FETCH_PAST ->
                send(Command(Command.TYPE_HEALTH, subtype, health = Health(fileIds = past.flatMap { it.asList() }.toByteArray())))
            command.type == Command.TYPE_HEALTH && subtype == BandSession.SUBTYPE_FETCH_REQUEST -> {
                pushFirst.forEach { id -> files[id.hexKey()]?.let { transmit(it) } }
                sendFile(command.health!!.fileIds!!)
            }
            command.type == Command.TYPE_HEALTH && subtype == BandSession.SUBTYPE_FETCH_ACK -> {
                // 和真手环一样：回确认哪个文件，就把它从手环上删掉，清单里也不再有它
                val key = command.health!!.ackFileIds!!.hexKey()
                acked.add(key)
                today.removeAll { it.hexKey() == key }
                past.removeAll { it.hexKey() == key }
                files.remove(key)
            }
            command.type == Command.TYPE_HEALTH && subtype == BandSession.SUBTYPE_REALTIME_START ->
                send(Command(Command.TYPE_HEALTH, BandSession.SUBTYPE_REALTIME_EVENT, health = Health(realtime = RealTimeStats(heartRate = heartRate))))
        }
    }

    /** 把请求的那个文件按 20 字节一块发过去，每块开头是“总块数、当前块号”。 */
    private fun sendFile(id: ByteArray) {
        val key = id.hexKey()
        if (key in silent) return
        var data = files[key] ?: return
        if (key in corrupt) data = data.copyOf().also { it[12] = (it[12] + 1).toByte() }
        transmit(data)
    }

    private fun transmit(data: ByteArray) {
        val pieces = data.asList().chunked(20)
        pieces.forEachIndexed { index, piece ->
            val chunk = ByteBuffer.allocate(4 + piece.size).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(pieces.size.toShort()).putShort((index + 1).toShort()).apply { piece.forEach { put(it) } }.array()
            link.receive(
                SppV2.encodeFrame(
                    SppV2.TYPE_DATA, outgoing++ and 0xff,
                    byteArrayOf(SppV2.CH_ACTIVITY.toByte(), SppV2.OP_ENCRYPTED.toByte()) + ctr(sendKey, chunk),
                ),
            )
        }
    }
}

/**
 * 从点同步到数据入库走一遍，流程照上游 XiaomiActivityFileFetcher：
 * 清单里的文件全取，每取回一个就回确认（手环随即删掉那份），收到的文件不核对是不是请求的那个。
 * 假线程出口是同步执行的，所以每一步之后状态都是确定的。
 */
class SyncTest {
    private val secret = XiaomiCrypto.keyBytes("0x00112233445566778899aabbccddeeff")
    private val host = FakeHost()
    private val recorder = Recorder()
    private val store = MemoryBandStore()
    private val band = BandWithData(secret)
    private lateinit var link: BandLink
    private lateinit var session: BandSession
    private var clock = NOW

    /** 建好链路和状态机并走完握手。 */
    private fun start(key: ByteArray = secret) {
        val crypto = XiaomiCrypto(key, BandLink.device(33, "测试手机", "zh"))
        val relay = object : BandLink.Listener {
            override fun onAuthenticated() = session.onAuthenticated()
            override fun onAuthFailed() = session.onAuthFailed()
            override fun onDead() = session.onDead()
            override fun onCommand(command: Command) = session.onCommand(command)
            override fun onActivityChunk(chunk: ByteArray) = session.onActivityChunk(chunk)
        }
        link = BandLink(crypto, { frame -> band.onPhoneFrame(frame); true }, host, relay)
        session = BandSession(store, link, host, recorder) { clock }
        band.link = link
        link.start()
        link.receive(SppV2.ack(0) + SppV2.ack(1))
        host.timers.clear()
        band.commands.clear()
    }

    private fun crc(data: ByteArray): ByteArray {
        val value = CRC32().apply { update(data) }.value.toInt()
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    }

    private fun withChecksum(data: ByteArray) = data + crc(data)

    private fun id(file: ByteArray) = file.copyOf(7)

    /** 改过的文件重新算校验。 */
    private fun reChecksum(file: ByteArray) = withChecksum(file.copyOf(file.size - 4))

    /** 第 5 版的每日汇总：文件编号、填充、4 字节有效位图（全有效）、57 字节内容、校验。 */
    private fun dailyFile(ts: Long, steps: Int, version: Int = 5): ByteArray {
        val prefix = XiaomiActivityFileId(Date(ts), 4, 0, 0, 1, version).toBytes() + byteArrayOf(0) + ByteArray(4) { 0xff.toByte() }
        val body = ByteBuffer.allocate(57).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(steps); putShort(250); put(0)
            put(60); put(180.toByte()); putInt(1_700_001_000); put(55); putInt(1_700_002_000)
            put(80); put(40); put(90); put(10)
            put(byteArrayOf(1, 1, 1))
            putShort(2200); putShort(480); put(0)
            put(99); putInt(1_700_003_000); put(92); putInt(1_700_004_000); put(95)
            putShort(130); putShort(700); put(2); put(5); put(25); put(40); putShort(280)
            put(3); put(30); putShort(7); putShort(65)
        }.array()
        assertEquals(57, body.size)
        return withChecksum(prefix + body)
    }

    /** 第 2 版的手动测量：文件编号、填充、若干条“时间（秒）、类型字节、数值”、校验。 */
    private fun manualFile(ts: Long, type: Int, value: Int): ByteArray {
        val prefix = XiaomiActivityFileId(Date(ts), 4, 0, 0x06, 0, 2).toBytes() + byteArrayOf(0)
        val body = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).putInt((ts / 1000).toInt()).put(type.toByte()).put(value.toByte()).array()
        return withChecksum(prefix + body)
    }

    /** 只有文件编号、填充和校验的空文件，一共 12 字节：内容被别的 App 取走的文件，手环会这样给。 */
    private fun emptyFile(ts: Long): ByteArray =
        withChecksum(XiaomiActivityFileId(Date(ts), 4, 0, 0x06, 0, 2).toBytes() + byteArrayOf(0))

    /**
     * 每分钟的当日明细，第 4 版，照上游解析器读的顺序拼：文件编号、填充、6 字节的文件头、一条样本、校验。
     * 文件头每个半字节说一组数据在不在、里面哪几项有效（8 = 这一组有，4 = 第一项有，2 = 第二项有，1 = 第三项有）；
     * 这里十一组全写上，各项的值由参数给。
     */
    private fun minuteFile(ts: Long, steps: Int = 120, heartRate: Int = 72, spo2: Int = 98, stress: Int = 42): ByteArray {
        val prefix = XiaomiActivityFileId(Date(ts), 4, 0, 0, 0, 4).toBytes() + byteArrayOf(0)
        val header = byteArrayOf(0xbe.toByte(), 0xcc.toByte(), 0xcc.toByte(), 0xcc.toByte(), 0xcc.toByte(), 0xc0.toByte())
        val body = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(steps.toShort())   // 步数 14 位，最高那一位是“后面多一个字节”的标记，这里是 0
            put(5)                      // 活动消耗
            put(0)                      // 上游也没弄清的一组
            putShort(85)                // 距离，单位是 100 厘米
            put(heartRate.toByte())
            put(3)                      // 能量
            putShort(0)                 // 上游也没弄清的一组
            put(spo2.toByte())
            put(stress.toByte())
            putShort(0)                 // 光照
            putShort(0)                 // 身体动量
        }.array()
        return withChecksum(prefix + header + body)
    }

    /** 没有搬解析器的那种文件（比如 GPS 轨迹）：内容随便，反正不解。 */
    private fun unparsedFile(ts: Long): ByteArray =
        withChecksum(XiaomiActivityFileId(Date(ts), 4, 0, 0, 2, 1).toBytes() + byteArrayOf(0) + ByteArray(10))

    /** 第 2 版的睡眠分期，照上游解析器读的顺序拼。 */
    private fun sleepFile(bed: Long, wake: Long): ByteArray {
        val prefix = XiaomiActivityFileId(Date(bed * 1000L), 0, 0, 0x03, 0, 2).toBytes() + byteArrayOf(0)
        val body = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(ByteArray(7))
            putShort(420); putInt(bed.toInt()); putInt(wake.toInt()); put(ByteArray(3))
            putShort(110); putShort(200); putShort(90); putShort(20); put(0)
            putInt(bed.toInt()); put(3)
            putInt((bed + 1500).toInt()); put(2)
        }
        return withChecksum(prefix + body.array().copyOf(body.position()))
    }

    private fun offered(type: String, file: ByteArray) {
        (if (type == "today") band.today else band.past).add(id(file))
        band.files[id(file).hexKey()] = file
    }

    /** 手环收到的命令，写成“类型/子命令”，按先后。 */
    private fun script() = band.commands.map { "${it.type}/${it.subtype}" }

    private fun requests() = script().count { it == "8/3" }
    private fun acks() = script().count { it == "8/5" }

    /** 手环的清单里还留着这个文件（字节数组按内容比，不能直接 contains）。 */
    private fun stillListed(type: String, file: ByteArray) =
        (if (type == "today") band.today else band.past).any { it.contentEquals(id(file)) }

    private fun chunk(total: Int, number: Int, body: ByteArray): ByteArray = ByteBuffer.allocate(4 + body.size)
        .order(ByteOrder.LITTLE_ENDIAN).putShort(total.toShort()).putShort(number.toShort()).apply { put(body) }.array()

    @Test
    fun diagnosticsTraceBothListsAndActualWritesWithoutSamples() {
        val events = mutableListOf<String>()
        org.slf4j.LoggerFactory.setSink { _, tag, message -> if (tag == BandTrace.TAG) events.add(message) }
        try {
            val minute = minuteFile(NOW, steps = 13579)
            val sleep = sleepFile(NOW / 1000 - 8 * 3600, NOW / 1000)
            val late = dailyFile(NOW + 60000, 23456)
            offered("today", minute); offered("past", sleep); offered("past", late)
            val quiet = id(late).hexKey()
            band.silent.add(quiet)
            start(); session.sync(); host.fireTimers()
            val m = id(minute).hexKey()
            val s = id(sleep).hexKey()
            assertTrue(events.any { it.contains("ITEM list=today index=1 id=$m") })
            assertTrue(events.any { it.contains("ITEM list=past index=1 id=$s") && it.contains("subtype=3") })
            for (key in listOf(m, s)) {
                assertTrue(events.any { it.contains("WRITE action=REQUEST id=$key status=ok") })
                assertTrue(events.any { it.contains("CRC id=$key result=ok") })
                assertTrue(events.any { it.contains("WRITE action=ACK id=$key status=ok") })
                assertTrue(events.any { it.contains("STORE id=$key parsed=true result=ok") })
            }
            assertTrue(events.any { it.contains("TIMEOUT id=$quiet") })
            assertFalse(events.any { it.contains("ACK id=$quiet") || it.contains("13579") })
            assertEquals(listOf(SyncResult(2, 0, 1)), recorder.results)
            band.silent.add(quiet); session.sync(); session.onDead()
            assertTrue(events.any { it.contains("INTERRUPTED reason=link_dead waiting=$quiet") })
        } finally { org.slf4j.LoggerFactory.setSink(null) }
    }

    @Test
    fun everyFileInTheListsIsFetchedOnceAckedAndStored() {
        val day = dailyFile(NOW, 5300)
        val spo2 = manualFile(NOW + 3_600_000, 0x12, 97)
        val sleep = sleepFile(NOW / 1000 - 8 * 3600, NOW / 1000)
        offered("today", day)
        offered("past", spo2)
        offered("past", sleep)
        start()

        session.sync()

        assertEquals(listOf(SyncResult(3, 0, 0)), recorder.results)
        // 顺序和上游一样：要今天的清单在请求任何文件之前；要过去的清单在第二个请求之前——今天的先取，过去的不抢。
        // 每取回一个文件就回一次确认。（假线程是排队的，命令的先后会交错，所以只断言这几个先后关系）
        val script = script()
        val firstRequest = script.indexOf("8/3")
        val secondRequest = firstRequest + 1 + script.drop(firstRequest + 1).indexOf("8/3")
        assertTrue(script.indexOf("8/1") < firstRequest)
        assertTrue(script.indexOf("8/2") < secondRequest)
        assertEquals(3, requests())
        assertEquals(3, acks())
        assertEquals(listOf(id(day), id(spo2), id(sleep)).map { it.hexKey() }.toSet(), band.acked.toSet())
        assertEquals(3, band.acked.size)
        // 回过确认的文件，手环上就没了
        assertTrue(band.today.isEmpty())
        assertTrue(band.past.isEmpty())
        assertTrue(band.files.isEmpty())

        assertEquals(5300, store.daily[NOW]!!.steps)
        assertEquals(700, store.daily[NOW]!!.trainingLoadWeek)
        // 心率几个值各在自己该在的位置上，没有被保留字节挤歪
        assertEquals(60, store.daily[NOW]!!.hrResting)
        assertEquals(180, store.daily[NOW]!!.hrMax)
        assertEquals(55, store.daily[NOW]!!.hrMin)
        assertEquals(80, store.daily[NOW]!!.hrAvg)
        assertEquals(99, store.daily[NOW]!!.spo2Max)
        assertEquals(92, store.daily[NOW]!!.spo2Min)
        assertEquals(95, store.daily[NOW]!!.spo2Avg)
        assertEquals(40, store.daily[NOW]!!.stressAvg)
        assertEquals(listOf(ManualRow(NOW + 3_600_000, 0x12, 97)), store.manual(0, Long.MAX_VALUE))
        assertEquals(420, store.sleeps(0, Long.MAX_VALUE).single().totalMinutes)
        assertEquals(listOf(3, 2), store.stages(0).map { it.stage })

        assertEquals("3/3", recorder.progress.last())
        assertEquals(clock.toString(), store.meta(BandStore.META_SYNCED_AT))
        assertEquals("3", store.meta(BandStore.META_SYNCED_FILES))
        assertEquals("0", store.meta(BandStore.META_FAILED_FILES))
        assertEquals(band.acked.toSet(), store.synced.keys)
        assertTrue(store.synced.values.all { it.parsed && it.syncedAt == clock })
    }

    @Test
    fun aSecondSyncHasNothingLeftToFetchBecauseTheBandDeletedWhatWasAcked() {
        offered("today", dailyFile(NOW, 100))
        offered("past", manualFile(NOW - DAY, 0x11, 60))
        start()
        session.sync()
        clock += 60_000
        session.sync()

        assertEquals(2, recorder.results.size)
        assertEquals(SyncResult(0, 0, 0), recorder.results[1])
        assertEquals(clock.toString(), store.meta(BandStore.META_SYNCED_AT))
        assertEquals("2", store.meta(BandStore.META_SYNCED_FILES))
        assertEquals(2, store.synced.size)
        assertTrue(store.synced.values.all { it.syncedAt == NOW })
        assertEquals(2, requests())
        assertEquals(2, acks())

        // 手环上又多了一分钟的记录：下次同步就取它，别的不再来一遍
        offered("today", dailyFile(NOW + 3_600_000, 200))
        session.sync()
        assertEquals(SyncResult(1, 0, 0), recorder.results[2])
        assertEquals("1", store.meta(BandStore.META_SYNCED_FILES))
        assertEquals(3, store.synced.size)
        assertEquals(3, requests())
        assertEquals(3, acks())
    }

    @Test
    fun aPreviouslyAckedIdIsFetchedAgainAndReplacesItsLedgerRow() {
        val first = dailyFile(NOW, 100)
        offered("today", first)
        start()
        session.sync()

        clock += 60_000
        offered("today", dailyFile(NOW, 250))
        session.sync()

        assertEquals(2, requests())
        assertEquals(listOf(id(first).hexKey(), id(first).hexKey()), band.acked)
        assertEquals(250, store.daily[NOW]!!.steps)
        assertEquals(clock, store.synced.values.single().syncedAt)
        assertEquals("1", store.meta(BandStore.META_SYNCED_FILES))
    }

    @Test
    fun minuteTickSkipsAnUnfinishedSyncAndResumesOnTheNextTick() {
        assertEquals(60_000L, BandPolicy.SYNC_INTERVAL_MILLIS)
        val slow = dailyFile(NOW, 100)
        offered("today", slow)
        band.silent.add(id(slow).hexKey())
        start()
        session.sync()
        val first = script()
        assertEquals(1, requests())
        clock += BandPolicy.SYNC_INTERVAL_MILLIS
        session.sync()
        assertEquals(first, script())
        assertTrue(recorder.results.isEmpty())
        host.fireTimers()
        band.silent.clear()
        clock += BandPolicy.SYNC_INTERVAL_MILLIS
        session.sync()
        assertEquals(2, requests())
        assertEquals(listOf(SyncResult(0, 0, 1), SyncResult(1, 0, 0)), recorder.results)
    }

    @Test
    fun thePastListArrivingWhileTodaysFileIsStillWaitedForDoesNotJumpTheQueue() {
        val day = dailyFile(NOW, 100)
        val slow = manualFile(NOW + 1000, 0x11, 60)
        val later = manualFile(NOW - DAY, 0x12, 96)
        offered("today", day)
        offered("today", slow)
        offered("past", later)
        band.silent.add(id(slow).hexKey())
        start()

        session.sync()
        // 今天的两个请求过了，过去的清单也到了、里面的文件排上了队，但还没轮到它
        assertEquals(2, requests())
        assertTrue(recorder.results.isEmpty())

        clock += 5_000
        host.fireTimers()

        // 今天的汇总和过去的那份都取到了，今天没送到的那份超时跳过
        assertEquals(listOf(SyncResult(2, 0, 1)), recorder.results)
        assertEquals(3, requests())
        // 没送到的不回确认：它还在手环上，下次清单里还有它
        assertTrue(stillListed("today", slow))
        assertEquals(2, acks())
        assertEquals(band.acked.toSet(), store.synced.keys)
        assertEquals("2", store.meta(BandStore.META_SYNCED_FILES))
        assertEquals("1", store.meta(BandStore.META_FAILED_FILES))

        band.silent.clear()
        session.sync()
        assertEquals(SyncResult(1, 0, 0), recorder.results.last())
        assertTrue(store.synced.getValue(id(slow).hexKey()).parsed)
        assertEquals("0", store.meta(BandStore.META_FAILED_FILES))
    }

    @Test
    fun minuteFilesAreFetchedAckedAndStoredToo() {
        val day = dailyFile(NOW, 100)
        val minute = minuteFile(NOW + 60_000)
        offered("today", day)
        offered("today", minute)
        start()

        session.sync()

        // 清单里有什么就取什么。每分钟明细和别的文件一样：取回、回确认（手环随即删掉）、解开入库
        assertEquals(listOf(SyncResult(2, 0, 0)), recorder.results)
        assertEquals(2, requests())
        assertEquals(2, acks())
        assertTrue(band.today.isEmpty())
        assertEquals(100, store.daily[NOW]!!.steps)
        assertEquals(
            listOf(
                MinuteRow(
                    NOW + 60_000, steps = 120, distanceCm = 8500, activeCalories = 5,
                    heartRate = 72, energy = 3, spo2 = 98, stress = 42,
                ),
            ),
            store.minutes(0, Long.MAX_VALUE),
        )
    }

    @Test
    fun everyFileInTheListIsRequestedEvenTheOnesWeDoNotParse() {
        val day = dailyFile(NOW, 100)
        val gps = unparsedFile(NOW + 60_000)
        offered("today", day)
        offered("today", gps)
        start()

        session.sync()

        // 没有搬解析器的种类也请求、也回确认，只记账、不存样本、不算失败。
        assertEquals(listOf(SyncResult(1, 0, 0)), recorder.results)
        assertEquals(2, requests())
        assertEquals(2, acks())
        assertTrue(band.today.isEmpty())
        assertEquals(100, store.daily[NOW]!!.steps)
        assertEquals(band.acked.toSet(), store.synced.keys)
        assertFalse(store.synced.getValue(id(gps).hexKey()).parsed)
        assertEquals("1", store.meta(BandStore.META_SYNCED_FILES))
        assertEquals("0", store.meta(BandStore.META_FAILED_FILES))
    }

    @Test
    fun aFileThatDoesNotParseIsStillAckedLikeUpstream() {
        val day = dailyFile(NOW, 100, version = 99)
        offered("today", day)
        start()

        session.sync()

        // 上游是先回确认再解析（它自己也注了 TODO is this too early?）。这种文件手环上也删了
        assertEquals(listOf(SyncResult(0, 1, 0)), recorder.results)
        assertEquals(1, acks())
        assertTrue(store.daily(0, Long.MAX_VALUE).isEmpty())
        assertTrue(band.today.isEmpty())
        assertFalse(store.synced.getValue(id(day).hexKey()).parsed)
        session.sync()
        assertEquals(SyncResult(0, 0, 0), recorder.results.last())
        assertEquals("0", store.meta(BandStore.META_SYNCED_FILES))
        assertEquals("1", store.meta(BandStore.META_FAILED_FILES))
    }

    @Test
    fun aShortEmptyFileIsDroppedWithoutBeingAckedAndIsNotAFailure() {
        val day = dailyFile(NOW, 100)
        val empty = emptyFile(NOW - DAY)
        offered("today", day)
        offered("past", empty)
        start()

        session.sync()

        assertEquals(listOf(SyncResult(1, 0, 0)), recorder.results)
        assertEquals(1, acks())
        // 上游对太短的文件不回确认，它就一直留在手环上；每次同步都会再要一次，但不算失败
        assertTrue(stillListed("past", empty))
        assertEquals(2, requests())
        assertEquals(setOf(id(day).hexKey()), store.synced.keys)
        session.sync()
        assertEquals(SyncResult(0, 0, 0), recorder.results.last())
        assertEquals("1", store.meta(BandStore.META_SYNCED_FILES))
    }

    @Test
    fun aCorruptedFileIsNotAckedAndCountsAsFailed() {
        val day = dailyFile(NOW, 100)
        val broken = manualFile(NOW + 1000, 0x11, 60)
        offered("today", day)
        offered("today", broken)
        band.corrupt.add(id(broken).hexKey())
        start()

        session.sync()

        assertEquals(listOf(SyncResult(1, 1, 0)), recorder.results)
        assertEquals(1, acks())
        assertTrue(stillListed("today", broken))
        assertTrue(store.manual(0, Long.MAX_VALUE).isEmpty())
        assertEquals(setOf(id(day).hexKey()), store.synced.keys)
        assertEquals("1", store.meta(BandStore.META_FAILED_FILES))
    }

    @Test
    fun aFileThatKeepsGrowingPastTheLimitIsCutOff() {
        val day = dailyFile(NOW, 100)
        offered("today", day)
        start()
        session.sync()

        // 手环一直发“后面还有”的块，总块数永远对不上：拼到上限就不拼了（上游没有上限）
        val endless = manualFile(NOW + 1000, 0x11, 60)
        offered("past", endless)
        band.silent.add(id(endless).hexKey())
        session.sync()
        assertEquals(1, recorder.results.size)
        val piece = ByteArray(64 * 1024)
        repeat(BandSession.MAX_FILE_BYTES / piece.size + 2) { session.onActivityChunk(chunk(0xffff, it + 1, piece)) }

        // 这是第二次同步的结果：计数每次同步从头算，今天的汇总在上一次同步里已经取过了
        assertEquals(SyncResult(0, 1, 0), recorder.results.last())
        assertEquals(1, acks())
        assertTrue(stillListed("past", endless))
        assertEquals(setOf(id(day).hexKey()), store.synced.keys)
    }

    @Test
    fun whatTheBandSendsWithoutBeingAskedIsAckedAndParsedLikeUpstream() {
        val summary = dailyFile(NOW - 14 * 3_600_000L, 100)
        val bed = NOW / 1000 - 11 * 3600
        val sleep = sleepFile(bed, bed + 7 * 3600)
        val minute = minuteFile(NOW + 60_000)
        offered("past", summary)
        offered("past", sleep)
        // 手环对每次取文件的请求都先推一条今天的明细，再发请求的那个文件
        band.files[id(minute).hexKey()] = minute
        band.pushFirst.add(id(minute))
        start()

        session.sync()

        // 照上游，收到的文件不核对是不是刚才请求的那个：推来的明细照样回确认、照样解开入库，在等的那个到了也照样处理，谁都不丢。
        // 上报“同步结束”发生在汇总到达之前（那时队列已经空了），汇总随后到了照样入库
        assertEquals(listOf(SyncResult(2, 0, 0)), recorder.results)
        assertEquals(1, store.sleeps(0, Long.MAX_VALUE).size)
        assertEquals(100, store.daily[NOW - 14 * 3_600_000L]!!.steps)
        assertEquals(listOf(NOW + 60_000), store.minutes(0, Long.MAX_VALUE).map { it.ts })
        assertEquals(72, store.minutes(0, Long.MAX_VALUE).single().heartRate)
        assertEquals(3, acks())
        assertTrue(band.files.isEmpty())
        assertEquals(band.acked.toSet(), store.synced.keys)
        assertEquals("3", store.meta(BandStore.META_SYNCED_FILES))
    }

    @Test
    fun passivePushIsRecordedWithoutReportingASyncAndSurvivesAnEmptySync() {
        start()
        val minute = minuteFile(NOW - DAY)
        session.onActivityChunk(chunk(1, 1, minute))

        assertEquals(0, requests())
        assertEquals(listOf(id(minute).hexKey()), band.acked)
        assertEquals(1, recorder.passiveUpdates)
        assertTrue(recorder.progress.isEmpty())
        assertTrue(recorder.results.isEmpty())
        assertNull(store.meta(BandStore.META_SYNCED_AT))
        assertEquals(NOW, store.synced.getValue(id(minute).hexKey()).syncedAt)
        assertEquals("1", store.meta(BandStore.META_SYNCED_FILES))

        clock += 60_000
        session.sync()
        assertEquals(listOf(SyncResult(0, 0, 0)), recorder.results)
        assertEquals(clock.toString(), store.meta(BandStore.META_SYNCED_AT))
        assertEquals("1", store.meta(BandStore.META_SYNCED_FILES))
        assertEquals(1, store.synced.size)
    }

    @Test
    fun blankSlotsAndRepeatedEntriesInTheListsAreHandledLikeUpstream() {
        val day = dailyFile(NOW, 100)
        offered("today", day)
        // 清单里有空位，同一个文件还列了两遍
        band.today.add(ByteArray(7))
        band.today.add(id(day))
        start()

        session.sync()

        assertEquals(listOf(SyncResult(1, 0, 0)), recorder.results)
        assertEquals(1, requests())
        assertEquals(1, acks())
        // 回确认把清单里那两份一样的都去掉了，空位不是文件，原样留着
        assertEquals(1, band.today.size)
    }

    @Test
    fun aListThatIsNotAMultipleOfSevenIsDroppedWithoutLeavingTheSyncHanging() {
        offered("today", dailyFile(NOW, 100))
        start()
        // 手环回了一份坏掉的清单：照上游直接丢掉，这次同步等于没发生
        band.today.add(ByteArray(5))

        session.sync()

        assertTrue(recorder.results.isEmpty())
        assertEquals(0, requests())

        // 下次点同步照常有反应
        band.today.removeAt(band.today.size - 1)
        session.sync()
        assertEquals(listOf(SyncResult(1, 0, 0)), recorder.results)
        assertEquals(1, requests())
    }

    @Test
    fun nothingHappensBeforeTheHandshakePasses() {
        offered("today", dailyFile(NOW, 100))
        start(key = XiaomiCrypto.keyBytes("0xffffffffffffffffffffffffffffffff"))

        assertTrue(recorder.authFailed)
        session.sync()

        assertTrue(script().isEmpty())
        assertTrue(recorder.results.isEmpty())
    }

    @Test
    fun stoppingHalfWayReportsWhatWasDone() {
        val day = dailyFile(NOW, 100)
        val slow = manualFile(NOW + 1000, 0x11, 60)
        offered("today", day)
        offered("today", slow)
        band.silent.add(id(slow).hexKey())
        start()
        session.sync()

        // 用户点了断开
        session.abort()

        assertEquals(listOf(SyncResult(1, 0, 0)), recorder.results)
        assertTrue(stillListed("today", slow))
    }

    @Test
    fun theLinkDyingHalfWayAlsoEndsTheSync() {
        val day = dailyFile(NOW, 100)
        val slow = manualFile(NOW + 1000, 0x11, 60)
        offered("today", day)
        offered("today", slow)
        band.silent.add(id(slow).hexKey())
        start()
        session.sync()

        session.onDead()

        assertEquals(listOf(SyncResult(1, 0, 0)), recorder.results)
        assertEquals(1, recorder.dead)
    }

    @Test
    fun heartRateIsMeasuredOnceAndThenStopped() {
        start()
        var got: Int? = -1

        session.measureHeartRate { got = it }

        assertEquals(72, got!!)
        assertEquals(listOf("8/45", "8/46"), script())
    }

    @Test
    fun heartRateStopsWaitingWhenTimeRunsOut() {
        band.heartRate = 0
        start()
        var got: Int? = -1
        session.measureHeartRate(timeoutMs = 1000) { got = it }
        // 手环回了“0”，那是没戴上的意思，不算结果，继续等到超时
        assertEquals(-1, got!!)

        clock += 1000
        host.fireTimers()

        assertNull(got)
        assertEquals(listOf("8/45", "8/46"), script())
    }

    @Test
    fun batteryAndFirmwareAreRemembered() {
        start()

        assertEquals(listOf(80), recorder.battery)
        assertEquals(listOf("1.2.3.4 M2345B1 SN123"), recorder.info)
        assertEquals("80", store.meta(BandStore.META_BATTERY))
        assertEquals("1.2.3.4", store.meta(BandStore.META_FIRMWARE))
        assertEquals("M2345B1", store.meta(BandStore.META_MODEL))
    }

    @Test
    fun manualSamplesWithUnknownOrLongerEntriesStillYieldTheOnesWeKnow() {
        // 第 2 版手动测量：类型字节高半字节是值占几个字节、低半字节是测的是什么。
        // 中间夹一条不认识的（种类 5，值 5 个字节）和一条两字节长的心率，前后的照常解出来
        val t = (NOW / 1000).toInt()
        // 四条各是“4 字节时间 + 1 字节类型 + 值”，值的长度是 1、5、2、1
        val body = ByteBuffer.allocate(6 + 10 + 7 + 6).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(t); put(0x12); put(97)
            putInt(t + 60); put(0x55); put(ByteArray(5))
            putInt(t + 120); put(0x21); putShort(72)
            putInt(t + 180); put(0x13); put(28)
        }
        val file = withChecksum(XiaomiActivityFileId(Date(NOW), 4, 0, 0x06, 0, 2).toBytes() + byteArrayOf(0) + body.array())
        offered("past", file)
        start()

        session.sync()

        assertEquals(listOf(SyncResult(1, 0, 0)), recorder.results)
        assertEquals(
            listOf(
                ManualRow(t.toLong() * 1000, 0x12, 97),
                ManualRow((t + 120).toLong() * 1000, 0x11, 72),
                ManualRow((t + 180).toLong() * 1000, 0x13, 28),
            ),
            store.manual(0, Long.MAX_VALUE),
        )
    }

    @Test
    fun anAllZeroDailySummaryDoesNotOverwriteTheDay() {
        val full = dailyFile(NOW, 100)
        offered("today", full)
        start()
        session.sync()
        assertEquals(100, store.daily[NOW]!!.steps)

        // 手环后来又给了一份同编号、有效位全是 0 的汇总：不存，原先那份数据留着；这不算没解开
        offered("today", reChecksum(dailyFile(NOW, 9000).let { it.copyOf(it.size - 4) }.also { b -> for (i in 8 until 12) b[i] = 0 }))
        session.sync()

        assertEquals(SyncResult(1, 0, 0), recorder.results[1])
        assertEquals(100, store.daily[NOW]!!.steps)
    }

    @Test
    fun sleepingHeartRateBecomesOneValuePerMinute() {
        // 每秒一次心跳是 60；中间夹一个 50 毫秒的抖动，不算
        val beats = (0..180 step 1).map { it * 1000L }.toMutableList().apply { add(1050L) }.sorted()
        val rates = heartRatePerMinute(beats)

        // 0 到 180 秒跨了四分钟，最后一分钟里只有一次心跳
        assertEquals(4, rates.size)
        assertEquals(listOf(0L, 60_000L, 120_000L, 180_000L), rates.map { it.minute })
        assertEquals(0L, rates[0].minute)
        assertEquals(60, rates[0].value)
        // 第一分钟里有 59 个有效间隔，抖动的那个被丢掉；接着的那个间隔是 950 毫秒
        assertEquals(59, rates[0].samples)
        // 整分钟里是 60 个间隔
        assertEquals(60, rates[1].value)
        assertEquals(60, rates[1].samples)
        assertEquals(60, rates[2].samples)
        assertEquals(1, rates[3].samples)
    }

    @Test
    fun keyAndTimeText() {
        assertTrue(BandState.validKey("0x00112233445566778899aabbccddeeff"))
        assertTrue(BandState.validKey(" 00112233445566778899aabbccddeeff "))
        assertTrue(BandState.validKey("1234567890"))
        assertFalse(BandState.validKey("00112233445566778899aabbccddeef"))
        assertFalse(BandState.validKey("00112233445566778899aabbccddeeg"))
        assertFalse(BandState.validKey(""))

        val now = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 26, 14, 32, 0) }.timeInMillis
        assertEquals("今天 14:32", BandRuntime.syncedText(now, now))
        assertEquals("12月25日 14:32", BandRuntime.syncedText(now - 86_400_000L, now))
        assertEquals("", BandRuntime.syncedText(null, now))
        assertEquals("", BandRuntime.syncedText(0, now))
    }

    companion object {
        /** 2023-11-14 22:13:20 UTC 的某一刻，所有样例文件都以它为基准。 */
        private const val NOW = 1_700_000_000_000L
        private const val DAY = 86_400_000L
    }
}
