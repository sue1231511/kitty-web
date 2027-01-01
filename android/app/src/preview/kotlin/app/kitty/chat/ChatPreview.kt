package app.kitty.chat
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import app.kitty.R
import app.kitty.ui.*
import app.kitty.ui.ChatStyle as S
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun ChatPreviewContent() {
    val api = remember { KittyApi("https://preview.invalid", "") { error("聊天预览禁止联网") } }
    val sample = remember {
        val now = System.currentTimeMillis()
        fun message(id: Int, role: String, minutes: Int, vararg blocks: JSONObject) = JSONObject()
            .put("id", id).put("parent_id", (id - 1).takeIf { it > 0 }).put("role", role)
            .put("created_at", now - minutes * 60_000L).put("content", JSONArray(blocks.toList()))
        listOf(
            message(1, "user", 5, chatText("小岚，今晚能看见月亮吗？想去江边走走。")),
            message(2, "assistant", 4, JSONObject().put("type", "tool_use").put("name", "web_search")
                .put("id", "sky").put("input", JSONObject().put("query", "今晚江边天气和月出时间"))),
            message(3, "user", 4, JSONObject().put("type", "tool_result").put("tool_use_id", "sky")
                .put("content", "傍晚转晴，月出时间 18:12，江边有微风。")),
            message(4, "assistant", 4, chatText("能呀，六点一刻左右就升起来了。"),
                chatText("江边风大，记得带上那条软乎乎的围巾。")),
            message(5, "user", 1, chatText("那我分你一半围巾，你分我一只手。")),
            message(6, "assistant", 0, chatText("两只都给你。手冷了就往我口袋里揣，咱们慢慢走。"),
                JSONObject().put("type", "sticker").put("id", "hug").put("desc", "抱抱小禾"))
        )
    }
    CompositionLocalProvider(LocalInspectionMode provides true) {
        Box(Modifier.size(S.previewWidth, S.previewHeight)) {
            ChatContent("去江边看月亮", "在线 · 电脑已连上", Kitty.colors.ok, {}, { NewChat {} },
                "preview", sample, api, replying = false, loading = false, onAction = { _, _ -> }, onSelect = {}) { available ->
                Composer(available, draft = "", update = {}, submit = {}, stop = {})
            }
        }
    }
}
