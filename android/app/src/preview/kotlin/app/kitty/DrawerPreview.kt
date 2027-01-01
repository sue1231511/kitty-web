package app.kitty
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import app.kitty.chat.ChatPreviewContent
import app.kitty.chat.Conversation
import app.kitty.chat.RemoteComputer
import app.kitty.ui.*

/** 只用本地样例会话画打开的侧栏，叠在聊天预览上；不读取 ChatModel。 */
@Composable
internal fun DrawerPreviewContent(tools: Boolean = false) {
    val sessions = remember {
        listOf("去江边看月亮", "周末的出行计划", "读《夜航西飞》", "给妈妈挑生日礼物", "换个发型怎么样", "冬天怎么养猫")
            .mapIndexed { i, title -> Conversation("sample-$i", title) }
    }
    val footer: @Composable () -> Unit = {
        DrawerFooter({}, {}, 1, listOf(RemoteComputer("小禾的笔记本", true)))
    }
    Box(Modifier.size(ChatStyle.previewWidth, ChatStyle.previewHeight)) {
        ChatPreviewContent()
        DrawerSheet(1f, {}) {
            if (tools) DrawerTools(onBack = {}, onTerminal = {}, onDevice = {}, onBand = {}, footer = footer)
            else DrawerContent(rememberLazyListState(), sessions, sessions.first().id, true,
                onIdentity = {}, onNewChat = {}, onOpen = {}, onRename = {}, onDelete = {}, footer = footer)
        }
    }
}

/** 小页三项：终端、设备、手环。与 DrawerTools 是同一份实现，只是叠在聊天预览上。 */
@Composable
internal fun BandDrawerPreviewContent() = DrawerPreviewContent(tools = true)
