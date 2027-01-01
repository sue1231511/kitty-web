package app.kitty.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class MessageRenderTest {
    private lateinit var originalConfig: ServerConfig

    @Before fun setUp() {
        originalConfig = AppConfig.current
        AppConfig.current = ServerConfig(assistantName = "小岚", userName = "小禾", callToolName = "call_test")
    }

    @After fun tearDown() {
        AppConfig.current = originalConfig
    }

    private fun block(type: String) = JSONObject().put("type", type)
    private fun text(s: String) = block("text").put("text", s)
    private fun message(role: String, vararg blocks: JSONObject): JSONObject {
        val content = JSONArray()
        blocks.forEach { content.put(it) }
        return JSONObject().put("role", role).put("content", content)
    }
    private fun use(id: String, name: String = "run_shell") = block("tool_use").put("id", id).put("name", name)
    private fun result(id: String, output: Any) = block("tool_result").put("tool_use_id", id).put("content", output)

    @Test fun blankLinesRespectFencesListAndHeading() {
        val raw = "开头\r\n\r\n---\r\n\r\n# 一\n\n第一段\n\n2、甲\n\n3）乙\n\n```kt\na\n\nb\n```\n\n最后"
        assertEquals(listOf("开头", "# 一\n\n第一段", "2、甲\n\n3）乙", "```kt\na\n\nb\n```", "最后"), splitMessageChunks(raw))
        assertEquals(listOf("前", "```js\n1\n\n2"), splitMessageChunks("前\n\n```js\n1\n\n2"))
        assertEquals(listOf("**标题**：\n\n说明"), splitMessageChunks("**标题**：\n\n说明"))
        assertTrue(splitMessageChunks("\n---\n").isEmpty())
    }

    @Test fun richBlocksIncludeTablesContinuationAndCode() {
        val blocks = markdownBlocks("## 小标题 ##\n3. 甲\n  续文\n\n4. 乙\n|名称|数据|\n|:---|---:|\n|1|**2**|\n```kt\nx\n\ny\n```")
        assertEquals(MdBlock.Paragraph("小标题", 2), blocks[0])
        assertEquals(MdBlock.Entry("3.", "甲\n续文"), blocks[1])
        assertEquals(MdBlock.Entry("4.", "乙"), blocks[2])
        assertEquals(MdBlock.Table(listOf(listOf("名称", "数据"), listOf("1", "**2**")), true), blocks[3])
        assertEquals(MdBlock.Code("x\n\ny"), blocks[4])
        assertEquals("粗体和代码（动作）", visibleMarkdown("**粗体**和`代码`（动作）"))
    }

    @Test fun quotesPreserveEditPrefixButNeverRequoteTheOldCitation() {
        val prefix = "> 引用：小岚说「原来的话」\n\n"
        val user = message("user", text("隐藏").put("ctx", true), block("image"), text(prefix + "第一行\n**第二行**"), text("尾段"))
        assertEquals(prefix, existingQuotePrefix(user))
        assertEquals("第一行\n**第二行**\n\n尾段", editableText(user))
        val turn = messageTurns(listOf(user)).single()
        val selected = turn.bubbles[1].piece
        assertEquals(MessagePiece.Text("第一行\n**第二行**", "小岚：原来的话"), selected)
        assertEquals("> 引用：小禾说「第一行 第二行」\n\n", quoteText(user.selectedBubble(selected)))
        assertEquals("> 引用：小禾说「[图片]」\n\n", quoteText(user))
        assertEquals("第一行\n**第二行**\n\n尾段", turn.copyText())
        val old = message("user", text("> 引用：小禾说「旧版」\n正文"))
        assertEquals("> 引用：小禾说「旧版」\n", existingQuotePrefix(old))
        assertEquals("正文", editableText(old))
    }

    @Test fun newQuotesUseCurrentNamesWithoutRewritingHistory() {
        val prefix = "> 引用：小岚说「原文」\n\n"
        val user = message("user", text(prefix + "回复"))
        val reply = message("assistant", text("答复"))
        assertEquals("> 引用：小禾说「回复」\n\n", quoteText(user))
        assertEquals("> 引用：小岚说「答复」\n\n", quoteText(reply))
        AppConfig.current = ServerConfig()
        assertEquals("> 引用：我说「回复」\n\n", quoteText(user))
        assertEquals("> 引用：助手说「答复」\n\n", quoteText(reply))
        assertEquals(prefix, existingQuotePrefix(user))
    }

    @Test fun assistantQuotesAreParsedPerBubbleAndRepliesUseOnlyTheSelectedBody() {
        val inline = "正文中间\n> 引用：小禾说「不是段首」\n继续"
        val reply = message("assistant", text("> 引用：小禾说「第一句」\n答一\n\n$inline\n\n> 引用：小禾说「第二句」\n**答二**\n下一行"))
        val bubbles = messageTurns(listOf(reply)).single().bubbles
        assertEquals(listOf(
            MessagePiece.Text("答一", "小禾：第一句"),
            MessagePiece.Text(inline),
            MessagePiece.Text("**答二**\n下一行", "小禾：第二句")
        ), bubbles.map { it.piece })
        val selected = bubbles.last()
        assertEquals("> 引用：小岚说「答二 下一行」\n\n", quoteText(selected.source.selectedBubble(selected.piece)))
        assertEquals("> 引用：小岚说「答一」\n\n", quoteText(reply))
    }

    @Test fun standaloneAssistantQuoteJoinsOnlyTheNextParagraph() {
        val quote = "> 引用：小禾说「原话」"
        val raw = "$quote\n\n小岚的回答\n\n下一段\n\n$quote"
        val expected = listOf(MessagePiece.Text("小岚的回答", "小禾：原话"),
            MessagePiece.Text("下一段"), MessagePiece.Text("", "小禾：原话"))
        for (live in listOf(true, false)) {
            val reply = message("assistant", text(raw)).put("live", live)
            assertEquals(expected, messageTurns(listOf(reply)).single().bubbles.map { it.piece })
        }
        val tooLong = "> 引用：${"甲".repeat(13)}说「原话」"
        assertEquals(listOf(tooLong, "正文"), splitMessageChunks("$tooLong\n\n正文"))
    }

    @Test fun streamingAssistantQuoteBecomesTheSameBubbleAsHistory() {
        val partial = "> 引用：小禾说「原话"
        fun live(s: String) = message("assistant", text("开头\n\n$s")).put("live", true)
        val draft = messageTurns(listOf(live(partial)))
        assertEquals(MessagePiece.Text(partial), draft.single().bubbles.last().piece)
        val closed = messageTurns(listOf(live("$partial」")), draft)
        val quoteOnly = closed.single().bubbles.last()
        assertEquals(MessagePiece.Text("", "小禾：原话"), quoteOnly.piece)
        assertEquals("", quoteText(quoteOnly.source.selectedBubble(quoteOnly.piece)))
        val stream = messageTurns(listOf(live("$partial」\n正文")), closed)
        val saved = message("assistant", text("开头\n\n$partial」\n正文"))
        val history = messageTurns(listOf(saved), stream)
        val expected = listOf(MessagePiece.Text("开头"), MessagePiece.Text("正文", "小禾：原话"))
        assertEquals(expected, stream.single().bubbles.map { it.piece })
        assertEquals(expected, history.single().bubbles.map { it.piece })
    }

    @Test fun oneBubbleIsNotTheWholeAssistantTurn() {
        val reply = message("assistant", text("一\n\n二\n三")).put("id", 23L)
        val turn = messageTurns(listOf(reply)).single()
        val selected = reply.selectedBubble(turn.bubbles.last().piece)
        assertEquals(23L, selected.getLong("id"))
        assertEquals("> 引用：小岚说「二 三」\n\n", quoteText(selected))
        assertEquals("> 引用：小岚说「一」\n\n", quoteText(reply))
        assertEquals("> 引用：小岚说「${"词".repeat(200)}…」\n\n", quoteText(message("assistant", text("词".repeat(201)))))
        assertEquals("", quoteText(message("user", text("隐藏").put("ctx", true))))
    }

    @Test fun toolGroupingMatchesCrossMessageAndInlineResultsById() {
        val a = message("assistant", use("a"), use("b"), use("c", "send_sticker")).put("id", 8)
        val b = message("user", result("b", "失败").put("is_error", true),
            result("a", JSONArray().put(text("out")).put(block("image")).put(text("done"))), text("私有").put("ctx", true))
        val c = message("assistant", use("d"), result("d", "本轮"), text("答复"), use("e")).put("live", true)
        val turn = messageTurns(listOf(a, b, c)).single()
        assertSame(a, turn.first)
        assertSame(a, turn.actionTarget(turn.bubbles[1]))
        assertEquals(3, turn.bubbles.size)
        val group = (turn.bubbles.first().piece as MessagePiece.Tools).steps
        assertEquals(listOf("out\ndone", "失败", "本轮"), group.map { toolResultText(it.result) })
        assertTrue(group[1].failed)
        assertFalse(group[2].pending)
        assertTrue((turn.bubbles.last().piece as MessagePiece.Tools).steps.single().pending)
        assertEquals("答复", turn.copyText())
    }

    @Test fun callToolChangesInvalidateCachedHistoryAndBlankNamesRemainVisible() {
        val tools = message("assistant", use("a", "call_test"), use("b", "call_other"),
            use("c", ""), use("d", " "), use("e", "draw_image"), use("f", "send_sticker"), use("g", "vault_request"))
        val history = listOf(tools, message("user", text("问题")), message("assistant", text("答复")))
        fun names(turns: List<MessageTurn>) = (turns.first().bubbles.single().piece as MessagePiece.Tools).steps.map { it.name }
        val before = messageTurns(history)
        assertEquals(listOf("call_other", "", " "), names(before))
        assertSame(before.first(), messageTurns(history, before).first())
        AppConfig.current = ServerConfig(callToolName = "call_other")
        val changed = messageTurns(history, before)
        assertEquals(listOf("call_test", "", " "), names(changed))
        for (blank in listOf("", " ")) {
            AppConfig.current = ServerConfig(callToolName = blank)
            assertEquals(listOf("call_test", "call_other", "", " "), names(messageTurns(history, changed)))
        }
    }

    @Test fun ordinaryBrowserDetailsKeepParametersAndMixedResults() {
        val input = JSONObject().put("device", "手机").put("text", "查 2026 年天气").put("selector", "#search")
            .put("url", "https://example.com/news/2026?q=spring").put("task", "查询天气").put("value", "上海")
        val output = JSONArray().put(text("已完成")).put(block("image")).put(text("2026 年春季"))
        for (name in listOf("type", "browser_type", "browser_click", "select_option", "open_url", "browser_task")) {
            val step = MessageStep(use("a", name).put("input", input), result("a", output), false)
            val details = step.detailText()
            val shown = JSONObject(details.input)
            input.keys().forEach { assertEquals(input.get(it), shown.get(it)) }
            assertEquals("已完成\n2026 年春季", details.output)
        }
        val pending = MessageStep(use("a", "click").put("input", input), null, true)
        assertEquals("", pending.detailText().output)
        val done = pending.copy(result = result("a", JSONObject().put("title", "新闻")))
        assertEquals("新闻", JSONObject(done.detailText().output).getString("title"))
    }

    @Test fun serverConfigurationIsAStepWithTheKeyName() {
        val input = JSONObject().put("name", "notes").put("secret", "notes-key").put("secret_value", "fixture-value")
        val turn = messageTurns(listOf(message("assistant", use("s", "mcp_add_server").put("input", input)))).single()
        val step = (turn.bubbles.single().piece as MessagePiece.Tools).steps.single()
        assertEquals("notes-key", JSONObject(step.detailText().input).getString("secret"))
        assertEquals(input.toString(2), step.detailText().input)
    }

    @Test fun stepDetailsPreserveAllFieldsRegardlessOfNamesAndUiFlags() {
        val nested = JSONArray().put(JSONObject().put("token", "fixture-token").put("code", 123456))
        val input = JSONObject().put("options", nested).put("url", "https://example.invalid/?key=example")
            .put("selector", "#password").put("text", "验证码格式说明")
        val output = JSONObject().put("session", "fixture").put("key", "value").put("options", nested)
        val expected = ToolDetailText(input.toString(2), output.toString(2))
        for (name in listOf("browser_type", "type", "browser_task", "mcp_call", "run_shell")) {
            val call = use("a", name).put("input", input).put("ui", JSONObject().put("sensitive", true))
            val reply = result("a", output).put("masked", true)
            assertEquals(expected, MessageStep(call, reply, false).detailText())
        }
    }

    @Test fun multilineOutputAndErrorsPreserveOriginalText() {
        val out = "密码规则：\r\n\n  token 数量 123456\n验证码说明\n完成\n"
        val call = use("a", "read_page").put("input", "key=example")
        for (failed in listOf(false, true)) {
            val step = MessageStep(call, result("a", out).put("is_error", failed), false)
            assertEquals(ToolDetailText("key=example", out), step.detailText())
        }
    }

    @Test fun pendingToolCanCompleteInsideTheNextUserTextMessage() {
        val user = message("user", text("问题")).put("id", 1)
        val reply = message("assistant", use("a")).put("live", true)
        val first = messageTurns(listOf(user, reply))
        val merged = message("user", result("a", "输出"), text("下一句")).put("live", true)
        val later = messageTurns(listOf(user, reply, merged), first)
        assertEquals(3, later.size)
        val step = (later[1].bubbles.single().piece as MessagePiece.Tools).steps.single()
        assertEquals("输出", toolResultText(step.result))
        assertTrue(later.last().user)
        assertEquals("下一句", later.last().copyText())
    }

    @Test fun userMessagesSentLaterJoinTheSameGroup() {
        val one = message("user", text("想想")).put("id", 1).put("created_at", 1000L)
        val first = messageTurns(listOf(one))
        val two = message("user", block("image"), text("> 引用：小岚说「旧话」\n\n这张图")).put("id", 2).put("created_at", 2000L)
        val three = message("user", text("为什么")).put("id", 3).put("created_at", 3000L)
        val later = messageTurns(listOf(one, two, three), messageTurns(listOf(one, two), first))
        assertEquals(1, later.size)
        assertEquals(3, later.single().messages.size)
        val turn = later.single()
        assertEquals(messageTurns(listOf(one, two, three)), later)
        assertTrue(turn.user)
        assertSame(one, turn.first)
        assertEquals(3000L, turn.timestamp)
        assertEquals("想想\n\n这张图\n\n为什么", turn.copyText())
        assertSame(three, turn.actionTarget())
        assertEquals(listOf(one, two, two, three), turn.bubbles.map { turn.actionTarget(it) })
        val selected = turn.bubbles[2]
        assertEquals("> 引用：小禾说「这张图」\n\n", quoteText(selected.source.selectedBubble(selected.piece)))
    }

    @Test fun callsAndToolResultsSeparateUserGroupsEvenWhenTheToolIsHidden() {
        fun call(direction: String) = message("user", text("记录").put("ctx", true)
            .put("call", JSONObject().put("dir", direction)))
        val before = message("user", text("甲"))
        val after = message("user", text("乙"))
        val turns = messageTurns(listOf(before, call("out"), call("in"), after,
            message("assistant", use("a", "call_test")), message("user", result("a", "完成")),
            message("user", block("image")), message("user", text("丙"))))
        assertEquals(listOf(true, true, false, true, false, true), turns.map { it.user })
        assertEquals(listOf(false, true, true, false, false, false), turns.map { it.call })
        assertTrue(turns[1].bubbles.single().piece is MessagePiece.Call)
        assertTrue(turns[2].bubbles.single().piece is MessagePiece.Call)
        assertEquals(2, turns[4].messages.size)
        assertTrue(turns[4].bubbles.isEmpty())
        assertEquals(2, turns.last().bubbles.size)
        assertEquals(listOf(turns[0], turns[3], turns[5]),
            threadRows(turns, false).filter { it.bubble < 0 }.map { it.turn })
    }

    @Test fun versionChangeCanExtendOrTruncateAnEarlierUserGroup() {
        val a = message("user", text("甲"))
        val b = message("user", text("乙"))
        val c = message("user", text("丙"))
        val old = messageTurns(listOf(a, b, message("assistant", text("旧回复")), c))
        val joined = messageTurns(listOf(a, b, c), old)
        assertEquals(listOf(a, b, c), joined.single().messages)
        assertEquals(listOf(a), messageTurns(listOf(a), joined).single().messages)
    }

    @Test fun streamingAndHistoryUseSameSplittingAndNoStaleTail() {
        val one = message("user", text("问\n\n题")).put("id", 1)
        val draft = message("assistant", text("甲")).put("live", true)
        val before = messageTurns(listOf(one, draft))
        assertEquals(1, before.first().bubbles.size)
        val next = message("assistant", text("甲\n\n乙")).put("live", true)
        val stream = messageTurns(listOf(one, next), before)
        val saved = message("assistant", text("甲\n\n乙")).put("id", 2)
        val history = messageTurns(listOf(one, saved), stream)
        assertEquals(2, stream.last().bubbles.size)
        assertEquals(history.last().bubbles.map { it.piece }, stream.last().bubbles.map { it.piece })
        assertEquals(listOf(one), messageTurns(listOf(one), history).single().messages)
    }

    @Test fun mediaRoutesStayLocalAndQuotesUseDescriptions() {
        val sticker = block("sticker").put("id", "D001").put("desc", "趴着")
        val drawing = block("gen_image").put("id", "abc-123").put("title", "海").put("prompt", "晨光\n  港口")
        assertEquals("/api/sticker/D001", mediaRoute(sticker))
        assertEquals("/api/media/abc-123.jpg", mediaRoute(drawing))
        assertNull(mediaRoute(block("sticker").put("id", "../other")))
        assertNull(mediaRoute(block("image").put("url", "https://example.invalid")))
        assertEquals("> 引用：小岚说「[表情包：趴着]」\n\n", quoteText(message("assistant", sticker)))
        assertEquals("> 引用：小岚说「[你画的图《海》：晨光 港口]」\n\n", quoteText(message("assistant", drawing)))
        assertEquals("> 引用：小禾说「[文件：说明.txt]」\n\n", quoteText(message("user", text("【文件：说明.txt】\n```\n内容\n```"))))
    }

    @Test fun timestampsUseOriginalMillisecondUnits() {
        assertEquals("刚刚", relativeTime(0, 59999))
        assertEquals("1 分钟前", relativeTime(0, 60000))
        assertEquals("3 小时前", relativeTime(0, 10800000))
        assertEquals("2 天前", relativeTime(0, 172800000))
    }
}

