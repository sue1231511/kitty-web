package app.kitty.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import app.kitty.ui.MessageStyle as S
import app.kitty.ui.ChatStyle
import app.kitty.ui.ShellStyle
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kitty.ui.Kitty

@Composable
internal fun SecretPreviewContent() {
    val c = Kitty.colors
    BoxWithConstraints(Modifier.fillMaxSize().background(c.paper)) {
        val bar = Modifier.width(maxWidth * .85f)
        Column(Modifier.fillMaxWidth().padding(horizontal = ChatStyle.gutter, vertical = 24.dp)) {
            SavedSecret("天气服务")
            Spacer(Modifier.height(14.dp))
            val speech = Modifier.background(c.surface, S.bubbleShape)
                .then(if (Kitty.dark) Modifier.border(ShellStyle.line, c.line, S.bubbleShape) else Modifier)
            Column(speech
                .padding(horizontal = S.bubbleX, vertical = S.bubbleY)) { MarkdownMessage("日历也要一个密钥。") }
            Spacer(Modifier.height(10.dp))
            SecretInput("calendar.example.org", false, false, bar, previewValue = "preview-only-12345") { _, _ -> }
            Spacer(Modifier.height(14.dp))
            Column(speech.padding(horizontal = S.bubbleX, vertical = S.bubbleY)) { MarkdownMessage("还有之前的笔记服务。") }
            Spacer(Modifier.height(10.dp))
            SecretInput("", false, false, bar, previewValue = "preview-only", previewDomain = "notes.example.org") { _, _ -> }
        }
    }
}
