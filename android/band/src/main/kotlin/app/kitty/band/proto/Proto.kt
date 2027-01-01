package app.kitty.band.proto

import java.io.ByteArrayOutputStream

/*
 * 小米手环 protobuf 消息的手写编解码。
 *
 * 消息与字段号来自 Gadgetbridge 的 GBProtobufGenerator/src/main/proto/xiaomi.proto 和
 * xiaomi/wear_*.proto（标签 2026.11.1），版权声明见各上游文件：
 *   Copyright (C) 2023-2025 Andreas Shimokawa, José Rebelo, Yoran Vulker, Thomas Kuehne
 *   等各位 Gadgetbridge 贡献者；以 GNU Affero General Public License 第 3 版或更新版发布。
 * 这里只保留 9 Pro 读数据用到的消息，按同一份线格式手写读写，不依赖 protobuf 运行库。
 */

/** proto2 线格式的最小写入器：只有 Xiaomi 命令用到的四种字段。 */
internal class WireWriter {
    private val out = ByteArrayOutputStream()

    private fun varint(value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7fL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7f) or 0x80L).toInt())
            v = v ushr 7
        }
    }

    private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

    fun uint32(field: Int, value: Long) {
        tag(field, 0)
        varint(value)
    }

    fun float(field: Int, value: Float) {
        tag(field, 5)
        val bits = java.lang.Float.floatToRawIntBits(value)
        for (i in 0 until 4) out.write((bits ushr (8 * i)) and 0xff)
    }

    fun bytes(field: Int, value: ByteArray) {
        tag(field, 2)
        varint(value.size.toLong())
        out.write(value)
    }

    fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun message(field: Int, body: WireWriter.() -> Unit) =
        bytes(field, WireWriter().apply(body).toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()
}

internal class WireReader(private val data: ByteArray, private val from: Int, private val to: Int) {
    var position = from
        private set

    val atEnd: Boolean get() = position >= to

    fun varint(): Long {
        var shift = 0
        var result = 0L
        while (shift < 64) {
            check(position < to) { "truncated varint" }
            val b = data[position++].toInt()
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
        throw IllegalArgumentException("malformed varint")
    }

    private fun fixed(count: Int): Long {
        check(position + count <= to) { "truncated fixed" }
        var result = 0L
        for (i in 0 until count) result = result or ((data[position + i].toLong() and 0xff) shl (8 * i))
        position += count
        return result
    }

    fun fixed32(): Long = fixed(4)

    fun bytes(): ByteArray {
        val length = varint()
        check(length in 0..(to - position).toLong()) { "truncated bytes" }
        val size = length.toInt()
        return data.copyOfRange(position, position + size).also { position += size }
    }

    fun skip(wire: Int) = when (wire) {
        0 -> varint()
        1 -> fixed(8)
        2 -> bytes()
        5 -> fixed32()
        else -> throw IllegalArgumentException("unsupported wire type $wire")
    }
}

/** 遍历一条消息的全部字段；block 不认识的字段由调用处用 reader.skip 跳过。 */
internal inline fun readFields(bytes: ByteArray, block: (field: Int, wire: Int, reader: WireReader) -> Unit) {
    val reader = WireReader(bytes, 0, bytes.size)
    while (!reader.atEnd) {
        val tag = reader.varint()
        val field = (tag ushr 3).toInt()
        val wire = (tag and 7).toInt()
        check(field != 0) { "invalid field number" }
        block(field, wire, reader)
    }
}

// 读已知字段时先看线类型：对不上的整个跳过，免得手环固件里一个类型不同的字段把后面的字段全部读串行。
private inline fun WireReader.number(wire: Int, set: (Long) -> Unit) {
    if (wire == 0) set(varint()) else skip(wire)
}

private inline fun WireReader.text(wire: Int, set: (String) -> Unit) {
    if (wire == 2) set(String(bytes(), Charsets.UTF_8)) else skip(wire)
}

private inline fun WireReader.raw(wire: Int, set: (ByteArray) -> Unit) {
    if (wire == 2) set(bytes()) else skip(wire)
}

private inline fun <T> WireReader.nested(wire: Int, parse: (ByteArray) -> T, set: (T) -> Unit) {
    if (wire == 2) set(parse(bytes())) else skip(wire)
}

/** 串口封包里的通道。 */
internal enum class Channel { Unknown, Version, ProtobufCommand, Activity, Data, Authentication }

internal data class AppVerify(val nonce: ByteArray, val deviceId: String = "") {
    fun writeTo(w: WireWriter) {
        w.bytes(1, nonce)
        if (deviceId.isNotEmpty()) w.string(2, deviceId)
    }

    companion object {
        fun parse(bytes: ByteArray): AppVerify {
            var nonce = ByteArray(0)
            var deviceId = ""
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.raw(wire) { nonce = it }
                    2 -> reader.text(wire) { deviceId = it }
                    else -> reader.skip(wire)
                }
            }
            return AppVerify(nonce, deviceId)
        }
    }
}

internal data class DeviceVerify(val nonce: ByteArray, val hmac: ByteArray) {
    fun writeTo(w: WireWriter) {
        w.bytes(1, nonce)
        w.bytes(2, hmac)
    }

    companion object {
        fun parse(bytes: ByteArray): DeviceVerify {
            var nonce = ByteArray(0)
            var hmac = ByteArray(0)
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.raw(wire) { nonce = it }
                    2 -> reader.raw(wire) { hmac = it }
                    else -> reader.skip(wire)
                }
            }
            return DeviceVerify(nonce, hmac)
        }
    }
}

internal data class AppConfirm(val encryptedNonces: ByteArray, val encryptedInfo: ByteArray) {
    fun writeTo(w: WireWriter) {
        w.bytes(1, encryptedNonces)
        w.bytes(2, encryptedInfo)
    }

    companion object {
        fun parse(bytes: ByteArray): AppConfirm {
            var nonces = ByteArray(0)
            var info = ByteArray(0)
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.raw(wire) { nonces = it }
                    2 -> reader.raw(wire) { info = it }
                    else -> reader.skip(wire)
                }
            }
            return AppConfirm(nonces, info)
        }
    }
}

/** 鉴权第二步里加密发给手环的手机信息。四个字段都是 required，等于默认值也要写进线格式。 */
internal class CompanionDevice(
    val apiLevel: Float,
    val phoneName: String,
    val region: String,
) {
    fun writeTo(w: WireWriter) {
        w.uint32(1, 0)
        w.float(2, apiLevel)
        w.string(3, phoneName)
        w.uint32(4, 224)
        w.string(5, region)
    }
}

internal class Account(
    val userId: String? = null,
    val appVerify: AppVerify? = null,
    val appConfirm: AppConfirm? = null,
    val status: Long = 0,
    val deviceVerify: DeviceVerify? = null,
) {
    fun writeTo(w: WireWriter) {
        userId?.let { w.string(7, it) }
        // 没设过的状态码不写进线格式，鉴权第一条命令的字节才和上游逐字节一致
        if (status != 0L) w.uint32(8, status)
        appVerify?.let { verify -> w.message(30) { verify.writeTo(this) } }
        deviceVerify?.let { verify -> w.message(31) { verify.writeTo(this) } }
        appConfirm?.let { confirm -> w.message(32) { confirm.writeTo(this) } }
    }

    companion object {
        fun parse(bytes: ByteArray): Account {
            var userId: String? = null
            var status = 0L
            var appVerify: AppVerify? = null
            var deviceVerify: DeviceVerify? = null
            var appConfirm: AppConfirm? = null
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    7 -> reader.text(wire) { userId = it }
                    8 -> reader.number(wire) { status = it }
                    30 -> reader.nested(wire, AppVerify::parse) { appVerify = it }
                    31 -> reader.nested(wire, DeviceVerify::parse) { deviceVerify = it }
                    32 -> reader.nested(wire, AppConfirm::parse) { appConfirm = it }
                    else -> reader.skip(wire)
                }
            }
            return Account(userId, appVerify, appConfirm, status, deviceVerify)
        }
    }
}

// wear_fitness.proto: Health.heartRate。未上报的开关不能按关闭处理。
internal data class SleepMonitoring(val disabled: Boolean?, val interval: Long?, val advanced: Boolean?, val respiration: Long?) {
    fun description(): String {
        val heart = when (disabled) {
            true -> "关"
            null -> "未知"
            false -> when (interval) {
                0L -> "智能"
                null -> "开"
                else -> "每 $interval 分钟"
            }
        }
        val sleep = when (advanced) { true -> "开"; false -> "关"; null -> "未知" }
        val breathing = when (respiration) { 0L -> "不支持"; 1L -> "开"; 2L -> "关"; else -> "未知" }
        return "连续心率：$heart · 高精度睡眠：$sleep · 睡眠呼吸监测：$breathing"
    }

    companion object {
        fun parse(bytes: ByteArray): SleepMonitoring {
            var disabled: Boolean? = null
            var interval: Long? = null
            var advanced: Boolean? = null
            var respiration: Long? = null
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.number(wire) { disabled = it != 0L }
                    2 -> reader.number(wire) { interval = it }
                    5 -> reader.raw(wire) { data ->
                        readFields(data) { f, w, r -> if (f == 1) r.number(w) { advanced = it != 0L } else r.skip(w) }
                    }
                    11 -> reader.number(wire) { respiration = it }
                    else -> reader.skip(wire)
                }
            }
            return SleepMonitoring(disabled, interval, advanced, respiration)
        }
    }
}

internal class RealTimeStats(
    val steps: Long = 0,
    val calories: Long = 0,
    val heartRate: Long = 0,
    val standingHours: Long = 0,
) {
    fun writeTo(w: WireWriter) {
        if (steps != 0L) w.uint32(1, steps)
        if (calories != 0L) w.uint32(2, calories)
        if (heartRate != 0L) w.uint32(4, heartRate)
        if (standingHours != 0L) w.uint32(6, standingHours)
    }

    companion object {
        fun parse(bytes: ByteArray): RealTimeStats {
            var steps = 0L
            var calories = 0L
            var heartRate = 0L
            var standing = 0L
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.number(wire) { steps = it }
                    2 -> reader.number(wire) { calories = it }
                    4 -> reader.number(wire) { heartRate = it }
                    6 -> reader.number(wire) { standing = it }
                    else -> reader.skip(wire)
                }
            }
            return RealTimeStats(steps, calories, heartRate, standing)
        }
    }
}

/**
 * 健康命令的消息体。字段号和上游 XiaomiProto 的 Health 一致：2 是请求单个文件（手环回清单时也把文件编号放在这里），
 * 3 是回确认（告诉手环这个文件收到了，可以删），5 是要“今天的清单”，39 是实时统计。
 */
internal class Health(
    val fileIds: ByteArray? = null,
    val requestToday: Boolean = false,
    val realtime: RealTimeStats? = null,
    val ackFileIds: ByteArray? = null,
    val monitoring: SleepMonitoring? = null,
) {
    fun writeTo(w: WireWriter) {
        fileIds?.let { w.bytes(2, it) }
        ackFileIds?.let { w.bytes(3, it) }
        if (requestToday) w.message(5) { uint32(1, 0) }
        realtime?.let { w.message(39) { it.writeTo(this) } }
    }

    companion object {
        fun parse(bytes: ByteArray): Health {
            var fileIds: ByteArray? = null
            var requestToday = false
            var realtime: RealTimeStats? = null
            var ackFileIds: ByteArray? = null
            var monitoring: SleepMonitoring? = null
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    2 -> reader.raw(wire) { fileIds = it }
                    3 -> reader.raw(wire) { ackFileIds = it }
                    5 -> reader.nested(wire, { true }) { requestToday = it }
                    8 -> reader.nested(wire, SleepMonitoring::parse) { monitoring = it }
                    39 -> reader.nested(wire, RealTimeStats::parse) { realtime = it }
                    else -> reader.skip(wire)
                }
            }
            return Health(fileIds, requestToday, realtime, ackFileIds, monitoring)
        }
    }
}

internal class Battery(val level: Long = 0, val state: Long = 0) {
    fun writeTo(w: WireWriter) {
        if (level != 0L) w.uint32(1, level)
        if (state != 0L) w.uint32(2, state)
    }

    companion object {
        fun parse(bytes: ByteArray): Battery {
            var level = 0L
            var state = 0L
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.number(wire) { level = it }
                    2 -> reader.number(wire) { state = it }
                    else -> reader.skip(wire)
                }
            }
            return Battery(level, state)
        }
    }
}

internal class Power(val battery: Battery? = null) {
    fun writeTo(w: WireWriter) {
        battery?.let { w.message(1) { it.writeTo(this) } }
    }

    companion object {
        fun parse(bytes: ByteArray): Power {
            var battery: Battery? = null
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.nested(wire, Battery::parse) { battery = it }
                    else -> reader.skip(wire)
                }
            }
            return Power(battery)
        }
    }
}

internal class DeviceInfo(
    val serialNumber: String = "",
    val firmware: String = "",
    val model: String = "",
) {
    fun writeTo(w: WireWriter) {
        w.string(1, serialNumber)
        w.string(2, firmware)
        w.string(4, model)
    }

    companion object {
        fun parse(bytes: ByteArray): DeviceInfo {
            var serial = ""
            var firmware = ""
            var model = ""
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.text(wire) { serial = it }
                    2 -> reader.text(wire) { firmware = it }
                    4 -> reader.text(wire) { model = it }
                    else -> reader.skip(wire)
                }
            }
            return DeviceInfo(serial, firmware, model)
        }
    }
}

internal class SystemMsg(val battery: Battery? = null, val deviceInfo: DeviceInfo? = null) {
    fun writeTo(w: WireWriter) {
        battery?.let { w.message(2) { Power(it).writeTo(this) } }
        deviceInfo?.let { w.message(3) { it.writeTo(this) } }
    }

    companion object {
        fun parse(bytes: ByteArray): SystemMsg {
            var battery: Battery? = null
            var deviceInfo: DeviceInfo? = null
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    2 -> reader.nested(wire, Power::parse) { battery = it.battery }
                    3 -> reader.nested(wire, DeviceInfo::parse) { deviceInfo = it }
                    else -> reader.skip(wire)
                }
            }
            return SystemMsg(battery, deviceInfo)
        }
    }
}

internal class Command(
    val type: Long = 0,
    val subtype: Long = 0,
    val auth: Account? = null,
    val system: SystemMsg? = null,
    val health: Health? = null,
    val status: Long = 0,
) {
    fun writeTo(w: WireWriter) {
        w.uint32(1, type)
        w.uint32(2, subtype)
        auth?.let { account -> w.message(3) { account.writeTo(this) } }
        system?.let { body -> w.message(4) { body.writeTo(this) } }
        health?.let { body -> w.message(10) { body.writeTo(this) } }
        if (status != 0L) w.uint32(100, status)
    }

    fun encode(): ByteArray = WireWriter().also { writeTo(it) }.toByteArray()

    companion object {
        const val TYPE_AUTH = 1L
        const val TYPE_SYSTEM = 2L
        const val TYPE_HEALTH = 8L

        fun parse(bytes: ByteArray): Command {
            var type = 0L
            var subtype = 0L
            var status = 0L
            var auth: Account? = null
            var system: SystemMsg? = null
            var health: Health? = null
            readFields(bytes) { field, wire, reader ->
                when (field) {
                    1 -> reader.number(wire) { type = it }
                    2 -> reader.number(wire) { subtype = it }
                    3 -> reader.nested(wire, Account::parse) { auth = it }
                    4 -> reader.nested(wire, SystemMsg::parse) { system = it }
                    10 -> reader.nested(wire, Health::parse) { health = it }
                    100 -> reader.number(wire) { status = it }
                    else -> reader.skip(wire)
                }
            }
            return Command(type, subtype, auth, system, health, status)
        }
    }
}
