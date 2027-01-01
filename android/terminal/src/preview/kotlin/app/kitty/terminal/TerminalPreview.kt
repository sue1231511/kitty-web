package app.kitty.terminal
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView
import app.kitty.terminal.runtime.TerminalService
import app.kitty.terminal.runtime.TerminalService.State
import app.kitty.ui.*

/** 仅用本地等宽文本替代 TerminalView，不创建会话或连接服务。 */
@Composable
fun TerminalPreviewContent() {
    TerminalContent(onBack = {}) {
        TerminalPane(ctrl = false, alt = false, onKey = {}) {
            val c = Kitty.colors
            val output = buildAnnotatedString {
                fun prompt(dir: String = "~") {
                    withStyle(SpanStyle(color = c.ansi[2])) { append(dir) }
                    append(" $ ")
                }
                withStyle(SpanStyle(color = c.ink2)) { append("静态预览 · 未执行命令\n\n") }
                prompt(); append("ls\n")
                withStyle(SpanStyle(color = c.ansi[12])) { append("文档/    图片/    脚本/\n") }
                prompt(); append("cd 文档\n")
                prompt("~/文档"); append("ls -lh\n")
                append("总计 12K\n")
                listOf("江边散步.md", "行李清单.txt", "周末计划.md").forEachIndexed { i, file ->
                    withStyle(SpanStyle(color = c.ansi[8])) { append("-rw-------  ") }
                    withStyle(SpanStyle(color = c.ansi[6])) { append("${i + 1}.0K  ") }
                    append("12月 2${i + 1}  "); append(file); append('\n')
                }
                prompt("~/文档"); append("cat 行李清单.txt\n")
                append("围巾、保温杯、相机\n\n")
                prompt("~/文档"); append("cd ~/脚本\n")
                prompt("~/脚本"); append("./check.sh\n")
                withStyle(SpanStyle(color = c.ansi[10])) { append("[完成] ") }; append("已检查 3 份文档\n")
                withStyle(SpanStyle(color = c.ansi[11])) { append("[提示] ") }; append("有 1 份文档尚未归档\n\n")
                prompt("~/脚本")
                withStyle(SpanStyle(background = c.riverText)) { append(' ') }
            }
            BasicText(
                output, modifier = Modifier.verticalScroll(rememberScrollState()),
                style = TerminalStyle.gridText.copy(color = c.ink),
            )
        }
    }
}
