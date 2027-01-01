package app.kitty.band

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.kitty.ui.KittyConfirm

/**
 * 手环页：把界面的状态和动作接到 [BandRuntime] 上。
 * 进页面时先看系统里已经配过对的设备；读那份列表要“附近设备”权限，缺了就在这里申请。
 */
@Composable
fun BandScreen(runtime: BandRuntime, onBack: () -> Unit) {
    val state = runtime.state
    var confirmForget by remember { mutableStateOf(false) }
    // 为“连接”申请的权限，给了就直接接着连
    var connectWhenGranted by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        runtime.refreshCandidates()
        if (connectWhenGranted && granted.values.all { it }) runtime.connect()
        connectWhenGranted = false
    }
    val ask: () -> Unit = {
        val missing = runtime.missingPermissions()
        if (missing.isEmpty()) runtime.refreshCandidates() else request.launch(missing.toTypedArray())
    }
    LaunchedEffect(Unit) { ask() }

    BandContent(
        state = state,
        onBack = onBack,
        onConnect = {
            if (!state.paired) {
                runtime.pairAndConnect()
            } else {
                val missing = runtime.missingPermissions()
                if (missing.isEmpty()) runtime.connect() else {
                    connectWhenGranted = true
                    request.launch(missing.toTypedArray())
                }
            }
        },
        onSync = { runtime.sync() },
        onDisconnect = { runtime.disconnect() },
        onSearch = ask,
        onSelect = runtime::select,
        onKey = runtime::editKey,
        onToggleKey = runtime::toggleKey,
        onForget = { confirmForget = true },
        onSaveKey = { runtime.replaceKey(it) },
        health = { BandHealth(runtime.store, state.healthRevision) },
    )
    if (confirmForget) {
        KittyConfirm(
            title = "更换手环或密钥",
            message = "会清掉保存的密钥，和这台手机上已经同步的手环数据。",
            action = "清除",
            onDismiss = { confirmForget = false },
        ) {
            confirmForget = false
            runtime.forget()
        }
    }
}
