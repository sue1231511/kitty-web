package app.kitty.band

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 连接、重连、同步的几条规矩。 */
class BandPolicyTest {
    @Test fun reconnectDelaysDoubleLikeGadgetbridgeAndStopAtTenMinutes() {
        var delay: Long? = null
        val seen = ArrayList<Long>()
        repeat(9) {
            delay = BandPolicy.nextReconnectDelay(delay)
            seen.add(delay)
        }
        assertEquals(listOf(8_000L, 16_000L, 32_000L, 64_000L, 128_000L, 256_000L, 512_000L, 600_000L, 600_000L), seen)
    }

    @Test fun dataCountsAsStaleAfterFifteenMinutes() {
        assertTrue(BandPolicy.needsSync(null, NOW))
        assertFalse(BandPolicy.needsSync(NOW - BandPolicy.STALE_AFTER_MILLIS, NOW))
        assertTrue(BandPolicy.needsSync(NOW - BandPolicy.STALE_AFTER_MILLIS - 1, NOW))
    }

    @Test fun theTopBarNeverSaysConnectedWhileTheLinkIsDown() {
        fun text(state: BandState) = BandPolicy.status(state).text
        val paired = BandState(paired = true)
        assertEquals("未连接", text(paired))
        assertEquals("正在连接…", text(paired.copy(wanted = true)))
        assertEquals("正在重连…", text(paired.copy(wanted = true, reconnecting = true)))
        // 重连失败的原因留在正文，顶栏只说在重连，颜色也是在重连的颜色
        val retrying = BandPolicy.status(paired.copy(wanted = true, reconnecting = true, error = "连不上手环"))
        assertEquals("正在重连…" to BandLevel.BUSY, retrying.text to retrying.level)
        assertEquals("蓝牙已关闭，打开后自动重连", text(paired.copy(wanted = true, waitingBluetooth = true)))
        assertEquals("鉴权失败，请检查密钥", text(paired.copy(authFailed = true)))
        assertEquals("请先允许“附近设备”权限", text(paired.copy(error = "请先允许“附近设备”权限")))
        assertEquals("已连接", text(paired.copy(connected = true)))
        assertEquals("已连接 · 电量 85%", text(paired.copy(connected = true, battery = 85)))
        assertEquals("正在同步… 3/10", text(paired.copy(connected = true, syncing = true, progress = "3/10")))
        assertEquals("未配对", text(BandState()))
    }

    @Test fun theColourFollowsTheSameStateAsTheWords() {
        fun level(state: BandState) = BandPolicy.status(state).level
        val paired = BandState(paired = true)
        assertEquals(BandLevel.IDLE, level(paired))
        assertEquals(BandLevel.BUSY, level(paired.copy(wanted = true, reconnecting = true)))
        assertEquals(BandLevel.IDLE, level(paired.copy(wanted = true, waitingBluetooth = true)))
        assertEquals(BandLevel.BAD, level(paired.copy(authFailed = true)))
        assertEquals(BandLevel.OK, level(paired.copy(connected = true)))
        assertEquals(BandLevel.BUSY, level(paired.copy(connected = true, syncing = true, progress = "1/2")))
    }

    @Test fun refreshRewritesWordsAndColourFromTheFlags() {
        // 以前断线后顶栏还留着“已连接”、点却是红的；现在文字和颜色都按标志重算
        val stale = BandState(status = "已连接 · 电量 80%", level = BandLevel.BAD, paired = true, connected = false)
        val fresh = BandPolicy.refresh(stale)
        assertEquals("未连接", fresh.status)
        assertEquals(BandLevel.IDLE, fresh.level)
    }

    companion object {
        private const val NOW = 1_758_000_000_000L
    }
}
