package app.kitty.band.sync

import app.kitty.band.BandTrace
import app.kitty.band.data.BandStore
import app.kitty.band.data.FileSink
import app.kitty.band.data.StoredFile
import app.kitty.band.proto.Command
import app.kitty.band.proto.Health
import app.kitty.band.spp.BandLink
import app.kitty.band.spp.LinkHost
import nodomain.freeyourgadget.gadgetbridge.service.btle.BLETypeConversions
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityParser
import nodomain.freeyourgadget.gadgetbridge.util.CheckSums
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.PriorityQueue
import java.util.TreeMap

/** 一次同步的结果。 */
data class SyncResult(
    /** 解开并存下来的文件数。 */
    val parsed: Int,
    /** 取回来了但没解开的文件数：内容校验不对，或者版本还不认识。 */
    val failed: Int,
    /** 手环没把文件发过来的文件数。 */
    val timedOut: Int,
)

/** 同步状态机向外面报的事情。回调都在链路的线程上，不是界面线程。 */
internal interface BandListener {
    fun onAuthenticated()
    fun onAuthFailed()
    fun onDead()

    fun onBattery(level: Int)
    fun onDeviceInfo(firmware: String, model: String, serial: String)
    fun onMonitoring(description: String) {}
    fun onPassiveUpdate() {}
    fun onSyncProgress(done: Int, total: Int)
    fun onSyncFinished(result: SyncResult)
}

/**
 * 鉴权之后跟手环打交道的那部分：取电量和固件、同步数据文件、现测一次心率。
 *
 * 同步流程照搬上游的 XiaomiHealthService（fetchRecordedDataToday / handleActivityFetchResponse / ackRecordedData）
 * 和 XiaomiActivityFileFetcher（主干 2026-12-27），逐环节对应。这里不要自己加规矩：
 * - 要“今天的清单”，清单里的文件不管什么种类全部入队；紧接着要“过去的清单”，它到了之前今天的先取。
 * - 一次只请求一个文件。每取回一个完整的文件，先回确认（手环随即把那份删掉），再解析入库，然后取下一个。
 *   去重靠的就是回确认：取过的文件手环上没了，下次清单里不会再有它。
 * - 收到的文件按它内容开头的编号处理，不核对是不是刚才请求的那个；同步结束后才到的文件也照样处理。
 * - 一个文件 5 秒没到就跳过它取下一个。它没被回确认，下次清单里还有它。
 * 以前这里自己定过“不回确认、靠库里的记录去重、没解开的不再取”那一套，2026-12-27 按用户的话全部去掉，回到上游的做法。
 *
 * 和上游不同的只有三处，都不是流程：不把收到的原始文件写到磁盘；拼包有大小上限（用户要求的）；多了诊断日志、文件账本和计数。
 *
 * 所有状态只在 host.post 的那条线程上读写。
 */
internal class BandSession(
    private val store: BandStore,
    private val link: BandLink,
    private val host: LinkHost,
    private val listener: BandListener,
    private val clock: () -> Long = System::currentTimeMillis,
) : BandLink.Listener {
    // 仅供诊断。收到的编号可能和请求不同（主动推送或晚到），绝不据此筛掉文件。
    private var requestedId = "-"
    private var round = 0L
    private var endReason = "queue_drained"
    private fun trace(event: String) = BandTrace.event("round=$round $event")
    private fun interrupted(reason: String) {
        if (syncing) {
            endReason = reason
            trace("INTERRUPTED reason=$reason waiting=$requestedId queued=${queue.size} awaitingPast=$awaitingPast")
        }
    }

    private var authenticated = false

    /** 从点了同步到同步结束，中间一直是 true。 */
    private var syncing = false

    /** 正在按清单取文件，对上游的 isFetching。 */
    private var fetching = false

    /** 今天的清单到了、过去的还没到。 */
    private var awaitingPast = false

    /** 队列空了但还在等过去的清单，先不结束。 */
    private var held = false

    private var queue = PriorityQueue<XiaomiActivityFileId>()
    private var buffer = ByteArrayOutputStream()
    private var fetchTimer: (() -> Unit)? = null

    private var parsed = 0
    private var failed = 0
    private var timedOut = 0
    /** 取回了但不去解析的文件（运动明细、GPS），以及太短被丢掉的：不算失败，只用来算进度。 */
    private var passed = 0
    private var total = 0

    /** 正在等的那一次心率测量。 */
    private var rateResult: ((Int?) -> Unit)? = null
    private var rateTimer: (() -> Unit)? = null

    // ------------------------------------------------------------------ 手动发起

    /** 同步一次。正在同步时再点没有反应；手环没通过鉴权时什么也不做。 */
    fun sync() = host.post {
        if (syncing || !authenticated) {
            trace("SKIP reason=${if (syncing) "in_progress" else "not_authenticated"} waiting=$requestedId awaitingPast=$awaitingPast")
            return@post
        }
        round = System.currentTimeMillis()
        requestedId = "-"
        endReason = "queue_drained"
        trace("START")
        parsed = 0
        failed = 0
        timedOut = 0
        passed = 0
        total = 0
        syncing = true
        fetching = false
        awaitingPast = false
        held = false
        queue = PriorityQueue()
        buffer = ByteArrayOutputStream()
        // 同步的时候顺便把电量和设备信息刷新一遍（上游的同步只发最后那一条）
        link.sendCommand(Command(Command.TYPE_SYSTEM, SUBTYPE_BATTERY))
        link.sendCommand(Command(Command.TYPE_SYSTEM, SUBTYPE_DEVICE_INFO))
        LOG.info("开始同步")
        // 上游 fetchRecordedDataToday
        link.sendCommand(Command(Command.TYPE_HEALTH, SUBTYPE_FETCH_TODAY, health = Health(requestToday = true)))
    }

    /** 再要一次电量和设备信息。手环没通过鉴权时什么也不做。 */
    fun refreshInfo() = host.post {
        if (!authenticated) return@post
        link.sendCommand(Command(Command.TYPE_SYSTEM, SUBTYPE_BATTERY))
        link.sendCommand(Command(Command.TYPE_SYSTEM, SUBTYPE_DEVICE_INFO))
    }

    /**
     * 让手环现在测一次心率。结果在链路线程上交回；没连上，或者到时间没测到，交回 null。
     * 量完就让手环停止上报，不让它一直推。
     */
    fun measureHeartRate(timeoutMs: Long = HEART_RATE_TIMEOUT_MILLIS, onResult: (Int?) -> Unit) = host.post {
        if (!authenticated || rateResult != null) {
            onResult(null)
            return@post
        }
        rateResult = onResult
        link.sendCommand(Command(Command.TYPE_HEALTH, SUBTYPE_REALTIME_START))
        rateTimer = host.schedule(timeoutMs) {
            rateTimer = null
            stopHeartRate(null)
        }
    }

    private fun stopHeartRate(heartRate: Int?) {
        val reply = rateResult ?: return
        rateTimer?.invoke()
        rateTimer = null
        rateResult = null
        link.sendCommand(Command(Command.TYPE_HEALTH, SUBTYPE_REALTIME_STOP))
        reply(heartRate)
    }

    /** 不再等同步和心率测量的结果（链路要关了）。 */
    fun abort() = host.post {
        interrupted("session_aborted")
        cancelFetchTimer()
        stopHeartRate(null)
        if (syncing) signalComplete()
    }

    // ------------------------------------------------------------------ 链路回调

    override fun onAuthenticated() {
        authenticated = true
        listener.onAuthenticated()
        link.sendCommand(Command(Command.TYPE_SYSTEM, SUBTYPE_BATTERY))
        link.sendCommand(Command(Command.TYPE_SYSTEM, SUBTYPE_DEVICE_INFO))
        link.sendCommand(Command(Command.TYPE_HEALTH, SUBTYPE_GET_MONITORING))
    }

    override fun onAuthFailed() {
        authenticated = false
        listener.onAuthFailed()
    }

    override fun onDead() {
        interrupted("link_dead")
        authenticated = false
        cancelFetchTimer()
        rateTimer?.invoke()
        rateTimer = null
        rateResult?.invoke(null)
        rateResult = null
        if (syncing) signalComplete()
        listener.onDead()
    }

    override fun onCommand(command: Command) {
        if (command.type == Command.TYPE_SYSTEM) {
            when (command.subtype) {
                SUBTYPE_BATTERY -> command.system?.battery?.level?.let { level ->
                    if (level in 0..100) {
                        store.setMeta(BandStore.META_BATTERY, level.toString())
                        store.setMeta(BandStore.META_READ_AT, clock().toString())
                        listener.onBattery(level.toInt())
                    }
                }
                SUBTYPE_DEVICE_INFO -> command.system?.deviceInfo?.let { info ->
                    store.setMeta(BandStore.META_FIRMWARE, info.firmware)
                    store.setMeta(BandStore.META_MODEL, info.model)
                    listener.onDeviceInfo(info.firmware, info.model, info.serialNumber)
                }
            }
            return
        }
        if (command.type != Command.TYPE_HEALTH) return
        when (command.subtype) {
            SUBTYPE_FETCH_TODAY, SUBTYPE_FETCH_PAST -> handleFetchResponse(command.subtype, command.health?.fileIds)
            SUBTYPE_GET_MONITORING -> if (authenticated && command.status == 0L) {
                command.health?.monitoring?.let { listener.onMonitoring(it.description()) }
            }
            SUBTYPE_REALTIME_EVENT -> command.health?.realtime?.let { stats ->
                // 和上游一样，10 以下当作没戴上，继续等下一条
                if (stats.heartRate > 10) stopHeartRate(stats.heartRate.toInt())
            }
        }
    }

    // ------------------------------------------------------------------ 同步：清单（上游 handleActivityFetchResponse）

    private fun handleFetchResponse(subtype: Long, ids: ByteArray?) {
        val list = if (subtype == SUBTYPE_FETCH_TODAY) "today" else "past"
        if (ids == null || ids.size % 7 != 0) {
            trace("INVALID_LIST list=$list bytes=${ids?.size} fetching=$fetching")
            interrupted("invalid_${list}_list")
            LOG.warn("清单长度不是 7 的倍数：{}", ids?.size ?: 0)
            // 上游这里直接返回。今天的清单要是坏了，这次同步等于没发生：把“在同步”放掉，免得下次点同步没反应
            if (!fetching) syncing = false
            return
        }
        val which = if (subtype == SUBTYPE_FETCH_TODAY) "今天的清单" else "过去的清单"
        LOG.info("{}共 {} 项", which, ids.size / 7)

        val fileIds = ArrayList<XiaomiActivityFileId>()
        trace("LIST list=$list count=${ids.size / 7}")
        // 保留原分类统计，同时记录全部 7 字节编号，含空位和分钟文件。
        val tally = TreeMap<String, Int>()
        var blanks = 0
        val fresh = ByteBuffer.wrap(ids).order(ByteOrder.LITTLE_ENDIAN)
        while (fresh.hasRemaining()) {
            val fileId = XiaomiActivityFileId.from(fresh)
            trace("ITEM list=$list index=${fresh.position() / 7} id=${BandTrace.id(ids, fresh.position() - 7)} " +
                "type=${fileId.typeCode} subtype=${fileId.subtypeCode} detail=${fileId.detailTypeCode} " +
                "version=${fileId.version} timestamp=${fileId.timestamp.time} tz15=${fileId.timezone} " +
                "kind=${fileId.type}/${fileId.subtype}/${fileId.detailType}")
            // 上游：没有时间戳也没有版本号的是空位，跳过
            if (fileId.timestamp.time == 0L && fileId.version == 0) {
                blanks++
                continue
            }
            fileIds.add(fileId)
            tally.merge("${fileId.subtype}/${fileId.detailType} 第 ${fileId.version} 版", 1) { _, n -> n + 1 }
            val minuteByMinute = fileId.subtype == XiaomiActivityFileId.Subtype.ACTIVITY_DAILY &&
                fileId.detailType == XiaomiActivityFileId.DetailType.DETAILS
            if (!minuteByMinute) LOG.info("  {}里有一项 {}", which, fileId)
        }
        if (blanks > 0) LOG.info("  {}里有 {} 个空位", which, blanks)
        tally.forEach { (kind, count) -> LOG.info("  {}里 {} ×{}", which, kind, count) }

        // 顺序和上游一样：今天的清单先记下“还在等过去的”，入队开取，再要过去的清单；过去的一到就放行
        if (subtype == SUBTYPE_FETCH_TODAY) awaitingPast = true
        fetch(fileIds)
        if (subtype == SUBTYPE_FETCH_TODAY) {
            // 上游 fetchRecordedDataPast：不带消息体
            link.sendCommand(Command(Command.TYPE_HEALTH, SUBTYPE_FETCH_PAST))
        } else {
            awaitingPast = false
            resumeFetching()
        }
    }

    /** 上游 fetch：清单里的文件全部入队（同一份清单里重复的只留一个）；没在取就开始取。 */
    private fun fetch(fileIds: List<XiaomiActivityFileId>) {
        var added = 0
        for (fileId in fileIds) {
            if (fileId in queue) LOG.warn("清单里有重复的文件 {}", fileId) else {
                queue.add(fileId)
                added++
            }
        }
        total += added
        reportProgress()
        if (!fetching) {
            fetching = true
            triggerNextFetch()
        }
    }

    /** 上游 resumeFetching：扣住的放行。 */
    private fun resumeFetching() {
        if (!held) return
        held = false
        triggerNextFetch()
    }

    // ------------------------------------------------------------------ 同步：一个文件（上游 XiaomiActivityFileFetcher）

    /** 上游 triggerNextFetch：取下一个；队列空了，还在等过去的清单就先扣住，否则同步结束。 */
    private fun triggerNextFetch() {
        cancelFetchTimer()
        buffer = ByteArrayOutputStream()

        val fileId = queue.poll()
        requestedId = fileId?.let { BandTrace.id(it.toBytes()) } ?: "-"
        if (fileId == null) {
            if (awaitingPast) {
                trace("WAIT list=past")
                held = true
                return
            }
            signalComplete()
            return
        }

        trace("REQUEST id=$requestedId")
        armFetchTimer()
        link.sendCommand(Command(Command.TYPE_HEALTH, SUBTYPE_FETCH_REQUEST, health = Health(fileIds = fileId.toBytes())))
    }

    private fun reportProgress() {
        // 被动推送没有同步结束事件，不能把页面切成“正在同步”。
        if (syncing) listener.onSyncProgress(parsed + failed + timedOut + passed, total)
    }

    /** 上游 signalComplete。没在同步时什么都不报：同步结束后手环才送到的文件也走这条，不算一次同步。 */
    private fun signalComplete() {
        cancelFetchTimer()
        fetching = false
        held = false
        queue = PriorityQueue()
        // 计数到下次 sync() 才重置。晚到或主动推来的文件也更新账目，但不再报一次完成；
        // 空清单或只有跳过项时保留上次的实际计数，主动同步的刷新时间仍照常更新。
        val trouble = failed + timedOut
        if (parsed > 0 || trouble > 0) {
            store.setMeta(BandStore.META_SYNCED_FILES, parsed.toString())
            store.setMeta(BandStore.META_FAILED_FILES, trouble.toString())
        }
        if (!syncing) return
        syncing = false
        store.setMeta(BandStore.META_SYNCED_AT, clock().toString())
        trace("END reason=$endReason total=$total parsed=$parsed failed=$failed timeout=$timedOut skipped=$passed")
        LOG.info("同步结束：解开 {} 个，没解开 {} 个，没送到 {} 个", parsed, failed, timedOut)
        listener.onSyncFinished(SyncResult(parsed, failed, timedOut))
    }

    /** 运动数据通道上的一块，格式是 [总块数 u16][当前块号 u16][数据]。上游 addChunk。 */
    override fun onActivityChunk(chunk: ByteArray) {
        if (chunk.size < 4) {
            trace("INVALID_CHUNK waiting=$requestedId reason=short_header bytes=${chunk.size}")
            return
        }
        cancelFetchTimer()

        val head = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
        val last = head.short.toInt() and 0xffff
        val number = head.short.toInt() and 0xffff
        if (number == 1) buffer = ByteArrayOutputStream()
        buffer.write(chunk, 4, chunk.size - 4)
        // 拼起来的大小有上限（上游没有）：手环一直发、总块数又对不上时，不能让它无限长。
        // 超了就当这个文件坏了，不回确认，直接取下一个
        if (buffer.size() > MAX_FILE_BYTES) {
            trace("DROP waiting=$requestedId reason=oversize ack=false")
            LOG.warn("文件拼起来超过了 {} 字节，这个文件不要了", MAX_FILE_BYTES)
            failed++
            buffer = ByteArrayOutputStream()
            triggerNextFetch()
            return
        }
        if (number != last) {
            armFetchTimer()
            return
        }

        val data = buffer.toByteArray()
        buffer = ByteArrayOutputStream()
        handleFile(data)
    }

    /** 上游 addChunk 的后半：一个文件拼完整了。 */
    private fun handleFile(data: ByteArray) {
        val actual = BandTrace.id(data)
        trace("RECEIVE id=$actual waiting=$requestedId bytes=${data.size} active=$syncing")
        // 上游：太短的不是文件。12 字节是只有编号和校验的空文件（内容被别的 App 取走的文件会这样给），
        // 上游这里不回确认也不当失败，直接取下一个
        if (data.size < 13) {
            trace("CRC id=$actual result=too_short ack=false")
            LOG.warn("文件只有 {} 字节，太短，丢掉", data.size)
            passed++
            triggerNextFetch()
            return
        }
        if (CheckSums.getCRC32(data, 0, data.size - 4) != BLETypeConversions.toUint32(data, data.size - 4)) {
            trace("CRC id=$actual result=failed ack=false")
            LOG.warn("文件 {} 校验不对", XiaomiActivityFileId.from(data))
            failed++
            reportProgress()
            triggerNextFetch()
            return
        }
        if (data[7].toInt() != 0) LOG.warn("文件第 8 个字节是 {}，不是 0，解析可能出错", data[7])

        val fileId = XiaomiActivityFileId.from(data)
        // 上游在这里就回确认，然后才解析（它自己也注了 TODO is this too early?）。照它
        val id = fileId.toBytes()
        trace("CRC id=$actual result=ok")
        trace("ACK id=$actual stage=submit")
        link.sendCommand(Command(Command.TYPE_HEALTH, SUBTYPE_FETCH_ACK, health = Health(ackFileIds = id)))

        val parser = XiaomiActivityParser.create(fileId)
        if (parser == null) {
            // 上游：Failed to find parser。运动明细和 GPS 没有搬解析器，照上游的这个分支跳过
            trace("PARSE id=$actual result=no_parser")
            logStore(actual, false) { store.apply(StoredFile(id, clock(), parsed = false)) }
            LOG.info("取回 {}：{} 字节，这种文件不解析", fileId, data.size)
            passed++
            reportProgress()
            triggerNextFetch()
            return
        }

        val sink = FileSink(fileId)
        val ok = try {
            parser.parse(sink, fileId, data)
        } catch (e: Exception) {
            trace("PARSE_EXCEPTION id=$actual class=${e.javaClass.simpleName}")
            LOG.error("解析文件 {} 时出错", fileId, e)
            false
        }
        trace("PARSE id=$actual result=${if (ok) "ok" else "failed"}")
        if (ok) {
            logStore(actual, true) { store.apply(sink.finish(clock())) }
            if (!syncing) listener.onPassiveUpdate()
            parsed++
            LOG.info("取回 {}：{} 字节，解开了", fileId, data.size)
        } else {
            logStore(actual, false) { store.apply(StoredFile(id, clock(), parsed = false)) }
            failed++
            LOG.warn("取回 {}：{} 字节，没解开（版本或内容不认识）", fileId, data.size)
        }
        reportProgress()
        triggerNextFetch()
    }

    // 只记录原调用结果，异常原样抛出，不重试、不吞掉数据库错误。
    private inline fun logStore(id: String, decoded: Boolean, save: () -> Unit) {
        try {
            save()
        } catch (e: Exception) {
            trace("STORE id=$id parsed=$decoded result=failed class=${e.javaClass.simpleName}")
            throw e
        }
        trace("STORE id=$id parsed=$decoded result=ok")
    }

    /** 上游 setTimeout 到点：跳过在等的这个文件，取下一个。它没被回确认，下次清单里还有它。 */
    private fun onFetchTimeout() {
        trace("TIMEOUT id=$requestedId partialBytes=${buffer.size()} awaitingPast=$awaitingPast")
        LOG.warn("等了 {} 毫秒没等到文件，手里拼着 {} 字节", FILE_TIMEOUT_MILLIS, buffer.size())
        awaitingPast = false
        timedOut++
        reportProgress()
        triggerNextFetch()
    }

    private fun armFetchTimer() {
        if (fetchTimer != null) return
        fetchTimer = host.schedule(FILE_TIMEOUT_MILLIS) {
            fetchTimer = null
            onFetchTimeout()
        }
    }

    private fun cancelFetchTimer() {
        fetchTimer?.invoke()
        fetchTimer = null
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(BandSession::class.java)

        /** 系统：1 电量、2 设备信息。 */
        const val SUBTYPE_BATTERY = 1L
        const val SUBTYPE_DEVICE_INFO = 2L

        /** 健康：1 取今天的清单、2 取过去的清单、3 请求一个文件、5 回确认。 */
        const val SUBTYPE_FETCH_TODAY = 1L
        const val SUBTYPE_FETCH_PAST = 2L
        const val SUBTYPE_FETCH_REQUEST = 3L
        const val SUBTYPE_FETCH_ACK = 5L
        const val SUBTYPE_GET_MONITORING = 10L

        /** 健康：45 开始推实时统计、46 停、47 是推来的一条。 */
        const val SUBTYPE_REALTIME_START = 45L
        const val SUBTYPE_REALTIME_STOP = 46L
        const val SUBTYPE_REALTIME_EVENT = 47L

        /** 和上游一样，等一个文件最多 5 秒。 */
        const val FILE_TIMEOUT_MILLIS = 5_000L

        /** 一个文件拼起来最多这么大。上游没有上限，这是用户要求的。 */
        const val MAX_FILE_BYTES = 4 * 1024 * 1024

        /** 等手环测一次心率最多这么久。 */
        const val HEART_RATE_TIMEOUT_MILLIS = 20_000L
    }
}
