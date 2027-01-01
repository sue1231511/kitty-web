package app.kitty.band

import androidx.compose.runtime.Composable

/**
 * 手环页的两个预览入口。页面本身已经写在 band 模块里（BandContent），这里只喂样例状态；
 * 真实的连接、权限和二次确认在 BandScreen 里，预览不涉及。
 */

private val samples = listOf(BandCandidate("02:00:00:00:A1:B2", "Xiaomi Smart Band 9 Pro A1B2"))

/** 未配对：已选中一只手环，密钥已填好（密码圆点显示）。密钥是样例，不是真的。 */
@Composable
fun BandPairingPreviewContent() = BandContent(
    state = BandState(
        candidates = samples, selected = samples.first().address,
        key = "0x0123456789abcdef0123456789abcdef",
    ),
    onBack = {}, onConnect = {}, onSync = {}, onDisconnect = {}, onSearch = {}, onSelect = {},
    onKey = {}, onToggleKey = {}, onForget = {},
)

/** 已连接：电量在顶栏状态行，下面是上次同步时间和同步、断开。 */
@Composable
fun BandConnectedPreviewContent() = BandContent(
    state = BandState(
        status = "已连接 · 电量 80%", level = BandLevel.OK, paired = true, connected = true,
        name = "Xiaomi Smart Band 9 Pro A1B2", synced = "今天 14:32",
    ),
    onBack = {}, onConnect = {}, onSync = {}, onDisconnect = {}, onSearch = {}, onSelect = {},
    onKey = {}, onToggleKey = {}, onForget = {},
)
