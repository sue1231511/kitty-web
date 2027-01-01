package app.kitty.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 仅公开展示配置，不含登录凭据。主界面和后台服务使用同一份不可变快照。 */
data class ServerConfig(
    val assistantName: String = "助手",
    val userName: String = "我",
    val userRef: String = userName,
    val userPronoun: String = "TA",
    val appTitle: String = assistantName,
    val appName: String = "Chat",
    val phoneAppName: String = "手机应用",
    val loginSubtitle: String = "",
    val assistantTagline: String = "",
    val inputPlaceholder: String = "发消息…",
    val loginPlaceholder: String = "密码",
    val loginButton: String = "登录",
    val avatarUrl: String = "",
    val voiceUrl: String = "",
    val callToolName: String = "",
    val ringEnabled: Boolean = false,
    val stickersEnabled: Boolean = false,
    val searchEnabled: Boolean = false,
    val drawEnabled: Boolean = false,
    val version: String = "",
)

object Brand {
    var current by mutableStateOf(ServerConfig())
}
