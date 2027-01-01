package app.kitty.band

/**
 * 连接、重连、同步的几条规矩，都是纯函数，方便单测。
 * 重连间隔照 Gadgetbridge 的 AutoConnectIntervalReceiver：从 8 秒起每次翻倍，连上一次就从头算。
 */
internal object BandPolicy {
    const val NOT_PAIRED = "未配对"
    const val NOT_CONNECTED = "未连接"
    const val CONNECTING = "正在连接…"
    const val RECONNECTING = "正在重连…"
    const val WAITING_BLUETOOTH = "蓝牙已关闭，打开后自动重连"
    const val CONNECTED = "已连接"
    const val AUTH_FAILED = "鉴权失败，请检查密钥"

    const val FIRST_RECONNECT_MILLIS = 8_000L
    /** 上游一直翻倍没有上限；这里封顶 10 分钟，免得手环不在身边时白白耗电。 */
    const val MAX_RECONNECT_MILLIS = 600_000L

    /** 连上手环后每隔多久自动同步一次。 */
    const val SYNC_INTERVAL_MILLIS = 60_000L

    /** 数据多久算旧：助手查的时候超过这么久就先同步再答。 */
    const val STALE_AFTER_MILLIS = 900_000L

    /** 上一次用的间隔是 [previous]（第一次是 null），这一次该等多久。 */
    fun nextReconnectDelay(previous: Long?): Long =
        if (previous == null) FIRST_RECONNECT_MILLIS else (previous * 2).coerceAtMost(MAX_RECONNECT_MILLIS)

    fun needsSync(syncedAt: Long?, now: Long): Boolean =
        syncedAt == null || now - syncedAt > STALE_AFTER_MILLIS

    data class Status(val text: String, val level: BandLevel)

    /** 顶栏和通知栏的文字、颜色，都从这里出。没连着就绝不写“已连接”。 */
    fun status(state: BandState): Status = when {
        !state.paired -> Status(NOT_PAIRED, BandLevel.IDLE)
        state.connected && state.syncing ->
            Status("正在同步…" + state.progress.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty(), BandLevel.BUSY)
        state.connected -> Status(state.battery?.let { "$CONNECTED · 电量 $it%" } ?: CONNECTED, BandLevel.OK)
        state.authFailed -> Status(AUTH_FAILED, BandLevel.BAD)
        // 不再想连（比如没权限、手机不支持蓝牙）时把原因直接写在顶栏
        state.error != null && !state.wanted -> Status(state.error, BandLevel.BAD)
        state.waitingBluetooth -> Status(WAITING_BLUETOOTH, BandLevel.IDLE)
        state.reconnecting -> Status(RECONNECTING, BandLevel.BUSY)
        state.wanted -> Status(CONNECTING, BandLevel.BUSY)
        else -> Status(NOT_CONNECTED, BandLevel.IDLE)
    }

    /** 把文字和颜色按现在的状态重算一遍。 */
    fun refresh(state: BandState): BandState {
        val status = status(state)
        return state.copy(status = status.text, level = status.level)
    }
}
