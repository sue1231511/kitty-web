package app.kitty.chat

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal class ChatModel private constructor(app: Application) : AndroidViewModel(app) {
    companion object {
        private var instance: ChatModel? = null
        // Activity 与系统恢复任务都在主线程进来，不能各自读写同一份队列。
        fun shared(app: Application) = instance ?: ChatModel(app).also { instance = it }
        fun callUpdated(client: KittyApi) {
            instance?.takeIf { it.api?.base == client.base && it.api?.token == client.token }?.requestSync()
        }
    }
    private val vault = ChatVault(app)
    private val cache = ChatCache(app)
    private var cacheWrite: Job? = null
    private var showingCache by mutableStateOf(false)
    val chatVisible get() = authenticated || showingCache
    var savingMessage by mutableStateOf(false); private set
    var hasOlder by mutableStateOf(false); private set
    var loadingOlder by mutableStateOf(false); private set
    private var olderJob: Job? = null
    var server by mutableStateOf(vault.server)
    var api by mutableStateOf<KittyApi?>(null); private set
    var authenticated by mutableStateOf(false); private set
    var loading by mutableStateOf(true); private set
    var notice by mutableStateOf("")
    var sessions by mutableStateOf(emptyList<Conversation>()); private set
    var sid by mutableStateOf<String?>(null); private set
    var editing by mutableStateOf<JSONObject?>(null); private set
    var draft by mutableStateOf(""); private set
    var attachments by mutableStateOf(emptyList<Attachment>())
    var processing by mutableStateOf(false)
    var quote by mutableStateOf("")
    // 这两个一变就重新掂量：连接循环要不要留着、要不要挂前台服务（见 updateConnection）。
    private var busyState by mutableStateOf(false)
    /** 本机正等着 /api/chat 的回复。 */
    var busy: Boolean
        get() = busyState
        private set(value) { busyState = value; updateConnection() }
    private var remoteState by mutableStateOf(false)
    /** 另一端（电脑 / 网页）正让助手回复。 */
    var remote: Boolean
        get() = remoteState
        private set(value) { remoteState = value; updateConnection() }
    var onlineComputers by mutableStateOf<Int?>(null); private set
    val online get() = onlineComputers?.let { it > 0 }
    var disconnected by mutableStateOf(false); private set
    var sidebar by mutableStateOf(false)
    /** 侧栏底部那枚钥匙点开的「MCP 与保险柜」管理页开没开。 */
    var vaultOpen by mutableStateOf(false)
    /** 保险柜接口：聊天里的填密钥卡片和管理页共用一份，一边存了另一边马上知道。跟着 api 走。 */
    var secrets by mutableStateOf<SecretVault?>(null); private set
    private var path by mutableStateOf(emptyList<JSONObject>())
    private var extra by mutableStateOf(emptyList<JSONObject>())
    private var remoteText by mutableStateOf("")
    private var outbox: Outbox? = null
    private var deliveries by mutableStateOf(emptyList<Delivery>())
    private var writing: Deferred<Boolean>? = null
    private var sending by mutableStateOf<String?>(null)
    private var failed by mutableStateOf<Delivery?>(null)
    private var retryAt = 0L
    private var retryDelay = 0L
    private var jobActive = false
    private val draftJobs = mutableMapOf<String, Job>()
    private var sendJob: Job? = null
    private var timer: Job? = null
    // ---------- 连接循环 ----------
    private var loop: Job? = null
    private var inForeground = false
    @Volatile private var eventsUp = false
    // 本机那根流最近一次有动静（心跳也算）是什么时候，用来看它是不是卡死了。
    private var streaming = false
    @Volatile private var lastData = 0L
    private var idleCut = false
    private var inbox = SyncInbox()
    private var listJob: Job? = null
    private var listTarget: String? = null
    private var finishing = false
    private var liveReply: LiveReply? = null
    private val replying get() = busy || remote
    private var sig: String? = null
    private var listSig: String? = null
    private var revision = 0L
    @Volatile private var stopped = false
    private var firstOpen = true
    private val sessionDrafts = mutableMapOf<String, Pair<String, List<Attachment>>>()
    val queued get() = deliveries.isNotEmpty()
    val retryable get() = failed != null
    val locked get() = busy || queued || loading || processing || retryable
    val title get() = sessions.firstOrNull { it.id == sid }?.title ?: "新对话"
    val messages by derivedStateOf {
        path + extra + buildList {
            if (remoteText.isNotBlank()) add(localMessage("assistant", JSONArray().put(chatText(remoteText))))
            for (row in deliveries) if (row.out.cid != sending && row.session == sid && row.out.blocks.length() > 0 &&
                (row.receivedId == null || (path + extra).none { it.messageId("id") == row.receivedId }))
                add(localMessage("user", row.out.blocks).put("created_at", row.lastSend))
        }
    }

    fun changeServer(value: String) {
        if (api != null || loading) return
        server = value
        getApplication<KittyApplication>().config.select(value, typing = true)
    }

    private val restored = viewModelScope.launch {
        try {
            if (server.isBlank()) return@launch
            val base = serverAddress(server)
            val token = vault.load("token:$base")?.takeIf { it.isNotBlank() && it != "null" } ?: return@launch
            attach(KittyApi(base, token))
        } catch (e: Exception) { problem(e) } finally { loading = api != null }
    }

    private suspend fun attach(client: KittyApi) {
        val store = Outbox(getApplication(), vault, client.ownerKey())
        val (saved, snapshot) = coroutineScope {
            val pending = async(Dispatchers.IO) { store.load() }
            val cached = async { cache.load(store.owner) }
            pending.await() to cached.await()
        }
        outbox = store; deliveries = saved
        failed = saved.firstOrNull()?.takeIf { it.needsRetry }
        if (snapshot != null) {
            sessions = snapshot.sessions
            sid = if (saved.isNotEmpty()) saved.first().session else snapshot.sid
            if (snapshot.sid == sid) {
                path = snapshot.rows
                hasOlder = snapshot.hasMore
            }
            showingCache = true
        }
        api = client; secrets = SecretVault(client)
        updateConnection(startup = true)
        if (saved.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) { runCatching { OutboxJob.ensure(getApplication(), saved.first().due) } }
        }
    }

    // 提交和 ACK 共用严格有序的写链；较慢的附件写入不能覆盖较新的队列。
    private fun persist(rows: List<Delivery>, arm: Boolean = false): Deferred<Boolean> {
        val store = checkNotNull(outbox)
        val previous = writing
        deliveries = rows
        val write = viewModelScope.async {
            previous?.join()
            try {
                withContext(Dispatchers.IO) {
                    store.save(rows)
                    if (arm && rows.isNotEmpty()) runCatching { OutboxJob.arm(getApplication(), rows.first().due) }
                }
                true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (store === outbox) notice = "待发消息未能保存，请检查存储空间后重试"
                false
            }
        }
        writing = write
        updateConnection()
        return write
    }

    internal suspend fun resumeOutbox(): Boolean {
        restored.join()
        val owner = outbox ?: return false
        if (!queued) return writing?.await() == false
        jobActive = true
        try {
            updateConnection()
            while (outbox === owner && queued && !retryable) delay(500)
            val saved = writing?.await() != false
            return !saved || (queued && !retryable)
        } finally { jobActive = false; updateConnection() }
    }
    private fun problem(e: Exception) {
        if (e is CancellationException) throw e
        if (e is ApiError && e.status == 401 && api != null) { logout(expired = true); return }
        // 连接断了不弹红条：回来后由同步循环静默补拉（2026-12-26 用户）。没发出去的话另走重试条。
        if (e is IOException) return
        notice = when (e) {
            is ApiError -> e.message ?: "服务器请求失败"
            is IllegalArgumentException -> e.message ?: "请检查输入"
            else -> "没有完成这次操作，请检查网络和服务器地址后重试"
        }
    }

    fun login(password: String) {
        if (loading || api != null || password.isEmpty()) return
        loading = true
        notice = ""
        viewModelScope.launch {
            try {
                val base = serverAddress(server)
                vault.rememberServer(base)
                getApplication<KittyApplication>().config.select(base)
                val login = KittyApi(base).request("/api/login", "POST", JSONObject().put("password", password))
                val token = login.getString("token").also { check(it.isNotBlank() && it != "null") }
                vault.signIn(base, token)
                server = base
                val client = KittyApi(base, token)
                attach(client)
                authenticated = true
                getApplication<KittyApplication>().phoneLogin(client)
                // As on restoration, the root's single poll loop loads the initial path.
            } catch (e: IOException) {
                // 登录页没有别的地方能看出没连上，这一处照旧要说。
                notice = "连不上服务器，请检查网络和服务器地址后重试"
            } catch (e: Exception) { problem(e) } finally { loading = api != null }
        }
    }

    private suspend fun CoroutineScope.initialize(client: KittyApi) {
        val first = deliveries.firstOrNull()
        val target = if (first != null) first.session else sid
        val initial = fetchStartup(client, !authenticated, target, first != null, onPage = { id, page ->
            if (api === client) {
                sid = id
                showingCache = true
                applyPath(page)
            }
        }) {
            if (api === client && !authenticated) {
                authenticated = true
                getApplication<KittyApplication>().phoneLogin(client)
            }
        }
        if (api !== client) return
        restoreDraft()
        if (api !== client) return
        firstOpen = false
        showingCache = false
        loading = false
        rememberChat()
        val state = initial.sync
        val session = state?.optJSONObject("session")
        onlineComputers = state?.onlineComputerCount()
        remote = session?.optBoolean("streaming") == true && session.optString("sig") == sig
        remoteText = if (remote) session?.optString("live").orEmpty() else ""
        refreshList(client, state?.streamString("sessions_sig"), initial.list)
        if (initial.gone && first != null) {
            failed = first
            notice = "原会话已删除，待发消息未转到其他会话"
        } else if (queued) schedule()
        if (state == null || session?.optBoolean("gone") == true || sid != null && session?.optString("sig") != sig)
            inbox.request()
        updateConnection()
    }

    private fun rememberChat() {
        val store = outbox ?: return
        if (!authenticated || busy && sig == null) return
        val snapshot = CachedChat(sessions, sid, path.takeLast(PAGE_SIZE), hasOlder || path.size > PAGE_SIZE)
        cacheWrite?.cancel()
        cacheWrite = viewModelScope.launch {
            if (outbox === store) cache.save(store.owner, snapshot)
        }
    }

    fun logout(expired: Boolean = false) {
        val old = api ?: return
        getApplication<KittyApplication>().phoneLogout()
        val owner = outbox?.owner
        cacheWrite?.cancel()
        olderJob?.cancel(); loadingOlder = false; hasOlder = false
        showingCache = false; savingMessage = false
        authenticated = false
        api = null
        secrets = null; vaultOpen = false
        revision++
        loading = true
        timer?.cancel(); draftJobs.values.forEach { it.cancel() }; draftJobs.clear(); sendJob?.cancel()
        busy = false; remote = false; processing = false; sidebar = false
        sessions = emptyList(); sid = null; path = emptyList(); extra = emptyList()
        draft = ""; quote = ""; editing = null; attachments = emptyList(); sessionDrafts.clear()
        deliveries = emptyList(); failed = null; sending = null; outbox = null; writing = null
        retryAt = 0; retryDelay = 0; finishing = false; inbox = SyncInbox()
        listJob?.cancel(); listTarget = null
        sig = null; listSig = null; onlineComputers = null; remoteText = ""; disconnected = false; firstOpen = true
        notice = if (expired) "登录已过期，请重新进门" else "已退出"
        viewModelScope.launch {
            try {
                vault.signOut()
                if (owner != null) cache.clear(owner)
            } catch (_: Exception) { notice = "无法清除本地登录信息，请重试" }
            finally { loading = false }
            if (!expired) runCatching { old.request("/api/logout", "POST", JSONObject()) }
        }
    }

    private fun change(action: suspend (KittyApi) -> Unit) {
        val client = api ?: return
        if (!authenticated) return
        if (locked) { notice = "请先等当前操作结束，或停止回复"; return }
        revision++; loading = true; notice = ""
        viewModelScope.launch {
            try { action(client) } catch (e: Exception) { if (api === client) problem(e) }
            finally { if (api === client) { loading = false; inbox.request(); drainSync() } }
        }
    }

    fun open(id: String?) = change { client -> switchTo(client, id) }
    private suspend fun switchTo(client: KittyApi, id: String?) {
        val data = id?.let { client.request(pageUrl(it)) }
        if (api !== client) return
        sidebar = false
        val changed = id != sid
        if (changed) {
            saveDraft(0)
            sessionDrafts[draftKey()] = draft to attachments
            sid = id; draft = ""; quote = ""; attachments = emptyList(); editing = null
        }
        remote = false; remoteText = ""
        applyPath(data?.let(::MessagePath) ?: MessagePath(emptyList(), "0:0"))
        if (changed) restoreDraft()
        if (api === client) firstOpen = false
    }
    fun rename(item: Conversation, title: String) = change { c ->
        c.request("/api/sessions/${item.id}", "PATCH", JSONObject().put("title", title.trim().take(60)))
        if (api !== c) return@change
        val list = conversations(c.request("/api/sessions"))
        if (api === c) { sessions = list; rememberChat() }
    }
    fun delete(item: Conversation) = change { c ->
        c.request("/api/sessions/${item.id}", "DELETE")
        if (api !== c) return@change
        if (sid == item.id) switchTo(c, null)
        if (api !== c) return@change
        sessionDrafts.remove(draftKey(item.id))
        vault.storeDraft(draftKey(item.id), null, c.base)
        if (api === c) { sessions = sessions.filterNot { it.id == item.id }; rememberChat() }
    }
    fun select(id: Long) {
        if (remote) return
        change { c ->
            val session = sid ?: return@change
            val data = c.request("/api/sessions/$session/select?limit=$PAGE_SIZE", "POST", JSONObject().put("message_id", id))
            if (api === c) applyPath(data)
        }
    }
    private fun applyPath(data: JSONObject) = applyPath(MessagePath(data))
    private fun applyPath(data: MessagePath) {
        path = data.rows; sig = data.sig; hasOlder = data.hasMore
        finishing = false
        extra = emptyList()
        rememberChat()
    }

    fun loadOlder() {
        if (!authenticated || loading || busy || !hasOlder || loadingOlder) return
        val client = api ?: return
        val id = sid ?: return
        val anchor = path.firstOrNull()?.messageId("id") ?: return
        val version = revision
        loadingOlder = true
        olderJob = viewModelScope.launch {
            try {
                val more = client.request("${pageUrl(id)}&before=$anchor")
                if (client !== api || id != sid || version != revision || path.firstOrNull()?.messageId("id") != anchor) return@launch
                val combined = MessagePath(path, sig.orEmpty(), hasOlder).prepend(more)
                if (combined != null) {
                    path = combined.rows; hasOlder = combined.hasMore
                } else if (more.optBoolean("reset")) {
                    val latest = client.request(pageUrl(id))
                    if (client === api && id == sid && version == revision) applyPath(latest)
                } else hasOlder = false
            } catch (e: Exception) { if (api === client && sid == id) problem(e) }
            finally { if (api === client) loadingOlder = false }
        }
    }

    fun saveDraftOnLeave() {
        if (!loading && !firstOpen) saveDraft(0)
    }

    /** 应用回到前台或退到后台，在哪个页面都算。 */
    fun foreground(active: Boolean) {
        inForeground = active
        if (active) {
            // 后台恢复时系统可能暂拒启动前台服务，回前台补一次。
            if (authenticated) api?.let { getApplication<KittyApplication>().phoneLogin(it) }
            // 切回来时本机的流早就没动静了：当它断了，下面重新对账
            if (SystemClock.elapsedRealtime() - lastData > RESUME_STALL_MS) cut()
            // 不拆已有的推送；直接唤醒对账，不等下一次心跳或轮询。
            if (!firstOpen) inbox.request()
        }
        updateConnection()
    }

    // 前台时连着；助手回复期间退到后台也连着（前台服务托着），其余时候在后台就撒手。
    private fun updateConnection(startup: Boolean = false) {
        val client = api
        if (client != null && (startup || inForeground || replying || finishing || jobActive || (queued && !retryable))) {
            if (loop?.isActive != true) {
                loop = viewModelScope.launch(start = CoroutineStart.LAZY) { serve(client) }
                loop?.start()
            }
        } else {
            loop?.cancel()
            eventsUp = false
        }
        val app: Application = getApplication()
        if (needsHold(inForeground, replying, authenticated, queued && !retryable)) ReplyService.hold(app) else ReplyService.release(app)
    }

    // 轮询兜底和推送一起跑：推送连着时 15 秒问一次，没连上时照旧（平时 3 秒，另一边在写 0.8 秒）。
    private suspend fun serve(client: KittyApi) = coroutineScope {
        val queue = inbox
        var push: Job? = null
        var retries = 0
        try {
            while (isActive && api === client) {
                try {
                    if (firstOpen) {
                        loading = true
                        initialize(client)
                        ensureActive()
                        if (notice.startsWith("连不上服务器，正在重试")) notice = ""
                    }
                    if (push == null) push = launch { listen(client) }
                    val event = queue.next(pollDelay(eventsUp, remote))
                    if (loading) { queue.defer(); continue }
                    val watching = sid
                    val version = revision
                    queue.reconcile {
                        val data = event?.takeIf { it.id == watching && it.version == version }?.data
                            ?: client.request(syncUrl(watching))
                        if (client === api && watching == sid && version == revision) handleSync(client, watching, data)
                    }
                    if (api !== client) break
                    disconnected = false
                    retries = 0
                    updateConnection()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    ensureActive()
                    if (client !== api) break
                    if (e is ApiError && e.status == 401) { problem(e); break }
                    disconnected = true
                    if (firstOpen) notice = "连不上服务器，正在重试…（不用重新输密码）"
                    if (++retries >= 2 && !inForeground && !replying && !jobActive && (!queued || retryable)) {
                        finishing = false
                        break
                    }
                    delay(syncRetryDelay(retries))
                    if (!firstOpen) queue.request()
                }
            }
        } finally { push?.cancel() }
    }

    /** 常连 /api/events：断了或换了会话就重连（推送是按会话给的），连上先收一份最新的。 */
    private suspend fun listen(client: KittyApi) {
        var retries = 0
        while (currentCoroutineContext().isActive && api === client) {
            try {
                coroutineScope {
                    val watching = sid
                    val lastLine = AtomicLong(SystemClock.elapsedRealtime())
                    val link = launch {
                        client.events(watching, onOpen = {
                            lastLine.set(SystemClock.elapsedRealtime())
                            eventsUp = true; retries = 0
                        }, onLine = { lastLine.set(SystemClock.elapsedRealtime()) }) { data ->
                            if (client === api && sid == watching) {
                                if (busy && streaming && !stopped && !idleCut && watching != null)
                                    data.optJSONObject("session")?.let { liveReply?.push(it) }
                                inbox.push(SyncInbox.Push(watching, revision, data))
                            }
                        }
                    }
                    try {
                        while (link.isActive) {
                            delay(1000)
                            if (sid != watching || eventsStale(SystemClock.elapsedRealtime() - lastLine.get())) link.cancel()
                        }
                    } finally { eventsUp = false }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                eventsUp = false
                if (e is ApiError && e.status == 401) { problem(e); return }
            }
            delay(eventsDelay(retries++))
        }
    }

    private fun drainSync() = inbox.drain(loading || busy || editing != null)
    private fun requestSync() { inbox.defer(); drainSync() }

    private suspend fun handleSync(client: KittyApi, watching: String?, data: JSONObject) {
        val version = revision
        if (busy && streaming && !stopped && !idleCut && watching != null) {
            data.optJSONObject("session")?.let { liveReply?.push(it) }
        }
        if (busy || editing != null || loading) inbox.defer()
        applySync(client, data)
        if (api !== client || version != revision || sid != watching || loading || busy || editing != null) return
        val stamp = data.streamString("sessions_sig")
        if (stamp != listSig || listSig == null) refreshList(client, stamp)
    }

    // 列表单独加载，不能堵住 SSE 或历史；慢结果不覆盖别的账号、会话或后来的操作。
    private fun refreshList(client: KittyApi, stamp: String?, initial: Deferred<Result<JSONObject>>? = null) {
        if (initial == null && listJob?.isActive == true && listTarget == stamp) return
        listJob?.cancel()
        listTarget = stamp
        val version = revision
        val id = sid
        val previous = sessions.firstOrNull()?.id
        listJob = viewModelScope.launch {
            try {
                val data = initial?.await()?.getOrThrow() ?: client.request("/api/sessions")
                ensureActive()
                if (api !== client || revision != version || sid != id) return@launch
                val updated = conversations(data)
                sessions = updated
                listSig = data.streamString("sessions_sig") ?: stamp
                if (!busy) rememberChat()
                val latest = updated.firstOrNull()?.id
                if (initial == null && latest != null && latest != id && latest != previous && (id == previous || id == null) &&
                    !locked && !remote && draft.isBlank() && attachments.isEmpty() && quote.isEmpty() && !sidebar &&
                    editing == null) open(latest)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (api === client && e is ApiError && e.status == 401) problem(e)
            }
        }
    }

    /** 掐掉本机那根流：不是用户点的停止，也不提示；没确认的插话照旧留给重试条。 */
    private fun cut() {
        if (!streaming) return
        idleCut = true
        sendJob?.cancel()
    }
    /** 一份服务器状态（/api/sync 或推送来的都一样）：会话列表、这个会话的签名和正在写的字。 */
    private suspend fun applySync(c: KittyApi, data: JSONObject) {
        val version = revision
        val id = sid
        fun current() = version == revision && api === c && id == sid && !loading
        val session = data.optJSONObject("session")
        // 本机的流卡死了而服务器早写完：悄悄掐掉它，下面按最新记录对账，不提示
        if (session != null && streamStalled(streaming, stopped, session.optBoolean("gone"),
                session.optBoolean("streaming"), session.optString("sig") != sig,
                SystemClock.elapsedRealtime() - lastData)) cut()
        if (!current()) return
        onlineComputers = data.onlineComputerCount()
        if (id == null || editing != null) return
        if (session == null) throw IOException("缺少当前会话状态")
        if (busy) {
            val reply = liveReply ?: return
            if (!session.optBoolean("streaming") && !session.optBoolean("gone") && !stopped && !idleCut) {
                // 正常收尾直接用 finally 的对账；仅原流落后时才补取已经落库的短回复。
                delay(250)
                if (current() && liveReply === reply && !stopped && !idleCut) {
                    reply.catchUp(session) { parent ->
                        val saved = c.request("${pageUrl(id)}&after=$parent")
                        if (!current() || liveReply !== reply || stopped || idleCut) return@catchUp JSONObject()
                        saved
                    }
                }
            }
            return
        }
        if (session.optBoolean("gone")) {
            finishing = false
            timer?.cancel(); remote = false; remoteText = ""
            if (queued) {
                failed = deliveries.first(); updateConnection()
                notice = "原会话已删除，待发消息未转到其他会话"
                return
            }
            path = emptyList(); extra = emptyList(); sid = null; sig = null; quote = ""; editing = null
            hasOlder = false; rememberChat(); inbox.request()
            notice = "这个会话在另一边被删掉了"
            return
        }
        if (finishing || session.optString("sig") != sig) {
            val oldPath = path
            val expected = session.streamString("sig")?.takeUnless { it == sig }
            val updated = syncPath(id, oldPath, sig, expected, hasOlder) { c.request(it) }
            if (!current() || busy || editing != null) { if (api === c) requestSync(); return }
            val prepended = path.size - oldPath.size
            if (prepended > 0 && updated.rows.firstOrNull() === oldPath.firstOrNull()) {
                applyPath(updated.copy(rows = path.take(prepended) + updated.rows, hasMore = hasOlder))
            } else applyPath(updated)
            // 拉取期间可能已经存库或切了分支，不能把旧的临时文字再画一遍。
            if (updated.sig != session.optString("sig")) {
                remote = false; remoteText = ""
                return
            }
        }
        remote = session.optBoolean("streaming")
        remoteText = if (remote) session.optString("live") else ""
    }

    private fun draftKey(id: String? = sid) = "draft:${api?.base}:${id ?: "new"}"
    private suspend fun restoreDraft() {
        val client = api ?: return
        val key = draftKey()
        sessionDrafts.remove(key)?.let { draft = it.first; attachments = it.second; return }
        val stored = vault.load(key)?.let { JSONObject(it) } ?: return
        if (api !== client || key != draftKey()) return
        draft = stored.optString("input")
        if (queued) return
        val items = stored.optJSONArray("queue") ?: return
        if (items.length() == 0 && !stored.optBoolean("attachment")) return
        val text = List(items.length()) { items.getString(it) }
        if (stored.optBoolean("attachment")) {
            draft = (text + draft).filter(String::isNotBlank).joinToString("\n\n")
            notice = "上次未发完的文字已恢复，请重新选择附件"
        } else if (text.isNotEmpty()) {
            // 旧草稿没有绑定父节点，不能据当前路径猜测投递位置。
            draft = (text + draft).filter(String::isNotBlank).joinToString("\n\n")
            notice = "上次未确认的文字已恢复，请核对后再发"
        }
    }
    private fun saveDraft(wait: Long = 300) {
        val c = api ?: return
        val key = draftKey()
        draftJobs.remove(key)?.cancel()
        val input = draft
        draftJobs[key] = viewModelScope.launch {
            delay(wait)
            val saved = if (input.isBlank()) null else JSONObject().put("input", input).toString()
            try { vault.storeDraft(key, saved, c.base) } catch (e: Exception) { if (e !is CancellationException) notice = "草稿未能保存" }
        }
    }
    fun updateDraft(value: String) {
        draft = value; saveDraft()
        if (savingMessage) return
        val last = deliveries.lastOrNull() ?: return
        if (last.sealed || last.interjection || last.session != sid) return
        val due = nextFlush(last.lastSend, System.currentTimeMillis(), value.isNotBlank())
        if (last.due != due) persist(deliveries.dropLast(1) + last.copy(due = due))
    }
    fun action(action: String, m: JSONObject) {
        if (action == "quote") { quote = quoteText(m); return }
        if (locked || remote) return
        when (action) {
            "edit" -> editing = m
            "regenerate", "resend" -> {
                val parent = m.optLong(if (action == "resend") "id" else "parent_id")
                if (parent > 0) start(Outbound(JSONArray(), parent, regenerate = true))
            }
        }
    }
    fun cancelEdit() {
        editing = null
        drainSync()
    }
    fun submitEdit(value: String) {
        val original = editing ?: return
        if (locked || remote || value.isBlank()) return
        if (value == editableText(original)) { cancelEdit(); return }
        editing = null
        val blocks = JSONArray()
        original.getJSONArray("content").rows().filter { it.optString("type") == "image" }.forEach { blocks.put(it) }
        blocks.put(chatText(existingQuotePrefix(original) + value))
        start(Outbound(blocks, original.optLong("parent_id").takeIf { it > 0 },
            root = original.isNull("parent_id"), edit = true))
        drainSync()
    }

    fun submit() {
        if (!authenticated || processing || loading || retryable || savingMessage || (draft.isBlank() && attachments.isEmpty())) return
        val typed = quote + draft
        val part = try { composeContent(typed, attachments) } catch (e: Exception) { problem(e); return }
        val owner = outbox?.owner ?: return
        val now = System.currentTimeMillis()
        val interrupt = (busy || remote) && attachments.isEmpty() && !stopped
        // 首次投递冻结前后以及断网退避时都可能追加一句，此时还没有新会话的 sid。
        val after = sending?.takeIf { cid -> deliveries.any { it.out.cid == cid && it.receivedId == null } }
            ?: deliveries.firstOrNull()?.takeIf { it.session == null && (it.sealed || it.interjection != interrupt) }?.out?.cid
        val last = deliveries.lastOrNull()?.takeIf { !it.sealed && it.session == sid && it.after == after &&
            !it.out.edit && !it.out.hasToolResults && it.interjection == interrupt }
        val row = try {
            (last ?: Delivery(owner, sid, Outbound(JSONArray(), null), now,
                after = after, interjection = interrupt)).append(part, now)
        } catch (e: IllegalArgumentException) { problem(e); return }
        val rows = (if (last == null) deliveries else deliveries.dropLast(1)) + row
        val previous = deliveries
        val input = draft
        val submittedQuote = quote
        val files = attachments
        val client = api
        val key = draftKey()
        savingMessage = true
        draftJobs.remove(key)?.cancel()
        val saved = persist(rows, arm = true)
        viewModelScope.launch {
            val durable = saved.await()
            if (client !== api) return@launch
            savingMessage = false
            if (!durable) {
                if (deliveries == rows) deliveries = previous
                saveDraft(0); updateConnection()
                return@launch
            }
            if (key == draftKey()) {
                draft = draft.removePrefix(input)
                if (quote == submittedQuote) quote = ""
                if (attachments == files) attachments = emptyList()
                saveDraft(0)
                if (draft.isNotEmpty()) updateDraft(draft)
            }
            schedule()
        }
    }
    private fun schedule() {
        if (timer?.isActive == true) return
        timer = viewModelScope.launch {
            while (queued && !retryable && authenticated) {
                val row = deliveries.first()
                val wait = maxOf(row.due, retryAt) - System.currentTimeMillis()
                if (busy || remote || loading || savingMessage || processing || row.after != null) delay(250)
                else if (wait > 0) delay(minOf(wait, 500))
                else {
                    val frozen = row.copy(sealed = true, attempted = true, needsRetry = false)
                    val saved = persist(listOf(frozen) + deliveries.drop(1)).await()
                    if (deliveries.firstOrNull() != frozen || remote || busy || retryable) continue
                    if (!saved || frozen.session != sid) {
                        failed = frozen; updateConnection(); break
                    }
                    // 首发对账当前会话；重启和重试先用同一个 CID 查回执。
                    start(frozen.out, frozen.copy(attempted = row.attempted))
                }
            }
        }
    }
    fun retry() {
        if (!busy && !remote && retryable) {
            failed = null; retryAt = 0; notice = ""; updateConnection(); schedule()
        }
    }
    fun dismissRetry() {
        val item = failed ?: return
        failed = null; extra = emptyList(); notice = ""; retryAt = 0
        // 只有用户主动放弃才可无回执移除。放弃的文字退回输入框，不悄悄丢掉；图片要重新选。
        val gone = if (item.receivedId == null) deliveries.abandon(item.out.cid)
            else Abandoned(deliveries.filterNot { it.out.cid == item.out.cid }, "", false)
        if (gone.text.isNotBlank()) {
            draft = (listOf(gone.text) + draft).filter(String::isNotBlank).joinToString("\n\n")
            if (gone.images) notice = "未发出的文字已退回输入框，图片请重新选择"
        }
        persist(gone.remaining)
        saveDraft(0)
        schedule()
    }

    private suspend fun runTool(client: KittyApi, tool: JSONObject, advertised: Boolean): JSONObject {
        val id = tool.getString("id")
        val name = tool.streamString("name")
        fun refuse(reason: String) = toolAnswer(id, reason, true)
        if (!advertised || name !in CLIENT_TOOL_NAMES) return refuse("当前请求不可执行此工具")
        fun active() = canUseClientTools(client, api, authenticated, stopped)
        if (!active()) return refuse("登录已失效或回复已停止，工具未执行")
        return when (name) {
            "run_shell" -> try {
                val request = parseShell(tool.getJSONObject("input"))
                val result = executeShell(getApplication(), request, ::active)
                toolAnswer(id, result.getString("content"), result.optBoolean("is_error"))
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { refuse("命令参数无效或终端执行失败") }
            else -> runPhoneTool(getApplication(), id, name, tool.optJSONObject("input"))
        }
    }

    fun stop() {
        if (!replying || stopped) return
        val client = api ?: return
        val local = busy
        if (local) stopped = true
        sid?.let { id -> viewModelScope.launch {
            try {
                client.request("/api/chat/stop", "POST", JSONObject().put("session_id", id))
                if (api === client && sid == id) requestSync()
            } catch (e: Exception) {
                if (api === client) {
                    if (e is ApiError && e.status == 401) problem(e)
                    else if (sid == id) notice = if (local) "本地已停止，服务器是否停止尚未确认" else "未能确认服务器是否停止回复"
                }
            }
        } }
        // 另一端发起的回复由服务器停止，显示状态跟随该会话的同步结果。
        if (local) sendJob?.cancel()
    }
    private fun start(first: Outbound, bound: Delivery? = null) {
        val client = api ?: return
        if (!authenticated || busy) return
        val initial = bound ?: Delivery(checkNotNull(outbox).owner, sid, first, System.currentTimeMillis(), sealed = true)
        if (bound == null && !first.regenerate) {
            persist(deliveries + initial, arm = true); schedule(); return
        }
        busy = true; stopped = false; idleCut = false; notice = ""; revision++
        remoteText = ""; remote = false
        var original = path
        var baseSig = sig.takeIf { canAppend(first, original) }
        if (initial.receivedId == null && (first.edit || first.regenerate)) {
            val cut = first.parent?.let { id -> original.indexOfFirst { it.optLong("id") == id } + 1 }
            if (first.root || cut != null && cut > 0) path = original.take(cut ?: 0)
        }
        extra = emptyList()
        sendJob = viewModelScope.launch {
            try {
                var next: Delivery? = initial
                while (next != null && !stopped && !idleCut && api === client && authenticated) {
                    next = exchange(client, next) { updated ->
                        // 失败回滚和发送后的增量同步，都以刚核对过的路径为准。
                        applyPath(updated)
                        original = updated.rows
                        baseSig = updated.sig
                    }
                }
            } catch (e: Exception) {
                if (api !== client) return@launch
                val item = deliveries.firstOrNull { it.out.cid == sending }
                val contention = e is ApiError && e.status == 409 && e.code == "session_busy"
                if (item != null) {
                    if (item.receivedId == null && e is ApiError && e.userId != null && e.userId > 0 && e.sessionId != null &&
                        (item.session == null || e.sessionId == item.session)) accepted(item, e.sessionId, e.userId)
                    val pending = deliveries.first { it.out.cid == item.out.cid }
                    path = original; extra = emptyList()
                    when {
                        stopped && pending.receivedId != null -> complete(pending)
                        stopped || (!contention && e is ApiError && (pending.receivedId != null ||
                            e.status in 400..499 && e.status !in listOf(408, 429))) -> {
                            failed = pending.copy(needsRetry = true)
                            persist(listOf(checkNotNull(failed)) + deliveries.drop(1))
                        }
                        else -> {
                            retryDelay = if (contention) 2000L else (retryDelay * 2).coerceIn(5000L, 60000L)
                            retryAt = System.currentTimeMillis() + retryDelay
                        }
                    }
                }
                if (!stopped && !idleCut && !contention) problem(e)
            } finally {
                if (client === api) {
                    // 不让历史请求占住 busy。保留本地回复，直到同一版本的历史真正回来。
                    sending = null; sig = baseSig; listSig = null
                    finishing = sid != null
                    if (!finishing && failed == null) extra = emptyList()
                    revision++; idleCut = false; stopped = false
                    busy = false
                    requestSync()
                    if (queued) schedule()
                    saveDraft(0)
                }
            }
        }
    }
    private fun accepted(item: Delivery, id: String, user: Long) {
        if (item.session != sid || (sid != null && id != sid)) throw IOException("会话回执不匹配")
        val remaining = deliveries.received(item.out.cid, id, user)
        if (id != sid) {
            val old = draftKey()
            val c = api ?: return
            sid = id
            viewModelScope.launch { vault.storeDraft(old, null, c.base) }
        }
        retryAt = 0; retryDelay = 0
        persist(remaining); saveDraft(0)
    }
    private fun complete(item: Delivery) {
        if (deliveries.firstOrNull()?.out?.cid == item.out.cid) persist(deliveries.drop(1))
    }

    private suspend fun exchange(c: KittyApi, item: Delivery, onReconciled: (MessagePath) -> Unit): Delivery? {
        val out = item.out
        sending = out.cid
        val advertised = canUseClientTools(c, api, authenticated, stopped)
        val body = item.body(checkNotNull(outbox).owner, advertised)
        val before = extra
        val display = out.display()
        var acknowledged = false
        fun reflect(f: StreamFrame?, blocks: JSONArray? = null) {
            if (c !== api || stopped) return
            if (f?.sessionId != null && sid != null && f.sessionId != sid) throw ApiError(502, "会话回执不匹配")
            if (!acknowledged && f?.sessionId != null) {
                if (out.regenerate) acknowledged = true
                else if (f.userId != null && f.userId > 0) {
                    accepted(item, f.sessionId, f.userId); acknowledged = true
                }
            }
            extra = before + buildList {
                val user = f?.userId ?: item.receivedId
                if (display.length() > 0 && (user == null || path.none { it.messageId("id") == user })) {
                    add(localMessage("user", display, user))
                }
                blocks?.takeIf { it.length() > 0 }?.let { add(localMessage("assistant", it, f?.savedId)) }
            }
        }
        reflect(null)
        val reply = LiveReply(::reflect)
        var reconcile = item.attempted
        val frame = streamWithRetry(out.regenerate, { acknowledged || stopped }) {
            val local = sig?.let { MessagePath(path, it, hasOlder) }
            try {
                sendOrResume(c, item, body, reconcile, { lastData = SystemClock.elapsedRealtime() }, local,
                    onPosting = { updated ->
                        if (api !== c || !authenticated || stopped || sid != item.session) throw CancellationException()
                        if (updated != null) {
                            onReconciled(updated)
                            reflect(null)
                        }
                        // 只有确实开始 POST 才需要查丢失的回执；对账期间不启动流看门狗。
                        reconcile = !out.regenerate
                        lastData = SystemClock.elapsedRealtime()
                        liveReply = reply
                        streaming = true
                    }) { reply.accept(it) }
            } finally {
                if (liveReply === reply) { streaming = false; liveReply = null }
            }
        }
        if (stopped || api !== c || !authenticated) return null
        val session = frame.sessionId
        if (!acknowledged || session == null || session != sid) throw IOException("缺少当前会话回执")
        if (frame.duplicate) {
            if (frame.deliveryState == "running") {
                // Leave the receipt in the queue: SSE supplies the live text; recheck only after it ends.
                remote = true
                retryAt = System.currentTimeMillis() + 2000
            } else complete(item)
            return null
        }
        val tools = toolsForClient(frame)
        val results = JSONArray()
        try {
            for (tool in tools) {
                currentCoroutineContext().ensureActive()
                results.put(runTool(c, tool, advertised))
            }
        } finally {
            if (stopped && api === c && authenticated && tools.isNotEmpty()) withContext(NonCancellable) {
                val record = stoppedToolRecord(session, frame, tools, results)
                try { withTimeout(8000) { c.request("/api/chat", "POST", record) } }
                catch (e: Exception) {
                    if (api === c && e is ApiError && e.status == 401) problem(e)
                }
            }
        }
        if (stopped || api !== c || !authenticated) return null
        if (results.length() == 0) { complete(item); return null }
        // 工具结果与本轮出队一起原子落盘，防止重开后重放已执行过的工具。
        val rest = deliveries.filterNot { it.out.cid == item.out.cid }
        val pending = rest.firstOrNull()?.takeIf { !it.sealed && it.interjection &&
            it.session == session && it.after == null && !it.out.edit && !it.out.hasToolResults }
        val next = pending?.copy(out = pending.out.copy(parent = checkNotNull(frame.latestParent), results = results), sealed = true)
            ?: Delivery(item.owner, session, checkNotNull(followUp(frame, emptyList(), results)),
                System.currentTimeMillis(), sealed = true)
        val remaining = if (pending == null) rest else rest.drop(1)
        if (!persist(listOf(next.copy(attempted = true)) + remaining, arm = true).await()) { failed = next; return null }
        return next
    }
}
