package app.kitty.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*

@Immutable
class KittyColors(val dark: Boolean) {
    private fun tone(day: Long, night: Long) = Color(if (dark) night else day)
    val paper = tone(0xffeef1ec, 0xff111917)
    val side = tone(0xffe5eae4, 0xff0c1312)
    val surface = tone(0xffffffff, 0xff18221f)
    val ink = tone(0xff1d2b29, 0xffe3ebe7)
    val ink2 = tone(0xff5d6c68, 0xff9aaaa5)
    val ink3 = tone(0xff93a09c, 0xff66756f)
    val line = tone(0xffd6ddd6, 0xff24302c)
    val river = tone(0xff2c5753, 0xff2f6964)
    val riverInk = tone(0xfff4f8f6, 0xffeef6f3)
    val riverText = tone(0xff2c5753, 0xff86c2b9)
    val otter = Color(0xff8d5b3b)
    val sun = tone(0xffe2a136, 0xffe9b24f)
    val sunSoft = tone(0xfffbf0d9, 0xff2a2415)
    val ok = tone(0xff3f7d5f, 0xff6fb38f)
    val bad = tone(0xffb44a3c, 0xffe07a6a)
    val bubble = tone(0xffe2e7e1, 0xff222d2a)
    val mask = Color(0xff0c1412)
    private val ansiRgb = if (dark) listOf(
        0x26332f, 0xf48580, 0x8acd9b, 0xe6c57e, 0x87b6f2, 0xd99bda, 0x86c2b9, 0xd7e3df,
        0x84968f, 0xff9791, 0xa6efb3, 0xffdc93, 0xa9ceff, 0xf4bced, 0xa2e6db, 0xffffff
    ) else listOf(
        0x273632, 0xa43230, 0x2a6948, 0x805400, 0x27569a, 0x813a78, 0x00696b, 0x505d59,
        0x606d6a, 0xbf3932, 0x1d783f, 0x936200, 0x3366bf, 0xa14c91, 0x00777b, 0x16211d
    )
    val ansi = ansiRgb.map { Color(it or 0xff000000.toInt()) }

    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        background = paper, onBackground = ink, surface = surface, onSurface = ink,
        surfaceVariant = bubble, onSurfaceVariant = ink2, surfaceContainer = surface,
        surfaceContainerLowest = side, surfaceContainerLow = paper, surfaceContainerHigh = bubble,
        surfaceContainerHighest = bubble, surfaceBright = surface, surfaceDim = side,
        surfaceTint = Color.Transparent, primary = riverText, onPrimary = paper,
        primaryContainer = river, onPrimaryContainer = riverInk, inversePrimary = riverInk,
        secondary = ink2, onSecondary = paper, secondaryContainer = bubble, onSecondaryContainer = ink,
        tertiary = riverText, onTertiary = paper, tertiaryContainer = side, onTertiaryContainer = ink,
        error = bad, onError = paper, errorContainer = bad.copy(.08f).compositeOver(paper),
        onErrorContainer = bad, outline = ink3, outlineVariant = line, scrim = mask,
        inverseSurface = ink, inverseOnSurface = paper
    )
}

private val Day = KittyColors(false)
private val Night = KittyColors(true)
private val LocalKitty = staticCompositionLocalOf { Day }
object Kitty {
    val colors: KittyColors @Composable get() = LocalKitty.current
    val dark: Boolean @Composable get() = colors.dark
}

object ShellStyle {
    val line = 1.dp
    val gutter = 20.dp
    val headerInset = 8.dp
    val headerGap = 10.dp
    val headerTarget = 34.dp
    val headerCompact = 40.dp
    val menuIcon = 22.dp
    val menuStroke = 1.8f
    val statusSize = 6.dp
    val statusGap = 5.dp
    const val maxTitle = .60f
    val defaultText = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 26.4.sp,
        letterSpacing = 0.sp, platformStyle = PlatformTextStyle(includeFontPadding = false))
    val title = defaultText.copy(fontSize = 13.5.sp, lineHeight = 17.55.sp, letterSpacing = .06.em)
    val status = defaultText.copy(fontSize = 11.sp, lineHeight = 13.75.sp)
    val action = defaultText.copy(fontSize = 13.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
    val actionShape = RoundedCornerShape(9.dp)
    val actionInset = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
    val panelShape = RoundedCornerShape(16.dp)
    val panelInset = 16.dp
    val panelGap = 12.dp
    val panelWidth = 440.dp
    val panelTitle = defaultText.copy(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    val panelText = defaultText.copy(fontSize = 14.sp, lineHeight = 21.sp)
    val editorText = defaultText.copy(fontSize = 15.sp, lineHeight = 24.sp)
    val editorHeight = 240.dp
    val editorShape = RoundedCornerShape(10.dp)
    val editorInset = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    val menuShape = RoundedCornerShape(18.dp)
    const val menuMs = 140
    val menuShift = 4.dp
    val menuInset = 6.dp
    val headerSlot = gutter - menuInset
    val menuWidth = 120.dp
    val menuText = defaultText.copy(fontSize = 15.sp, lineHeight = 24.75.sp)
    val itemShape = RoundedCornerShape(12.dp)
    val itemX = 14.dp
    val itemY = 11.dp
    val compactY = 9.dp
    val itemGap = 12.dp
    // 加号 / 气泡 / 会话菜单的阴影，照网页 #bubble-menu：box-shadow 0 12px 32px -12px，#1D2B29 35%。
    val menuShadowColor = Color(0xff1d2b29)
    const val menuShadowAlpha = .35f
    val menuShadowY = 12.dp
    val menuShadowBlur = 32.dp
    val menuShadowSpread = 12.dp
    // 阴影能伸到卡片外约两个标准差那么远，卡片四周先让出这些出血，弹层窗口才不会把它裁掉。
    val menuBleedLeft = 20.dp
    val menuBleedTop = 8.dp
    val menuBleedRight = 20.dp
    val menuBleedBottom = 32.dp
    val drawerShadow = Shadow(40.dp, Color.Black.copy(.18f))
    const val drawerFraction = .84f
    val drawerWidth = 300.dp
    val drawerShort = 400.dp
    val drawerX = 12.dp
    val drawerIdentity = 30.dp
    // 与顶栏的 title/status 同字号：两行高度才会随同一套字体度量一起变化，分隔线保持等高。
    val drawerName = defaultText.copy(fontSize = 13.5.sp, lineHeight = 17.55.sp, letterSpacing = .08.em)
    val drawerHint = defaultText.copy(fontSize = 11.sp, lineHeight = 13.2.sp)
    val drawerRow = 40.dp
    val drawerIcon = 17.dp
    val drawerGear = 18.dp
    val drawerText = defaultText.copy(fontSize = 14.sp, lineHeight = 20.sp)
    val drawerRowGap = 2.dp
    val drawerActive = 3.dp
    val drawerVertical = 9.dp
    const val drawerMs = 260
    val drawerScrim = .35f
    val drawerSelected = .08f
    val disabled = .35f
    val pressed = .06f
    val errorFill = .08f
    val errorLine = .22f
}

@Composable
fun TataTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val palette = if (dark) Night else Day
    val type = remember { Typography(bodyLarge = ShellStyle.defaultText, bodyMedium = ShellStyle.panelText,
        titleMedium = ShellStyle.panelTitle, labelLarge = ShellStyle.action, labelSmall = ShellStyle.status) }
    CompositionLocalProvider(LocalKitty provides palette) {
        MaterialTheme(colorScheme = palette.scheme, typography = type) {
            CompositionLocalProvider(LocalContentColor provides palette.ink) { content() }
        }
    }
}

object TerminalStyle {
    val gridHorizontal = 8.dp
    val gridVertical = 4.dp
    val gridText = TextStyle(
        fontFamily = FontFamily.Monospace, fontSize = 13.sp, letterSpacing = 0.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )
    val keyBarHorizontal = 4.dp
    val keyBarVertical = 3.dp
    val keyGap = 3.dp
    val keyHeight = 44.dp
    // 随字体放大，为 Ctrl 和中文键帽保留宽度；整行放不下时可横滚。
    val keyMinWidth = 32.sp
    val keyRadius = 7.dp
    val keyShape = RoundedCornerShape(keyRadius)
    val keyText = TextStyle(
        fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 18.sp,
        fontWeight = FontWeight.Normal, letterSpacing = 0.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )
    val message = keyText.copy(fontSize = 12.5.sp, lineHeight = 20.sp)
    val messagePadding = 20.dp
    val messageGap = 8.dp
    val progressSize = 18.dp
    val progressStroke = 2.dp
    const val pressedAlpha = .07f
    val focusWidth = 2.dp
    val focusOffset = 2.dp
    val iconSize = 18.dp
    const val iconViewport = 24f
    const val iconStroke = 1.8f
    val arrow = Path().apply {
        moveTo(4f, 12f); lineTo(20f, 12f)
        moveTo(13f, 5f); lineTo(20f, 12f); lineTo(13f, 19f)
    }
    val arrowRotation = mapOf("←" to 180f, "↑" to -90f, "↓" to 90f, "→" to 0f)
}

object DeviceStyle {
    val maxWidth = 720.dp
    val horizontal = 20.dp
    val sectionGap = 12.dp
    val gap = 8.dp
    val smallGap = 6.dp
    val rowMinHeight = 60.dp
    val rowVertical = 10.dp
    val rowGap = 10.dp
    const val nameLines = 2
    val line = 1.dp
    val scanProgress = 2.dp
    val hint = TextStyle(
        fontFamily = FontFamily.SansSerif, fontSize = 12.5.sp, lineHeight = 20.sp,
        fontWeight = FontWeight.Normal, letterSpacing = 0.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )
    val heading = hint.copy(fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
    val name = hint.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
    val detail = hint.copy(fontSize = 11.5.sp, lineHeight = 16.sp)
    val errorShape = RoundedCornerShape(10.dp)
    val errorHorizontal = 12.dp
    val errorVertical = 8.dp
    const val errorFillAlpha = .08f
    const val errorLineAlpha = .22f
    val stopMinHeight = 48.dp
    val stopRadius = 9.dp
    val stopShape = RoundedCornerShape(stopRadius)
    const val pressedAlpha = .07f
    val focusWidth = 2.dp
    val focusOffset = 2.dp
    val iconSize = 18.dp
    const val iconViewport = 24f
    const val iconStroke = 1.8f
    val bluetooth = Path().apply {
        moveTo(6f, 6f); lineTo(17f, 17f); lineTo(12f, 22f)
        lineTo(12f, 2f); lineTo(17f, 7f); lineTo(6f, 18f)
    }
    val stop = Path().apply {
        addOval(androidx.compose.ui.geometry.Rect(2.5f, 2.5f, 21.5f, 21.5f))
        addRect(androidx.compose.ui.geometry.Rect(8.5f, 8.5f, 15.5f, 15.5f))
    }
}

object MessageStyle {
    val top = 16.dp
    val wideTop = 20.dp
    val fade = 18.dp
    val turnGap = 18.dp
    val bubbleGap = 4.dp
    val toolGap = 8.dp
    const val bubbleFraction = .85f
    val userMax = 560.dp
    val assistantMax = 600.dp
    val bubbleShape = RoundedCornerShape(18.dp)
    val bubbleX = 14.dp
    val bubbleY = 8.dp
    val body = ShellStyle.defaultText.copy(lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
        alignment = androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
        trim = androidx.compose.ui.text.style.LineHeightStyle.Trim.None))
    val userBody = body.copy(lineHeight = 25.6.sp)
    val empty = body.copy(fontSize = 20.sp, lineHeight = 32.sp, letterSpacing = .1.em)
    val quote = body.copy(fontSize = 12.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Light)
    val quoteX = 8.dp
    val quoteY = 2.dp
    val quoteShape = RoundedCornerShape(6.dp)
    val quoteLine = 2.dp
    const val quoteFill = .05f
    const val quoteEdge = .18f
    val icon = 18.dp
    val focusWidth = 2.dp
    val focusGap = 2.dp
    val jump = 38.dp
    val jumpGap = 8.dp
    val actionTop = 4.dp
    val actionShift = (-5).dp
    val actionSize = 26.dp
    val actionGap = 2.dp
    val actionIcon = 16.dp
    val actionShape = RoundedCornerShape(7.dp)
    val versionWidth = 22.dp
    val versionIcon = 14.dp
    val versionCount = 26.dp
    val time = body.copy(fontSize = 12.sp, lineHeight = 12.sp)
    val timeX = 6.dp
    const val actionAlpha = .8f
    const val feedbackMs = 1500L
    val dot = 6.dp
    val dotGap = 5.dp
    val dotY = 9.dp
    val dotRise = 4.dp
    const val pulseMs = 1100
    const val staggerMs = 150
    const val bounceFraction = .6f
    const val dotMin = .5f

    // Relative typography and spacing follow the body's scaled font size.
    const val paragraphEm = .7f
    const val indentEm = 1.5f
    const val markerGapEm = .375f
    const val itemEm = .2f
    const val listEm = .5f
    const val headingBeforeEm = .8f
    const val headingAfterEm = .15f
    const val ruleEm = 1f
    private fun scaled(factor: Float) = body.copy(fontSize = body.fontSize * factor,
        lineHeight = body.fontSize * factor * 1.45f)
    val title = scaled(1.08f).copy(fontWeight = FontWeight.Bold)
    val heading = scaled(1f).copy(fontWeight = FontWeight.Bold)
    val table = scaled(.92f)
    val cellX = 10.dp
    val cellY = 5.dp
    val code = body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.8.sp)
    val codeShape = RoundedCornerShape(10.dp)
    val codeX = 12.dp
    val codeY = 10.dp
    const val userCodeFill = .6f
    const val userInlineFill = .08f
    const val inlineEm = .86f
    val inlineRadius = 5.dp
    val inlineX = 5.dp
    val inlineY = 1.dp

    val fileMax = 230.dp
    val fileShape = RoundedCornerShape(12.dp)
    val filePad = 8.dp
    val fileEnd = 12.dp
    val fileGap = 9.dp
    val fileBadge = 34.dp
    val badgeShape = RoundedCornerShape(9.dp)
    const val badgeTint = .12f
    val filename = body.copy(fontSize = 13.sp, lineHeight = 16.9.sp, fontWeight = FontWeight.SemiBold)
    val fileInfo = body.copy(fontSize = 11.5.sp, lineHeight = 14.95.sp)
    const val imageFraction = .7f
    val imageMax = 260.dp
    val imageHeight = 320.dp
    val drawingHeight = 420.dp
    val imageRadius = 14.dp
    val imageShape = RoundedCornerShape(imageRadius)
    val placeholderX = 14.dp
    val placeholderY = 12.dp
    val placeholderGap = 9.dp
    val placeholderText = body.copy(fontSize = 13.sp, lineHeight = 19.sp)
    val dash = 4.dp
    val spinner = 14.dp
    val spinnerStroke = 2.dp
    const val spinnerMs = 900
    const val spinnerArc = 270f
    val sticker = 132.dp
    val stickerShape = RoundedCornerShape(12.dp)
    val stickerError = body.copy(fontSize = 12.5.sp, lineHeight = 17.5.sp)
    const val pulseMin = .03f
    const val pulseMax = .08f
    const val maskAlpha = .72f
    val viewerInset = 20.dp
    val viewerShape = RoundedCornerShape(10.dp)
    val closeIcon = 22.dp

    val summary = body.copy(fontSize = 14.sp, lineHeight = 21.sp)
    val summaryY = 2.dp
    val summaryGap = 5.dp
    val summaryIcon = 14.dp
    val toolSpinner = 12.dp
    val toolStroke = 1.6.dp
    const val toolMs = 800
    const val expandMs = 150
    const val summaryRotation = 180f
    const val stepRotation = 90f
    val groupTop = 6.dp
    const val groupFill = .45f
    val groupShape = RoundedCornerShape(12.dp)
    val stepHeight = 40.dp
    val stepX = 12.dp
    val stepY = 8.dp
    val stepGap = 8.dp
    val step = body.copy(fontSize = 13.5.sp, lineHeight = 18.9.sp)
    const val keywordGapEm = .5f
    val stepIcon = 15.dp
    val statusIcon = 14.dp
    val stepArrow = 13.dp
    val detailStart = 35.dp
    val detailBottom = 10.dp
    val detailGap = 6.dp
    val outputShape = RoundedCornerShape(8.dp)
    val outputX = 10.dp
    val outputY = 8.dp
    val outputMax = 200.dp
    val output = code.copy(fontSize = 12.sp, lineHeight = 18.6.sp)
    val detailLabel = output.copy(fontFamily = FontFamily.SansSerif)
    val screenWidth = 360.dp
    val screenHeight = 160.dp
    val previewWidth = 320.dp
    val previewHeight = 140.dp
    val previewShape = RoundedCornerShape(10.dp)

    // 助手要密钥时聊天里的小卡片（网页 .secret-card）。行高照网页继承的 1.65 倍。
    val secretMax = 360.dp
    val secretShape = RoundedCornerShape(14.dp)
    val secretX = 14.dp
    val secretY = 12.dp
    val secretIcon = 17.dp
    val secretHeadGap = 8.dp
    val secretTitle = body.copy(fontWeight = FontWeight.Bold)
    val secretNote = body.copy(fontSize = 13.sp, lineHeight = 21.45.sp)
    val secretNoteTop = 6.dp
    val secretFormTop = 10.dp
    val secretFormGap = 6.dp
    val secretFieldShape = RoundedCornerShape(8.dp)
    val secretFieldX = 10.dp
    val secretFieldY = 7.dp
    val secretField = body.copy(fontSize = 14.sp, lineHeight = 23.1.sp)
    val secretButtonShape = RoundedCornerShape(8.dp)
    val secretButtonX = 12.dp
    val secretButtonY = 7.dp
    val secretButton = body.copy(fontSize = 13.sp, lineHeight = 15.6.sp)
    const val secretSending = .6f
    val secretStatus = body.copy(fontSize = 12.sp, lineHeight = 19.8.sp)
    val secretStatusTop = 8.dp
    val secretSavedTop = 6.dp
}

// 「MCP 与保险柜」管理页：盖在当前页上的卡片，尺寸和字照网页 #vault-panel 与 .vp-*；行高照网页继承的 1.65 倍。
object VaultStyle {
    const val scrim = .45f
    val margin = 16.dp
    val width = 520.dp
    const val height = .86f
    val shape = RoundedCornerShape(14.dp)
    val topX = 14.dp
    val topY = 12.dp
    val title = ShellStyle.defaultText.copy(fontWeight = FontWeight.Bold)
    val closeSlot = ChatStyle.quoteClose
    val closeIcon = 13.dp
    val bodyX = 14.dp
    val bodyTop = 4.dp
    val bodyBottom = 14.dp
    val heading = ShellStyle.defaultText.copy(fontSize = 13.sp, lineHeight = 21.45.sp, fontWeight = FontWeight.SemiBold)
    val headingTop = 14.dp
    val headingBottom = 6.dp
    val rowY = 7.dp
    val rowGap = 6.dp
    val name = ShellStyle.defaultText.copy(fontWeight = FontWeight.Bold)
    val small = ShellStyle.defaultText.copy(fontSize = 12.sp, lineHeight = 19.8.sp)
    val empty = ShellStyle.defaultText.copy(fontSize = 13.sp, lineHeight = 21.45.sp)
    val itemShape = RoundedCornerShape(7.dp)
    val itemX = 9.dp
    val itemY = 4.dp
    val addTop = 8.dp
    val addGap = 6.dp
    val fieldMin = 140.dp
    val fieldShape = RoundedCornerShape(8.dp)
    val fieldX = 9.dp
    val fieldY = 7.dp
    val field = ShellStyle.defaultText.copy(fontSize = 13.sp, lineHeight = 21.45.sp)
    val addShape = RoundedCornerShape(8.dp)
    val addX = 12.dp
    val addY = 7.dp
    val pickIcon = 14.dp
    val msgTop = 8.dp
}

object ChatStyle {
    private fun type(size: Double, line: Double, weight: FontWeight = FontWeight.Normal, tracking: Float = 0f) =
        TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = weight, fontSize = size.sp,
            lineHeight = line.sp, letterSpacing = tracking.em, platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                alignment = androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                trim = androidx.compose.ui.text.style.LineHeightStyle.Trim.None))

    val wideAt = 721.dp
    val columnMax = 720.dp
    val gutter = 20.dp
    val phoneBottom = 16.dp
    val wideBottom = 14.dp
    val safeGap = 10.dp
    val phoneClearance = 22.dp
    val wideClearance = 28.dp
    val line = 1.dp
    val headerAction = 44.dp
    val headerIcon = 21.dp
    val loading = 24.dp
    val progressLine = 2.dp
    val emptyText = type(20.0, 32.0, tracking = .1f)
    val statusText = type(12.5, 20.0)
    val statusGap = 12.dp
    val statusPad = 8.dp
    val statusShape = RoundedCornerShape(10.dp)
    const val errorFill = .08f
    const val errorLine = .22f
    const val disabled = .35f
    val focusStroke = 2.dp
    val focusOffset = 2.dp
    val previewWidth = 390.dp
    val previewHeight = 844.dp

    val loginMargin = 24.dp
    val loginWidth = 300.dp
    val loginGap = 12.dp
    val loginLogo = 88.dp
    val logoExtra = 6.dp
    val loginTitle = type(34.0, 40.8, tracking = .25f)
    val taglineGap = loginGap - 4.dp
    val taglineExtra = 18.dp
    val tagline = type(15.0, 21.0)
    val loginError = type(13.0, 20.0)
    val loginShape = RoundedCornerShape(12.dp)
    val loginY = 12.dp
    val loginX = 14.dp
    val loginAction = type(16.0, 24.0, FontWeight.SemiBold)

    val input = type(16.0, 24.0)
    val inputRadius = 24.dp
    val inputShape = RoundedCornerShape(inputRadius)
    val inputShadow = androidx.compose.ui.graphics.shadow.Shadow(radius = 28.dp, spread = (-12).dp,
        color = Color(0xff1d2b29).copy(alpha = .28f), offset = DpOffset(0.dp, 8.dp))
    val inputPad = 6.dp
    val inputGap = 6.dp
    val inputMin = 36.dp
    val inputMax = 168.dp
    val button = 36.dp
    val sendIcon = 18.dp
    val stopIcon = 16.dp
    val plusIcon = 20.dp
    const val plusStroke = 2f
    const val arrowStroke = 2.2f
    const val iconStroke = 1.8f
    const val iconGrid = 24f
    const val focusMs = 150
    const val plusMs = 180
    const val plusAngle = 45f
    val menuMin = 168.dp
    val menuLeft = (-6).dp
    val menuAbove = 8.dp
    val menuAnchorY = ShellStyle.menuInset - menuAbove
    val menuIcon = 20.dp

    val quoteTop = 8.dp
    val quoteX = 10.dp
    val quotePad = 5.dp
    val quoteStart = 10.dp
    val quoteShape = RoundedCornerShape(12.dp)
    val quoteGap = 8.dp
    const val quoteFill = .05f
    val quoteText = type(13.0, 18.2, FontWeight.Light)
    val quoteIcon = 15.dp
    val quoteThumb = 24.dp
    val quoteThumbShape = RoundedCornerShape(5.dp)
    val quoteClose = 24.dp
    val quoteCloseIcon = 13.dp

    val stripPad = 12.dp
    val stripAfterQuote = 10.dp
    val stripBottom = 2.dp
    val stripGap = 10.dp
    val photoSize = 64.dp
    val attachmentShape = RoundedCornerShape(12.dp)
    val removeButton = 20.dp
    val removeIcon = 11.dp
    val removeOffset = 6.dp
    val removeRing = 2.dp
    val fileMax = 230.dp
    val filePad = 8.dp
    val fileEnd = 12.dp
    val fileGap = 9.dp
    val fileBadge = 34.dp
    val fileBadgeShape = RoundedCornerShape(9.dp)
    const val fileTint = .12f
    val fileIcon = 18.dp
    val fileName = type(13.0, 16.9, FontWeight.SemiBold)
    val fileSize = type(11.5, 14.95)
}
