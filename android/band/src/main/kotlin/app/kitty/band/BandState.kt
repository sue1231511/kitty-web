package app.kitty.band

/** 顶栏状态点：空闲 ink-3，进行中 river-text，已连接 ok，失败 bad。 */
enum class BandLevel { IDLE, BUSY, OK, BAD }

data class BandCandidate(val address: String, val name: String)

/**
 * 手环页的展示状态。字段与预览时定稿的一致。
 * [synced] 是上次同步时间的文字，没同步过时是空串，界面据此写“还没同步过”。
 * [noPermission] 为 true 表示还没拿到“附近设备”权限，这时读不到系统里已配对的设备。
 * [status] 和 [level] 只由 [BandPolicy.status] 按下面几项算出来，断线时不会再残留“已连接”。
 */
data class BandState(
    val status: String = "未配对",
    val level: BandLevel = BandLevel.IDLE,
    val paired: Boolean = false,
    val connected: Boolean = false,
    val syncing: Boolean = false,
    /** 还想不想连着：点过连接、助手要用、开机和打开时自动连都是；点断开、更换手环或密钥、鉴权失败就不是。 */
    val wanted: Boolean = false,
    /** 链路断了，正按间隔一次次重连。 */
    val reconnecting: Boolean = false,
    /** 蓝牙关着，等它打开就重连。 */
    val waitingBluetooth: Boolean = false,
    /** 上一次鉴权没过，要改密钥；改之前不会重连。 */
    val authFailed: Boolean = false,
    val battery: Int? = null,
    /** 同步进度，比如“3/10”；不同步时是空串。 */
    val progress: String = "",
    val name: String = "",
    val synced: String = "",
    val candidates: List<BandCandidate> = emptyList(),
    val selected: String? = null,
    val key: String = "",
    val showKey: Boolean = false,
    val error: String? = null,
    val noPermission: Boolean = false,
    val monitoring: String? = null,
    val healthRevision: Long = 0,
) {
    companion object {
        /**
         * 密钥是 16 字节，写成 32 位十六进制，和 Gadgetbridge 的 authkey 同一种写法，前面带不带 0x 都行；
         * 旧机型用的纯数字账号也放行。
         */
        fun validKey(raw: String): Boolean {
            val key = raw.trim()
            return Regex("(?:0x)?[0-9a-fA-F]{32}").matches(key) || Regex("[0-9]+").matches(key)
        }
    }
}
