package app.kitty

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import app.kitty.BandDrawerPreviewContent
import app.kitty.band.BandConnectedPreviewContent
import app.kitty.band.BandPairingPreviewContent
import app.kitty.chat.ChatPreviewContent
import app.kitty.chat.SecretPreviewContent
import app.kitty.device.DevicePreviewContent
import app.kitty.terminal.TerminalPreviewContent
import app.kitty.ui.TataTheme

private const val W = 390
private const val H = 844
private const val DAY = Configuration.UI_MODE_NIGHT_NO
private const val NIGHT = Configuration.UI_MODE_NIGHT_YES

@Composable
private fun Screen(dark: Boolean, content: @Composable () -> Unit) {
    TataTheme(dark) { WorkArea(content) }
}

@Preview(name = "聊天 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun ChatLight() = Screen(false) { ChatPreviewContent() }

@Preview(name = "聊天 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun ChatDark() = Screen(true) { ChatPreviewContent() }

@Preview(name = "终端 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun TerminalLight() = Screen(false) { TerminalPreviewContent() }

@Preview(name = "终端 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun TerminalDark() = Screen(true) { TerminalPreviewContent() }

@Preview(name = "设备 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun DeviceLight() = Screen(false) { DevicePreviewContent() }

@Preview(name = "设备 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun DeviceDark() = Screen(true) { DevicePreviewContent() }

@Preview(name = "侧栏 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun DrawerLight() = Screen(false) { DrawerPreviewContent() }

@Preview(name = "侧栏 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun DrawerDark() = Screen(true) { DrawerPreviewContent() }

@Preview(name = "侧栏小页 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun DrawerPageLight() = Screen(false) { DrawerPreviewContent(tools = true) }

@Preview(name = "侧栏小页 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun DrawerPageDark() = Screen(true) { DrawerPreviewContent(tools = true) }

@Preview(name = "小页三项 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun BandDrawerLight() = Screen(false) { BandDrawerPreviewContent() }

@Preview(name = "小页三项 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun BandDrawerDark() = Screen(true) { BandDrawerPreviewContent() }

@Preview(name = "手环未配对 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun BandPairLight() = Screen(false) { BandPairingPreviewContent() }

@Preview(name = "手环未配对 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun BandPairDark() = Screen(true) { BandPairingPreviewContent() }

@Preview(name = "手环已连接 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun BandLiveLight() = Screen(false) { BandConnectedPreviewContent() }

@Preview(name = "手环已连接 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun BandLiveDark() = Screen(true) { BandConnectedPreviewContent() }

@Preview(name = "填密钥 · 浅色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = DAY)
@Composable fun SecretLight() = Screen(false) { SecretPreviewContent() }

@Preview(name = "填密钥 · 深色", widthDp = W, heightDp = H, locale = "zh-rCN", uiMode = NIGHT)
@Composable fun SecretDark() = Screen(true) { SecretPreviewContent() }
