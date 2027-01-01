package app.kitty.band

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.kitty.band.BandPolicy.refresh
import app.kitty.band.data.BandKeyStore
import app.kitty.band.data.BandStore
import app.kitty.band.data.SqliteBandStore
import app.kitty.band.data.HeartCheckinHost
import app.kitty.band.proto.Command
import app.kitty.band.proto.XiaomiCrypto
import app.kitty.band.spp.BandLink
import app.kitty.band.sync.BandListener
import app.kitty.band.sync.BandSession
import app.kitty.band.sync.SyncResult
import app.kitty.band.transport.BLUETOOTH_OFF
import app.kitty.band.transport.QueueHost
import app.kitty.band.transport.SppTransport
import app.kitty.band.transport.bluetoothIssue
import org.slf4j.LoggerFactory
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 手环功能的总入口：界面的状态、连接的建立与断开、重连、同步、现测心率，都在这里。
 * 界面只在主线程调用它；跟手环打交道的回调先回到主线程再改状态。
 * 读库、解开和保存密钥、问蓝牙这些慢活一律放到后台线程，做完再回主线程；主线程上只改状态。
 *
 * 连接归常驻的 [BandService] 托着，跟页面和界面在不在前台无关：切页面、退后台、锁屏都不断，
 * 只有「断开」「更换手环或密钥」和鉴权失败才真的不连了。链路断了按间隔重连（照 Gadgetbridge）。
 *
 * 写 [show] 的块时留神名字：块里带着状态的接收者，外面又有同名的局部变量时，拿到的是外面那个
 * （`copy(name = name)` 填进去的是外面的 `name`，用测试确认过）；没有同名变量时才是状态自己的属性。
 */
class BandRuntime private constructor(private val context: Context) {
    companion object {
        @Volatile
        private var instance: BandRuntime? = null

        fun get(context: Context): BandRuntime = instance ?: synchronized(this) {
            instance ?: BandRuntime(context.applicationContext).also { instance = it }
        }

        /**
         * App 打开、手机开机后叫一次：配对过就自动连上（照 Gadgetbridge 启动时连上次的手环）。
         * 没配对过时什么都不初始化，也不为它打开数据库、起线程。
         */
        fun autoConnect(context: Context) {
            if (BandKeyStore(context.applicationContext).device() == null) return
            get(context).connect()
        }

        private const val TAG = "KittyBand"
        private const val PERMISSION = "请先允许“附近设备”权限"
        private const val KEY_UNREADABLE = "读不出保存的密钥。请点「更换手环或密钥」重新填一次。"

        /** 助手的工具等连上手环、等一次同步，最多各等这么久。 */
        const val CONNECT_WAIT_MILLIS = 30_000L
        const val SYNC_WAIT_MILLIS = 180_000L
        const val BATTERY_WAIT_MILLIS = 5_000L

        /** 等待期间多久看一眼状态。 */
        private const val POLL_MILLIS = 150L

        /** 上次同步的时间写成“今天 14:32”；没同步过是空串。 */
        fun syncedText(at: Long?, now: Long = System.currentTimeMillis()): String {
            if (at == null || at <= 0) return ""
            val then = Calendar.getInstance().apply { timeInMillis = at }
            val today = Calendar.getInstance().apply { timeInMillis = now }
            val clock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(at))
            val sameDay = then.get(Calendar.YEAR) == today.get(Calendar.YEAR) &&
                then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)
            return if (sameDay) "今天 $clock" else "${then.get(Calendar.MONTH) + 1}月${then.get(Calendar.DAY_OF_MONTH)}日 $clock"
        }

        private fun looksLikeBand(name: String): Boolean {
            val lower = name.lowercase(Locale.ROOT)
            return listOf("band", "xiaomi", "redmi", "amazfit", "mi ").any { it in lower }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val keys = BandKeyStore(context)

    /** 本地的手环数据，只留在这台手机上。助手的工具从这里读，读的时候在后台线程上。 */
    val store = SqliteBandStore(context)

    private fun checkHeartRate() {
        (context as? HeartCheckinHost)?.onBandSynced(store)
    }

    private val host = QueueHost()

    /** 慢活都丢到这条后台线程（读库、解开和保存密钥、问蓝牙），做完再回主线程。串口自己的读写线程在 SppTransport 里，别和它重名。 */
    private val io = Executors.newSingleThreadExecutor { task -> Thread(task, "kitty-band-work") }

    @Volatile
    private var link: BandLink? = null
    @Volatile
    private var transport: SppTransport? = null
    @Volatile
    private var session: BandSession? = null

    /** 还想不想连着，见 [BandState.wanted]；落在 [BandKeyStore] 里，进程被重新拉起后接着连。 */
    private var wanted = false

    /** 上一次重连用的间隔；连上一次就清零从头算。 */
    private var backoff: Long? = null
    private var reconnect: Runnable? = null
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private var syncTick: AlarmManager.OnAlarmListener? = null
    private val syncWake by lazy {
        context.getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KittyBand:sync")
            ?.apply { setReferenceCounted(false) }
    }

    /** 正在发起一次连接：从开始在后台准备，到鉴权通过或报断开。 */
    private var attempting = false

    /** 密钥还在后台解、蓝牙还没问完，没真正开始连。 */
    private var preparing = false

    /** 每开始准备一次连接加一；准备完回到主线程时对不上号，这一次就不要了。 */
    private var preparation = 0

    /** 每开一条新链路加一。旧链路迟到的回调靠它作废。 */
    private val epoch = AtomicInteger()

    /** 每结束一次同步加一，助手的工具靠它等同步结束。 */
    private val syncSerial = AtomicInteger()

    @Volatile
    private var lastResult: SyncResult? = null

    private var battery: Int? = null

    /** 常驻服务用它跟着改通知栏的文字。 */
    private val listeners = CopyOnWriteArrayList<(BandState) -> Unit>()

    var state by mutableStateOf(BandState())
        private set

    /** 刚从库里读出来的两样：上次连着时的电量、上次同步的时间。 */
    private class Saved(val battery: Int?, val synced: String)

    init {
        val files = BandTraceFiles(directory = { context.filesDir.resolve("band-logs") })
        LoggerFactory.setSink { priority, tag, message ->
            Log.println(priority, TAG, "$tag: $message")
            files.append(tag, message)
        }
        BandTrace.event("RUNTIME start")
        val device = keys.device()
        wanted = keys.wanted()
        state = BandPolicy.refresh(
            BandState(
                paired = device != null, name = device?.second.orEmpty(), selected = device?.first,
                wanted = wanted,
            ),
        )
        // 电量和上次同步时间在库里；读库不占主线程，读完再补到界面上
        offload({
            Saved(
                store.meta(BandStore.META_BATTERY)?.toIntOrNull(),
                syncedText(store.meta(BandStore.META_SYNCED_AT)?.toLongOrNull()),
            )
        }) { found ->
            val saved = found.getOrNull()
            // 这期间要是已经连上并报过电量，以报上来的为准
            if (battery == null) battery = saved?.battery
            val charge = battery
            val syncedNow = saved?.synced.orEmpty()
            show { copy(battery = charge, synced = syncedNow) }
        }
    }

    fun addListener(listener: (BandState) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (BandState) -> Unit) {
        listeners.remove(listener)
    }

    /** 改状态：文字和颜色按规矩重算，再告诉常驻服务。只在主线程。 */
    private fun show(change: BandState.() -> BandState) {
        state = refresh(change(state))
        listeners.forEach { it(state) }
    }

    /** 链路线程上来的事情，回到主线程再做；这条链路已经不算数了，迟到的回调就不改界面。 */
    private fun post(mine: Int, block: () -> Unit) {
        main.post { if (mine == epoch.get()) block() }
    }

    /** 后台线程做 [work]，做完回主线程把结果交给 [then]。做的途中抛了异常也一起带回去，不让它带走后台线程。 */
    private fun <T> offload(work: () -> T, then: (Result<T>) -> Unit) {
        io.execute {
            val outcome = runCatching(work)
            main.post { then(outcome) }
        }
    }

    private fun listenerFor(mine: Int) = object : BandListener {
        override fun onAuthenticated() = post(mine) { authenticated() }

        override fun onAuthFailed() = post(mine) { authFailed() }

        override fun onDead() = post(mine) { lost(null) }

        override fun onBattery(level: Int) = post(mine) {
            battery = level
            if (state.connected) show { copy(battery = level) }
        }

        override fun onDeviceInfo(firmware: String, model: String, serial: String) = Unit

        override fun onMonitoring(description: String) = post(mine) {
            if (state.connected) show { copy(monitoring = description) }
        }

        override fun onPassiveUpdate() = post(mine) {
            // 手环也会在同步收尾后主动推送分钟文件。
            checkHeartRate()
            show { copy(healthRevision = healthRevision + 1) }
        }

        override fun onSyncProgress(done: Int, total: Int) = post(mine) {
            if (state.connected) show { copy(syncing = true, progress = if (total > 0) "$done/$total" else "") }
        }

        override fun onSyncFinished(result: SyncResult) = post(mine) {
            checkHeartRate()
            releaseSyncWake()
            lastResult = result
            syncSerial.incrementAndGet()
            val trouble = result.failed + result.timedOut
            if (state.connected) show {
                copy(syncing = false, progress = "", healthRevision = healthRevision + 1,
                    error = if (trouble > 0) "有 $trouble 个文件没能读出来。" else null)
            }
            // 上次同步的时间刚写进库里，读出来也不占主线程
            offload({ syncedText(store.meta(BandStore.META_SYNCED_AT)?.toLongOrNull()) }) { text ->
                val syncedNow = text.getOrDefault("")
                if (state.connected) show { copy(synced = syncedNow) }
            }
        }
    }

    // ------------------------------------------------------------------ 配对块

    /** 系统里已经配过对的蓝牙设备。读这份列表要“附近设备”权限，要跨进程问蓝牙。 */
    @SuppressLint("MissingPermission")
    private fun bonded(): List<BandCandidate> = try {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
            .map { BandCandidate(it.address, it.name?.takeIf(String::isNotBlank) ?: it.address) }
    } catch (_: RuntimeException) {
        emptyList()
    }

    /** 配对块的列表：像手环的排在前面。问蓝牙不占主线程。 */
    fun refreshCandidates() {
        val denied = missingPermissions().isNotEmpty()
        offload({ bonded() }) { outcome ->
            val found = outcome.getOrDefault(emptyList())
                .sortedWith(compareByDescending<BandCandidate> { looksLikeBand(it.name) }.thenBy { it.name })
            val picked = state.selected?.takeIf { address -> found.any { it.address == address } }
            show { copy(candidates = found, selected = picked, noPermission = denied) }
        }
    }

    fun select(address: String) {
        val chosen = state.candidates.firstOrNull { it.address == address }?.name ?: address
        show { copy(selected = address, name = chosen) }
    }

    fun editKey(raw: String) {
        show { copy(key = raw) }
    }

    fun toggleKey() {
        show { copy(showKey = !showKey) }
    }

    /**
     * 配对块的「连接并保存」。照 Gadgetbridge 存 authkey 的做法：点了就先把手环和密钥存下来，
     * 再去鉴权。鉴权不过这只手环仍然是配过对的，提示改密钥，不退回「未配对」。
     */
    fun pairAndConnect() {
        val address = state.selected ?: return
        val raw = state.key.trim()
        if (!BandState.validKey(raw)) return
        val bandName = state.candidates.firstOrNull { it.address == address }?.name ?: address
        // 把手环和密钥存下来。密钥要加密后才落盘，加密不占主线程
        offload({
            try {
                keys.setDevice(address, bandName)
                keys.setKey(raw)
            } catch (e: Exception) {
                // 存不下来就不算配上，别留下半截
                runCatching { keys.clear() }
                throw e
            }
        }) { saved ->
            if (saved.isFailure) {
                show { copy(error = "密钥没能保存下来，这次不算配上。请再试一次；一直不行就重启手机后再试。") }
                return@offload
            }
            show {
                copy(
                    paired = true, name = bandName, selected = address, key = "", showKey = false,
                    authFailed = false, error = null,
                )
            }
            connect()
        }
    }

    /** 鉴权失败后改了密钥：存下新的再连。加密不占主线程。 */
    fun replaceKey(raw: String) {
        val secret = raw.trim()
        if (!BandState.validKey(secret)) return
        offload({ keys.setKey(secret) }) { saved ->
            if (saved.isFailure) {
                show { copy(error = "密钥没能保存下来，请再试一次。") }
                return@offload
            }
            show { copy(key = "", showKey = false, authFailed = false, error = null) }
            connect()
        }
    }

    // ------------------------------------------------------------------ 状态块

    /** 「连接」、自动连接、助手要用，都走这里：把服务拉起来，由它接着连。 */
    fun connect() {
        val device = keys.device() ?: return
        if (missingPermissions().isNotEmpty()) {
            show { copy(error = PERMISSION) }
            return
        }
        Log.i(TAG, "要连手环 ${device.second}")
        wanted = true
        keys.setWanted(true)
        // 已经连着、正在准备或握手、按间隔等着、等蓝牙打开：只要保证服务挂着，不再发起一次。
        // 打开 App、转屏都会走到这里，再发起一次会把好好的链路断了重连。
        val busy = state.connected || preparing || attempting || reconnect != null || state.waitingBluetooth
        if (!busy) {
            backoff = null
            show { copy(wanted = true, authFailed = false, error = null) }
        }
        // 服务已经在跑的话它什么都不做；拉起之前它先把通知建好，服务一创建就能挂上
        BandService.hold(context, state)
        if (!busy) attempt()
    }

    /** 状态块的「断开」：真的不连了，常驻服务也撤掉。 */
    fun disconnect() {
        BandTrace.event("LINK user_disconnect")
        Log.i(TAG, "用户断开")
        dropLink()
        cancelPeriodicSync()
        show {
            copy(
                wanted = false, connected = false, syncing = false, progress = "",
                reconnecting = false, waitingBluetooth = false, error = null,
            )
        }
        stopWanting()
    }

    /** 「更换手环或密钥」：忘掉这只手环，清掉密钥和本地同步的数据，回到配对块。 */
    fun forget() {
        disconnect()
        keys.clear()
        battery = null
        show { BandState(candidates = state.candidates, noPermission = state.noPermission) }
        // 清掉整库的数据在后台
        offload({ store.wipe() }) { wiped ->
            if (wiped.isFailure) Log.w(TAG, "清不掉手环数据", wiped.exceptionOrNull())
        }
        refreshCandidates()
    }

    /** 状态块的「同步」。 */
    fun sync() {
        session?.sync()
    }

    /** 前台服务起来了（包括被系统重新拉起）：还想要连接就接着连。 */
    fun serviceUp() {
        if (wanted && !state.connected && !preparing && !attempting && reconnect == null && !state.waitingBluetooth) attempt()
    }

    /** 连手环还缺哪些权限；不缺是空表。读已配对的设备、连串口，用的都是“附近设备”这一项。 */
    fun missingPermissions(): List<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        listOf(Manifest.permission.BLUETOOTH_CONNECT)
            .filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    } else {
        emptyList()
    }

    // ------------------------------------------------------------------ 给助手的工具用

    /**
     * 没连就先连，最多等 [timeoutMs]；连上返回 true。鉴权失败、蓝牙关着、到时间没连上都是 false。
     * 会阻塞，要在后台线程上调用；等待期间不时调用 [checkCancelled]，它可以抛出来中止。
     */
    fun ensureConnected(timeoutMs: Long = CONNECT_WAIT_MILLIS, checkCancelled: () -> Unit = {}): Boolean {
        if (!state.paired || state.authFailed) return false
        if (!state.connected) {
            main.post {
                when {
                    state.connected -> Unit
                    !wanted -> connect()
                    state.waitingBluetooth -> Unit
                    // 正在按间隔等着：助手要用，现在就试
                    state.reconnecting -> {
                        cancelReconnect()
                        attempt()
                    }
                    // 正在准备、正在握手：等它连上，不打断
                    else -> Unit
                }
            }
            await(timeoutMs, checkCancelled) { state.connected || !state.wanted }
        }
        return state.connected
    }

    /**
     * 同步一次并等它结束，最多等 [timeoutMs]。正在同步的话等那一次。没连上、或者到时间没结束，返回 null。
     */
    fun syncAndWait(timeoutMs: Long = SYNC_WAIT_MILLIS, checkCancelled: () -> Unit = {}): SyncResult? {
        if (!state.connected) return null
        val before = syncSerial.get()
        main.post { session?.sync() }
        val done = await(timeoutMs, checkCancelled) { syncSerial.get() != before }
        return if (done) lastResult else null
    }

    /**
     * 让连着的手环再报一次电量和固件，等到它报了再回来（最多 [BATTERY_WAIT_MILLIS]）。
     * 返回读到的时间；没连上、到时间没报，返回 null。要在后台线程上调用。
     */
    fun freshBattery(previous: Long?, checkCancelled: () -> Unit = {}): Long? {
        if (!state.connected) return null
        main.post { session?.refreshInfo() }
        fun read() = store.meta(BandStore.META_READ_AT)?.toLongOrNull()
        val done = await(BATTERY_WAIT_MILLIS, checkCancelled) { read()?.let { it != previous } == true }
        return if (done) read() else null
    }

    /**
     * 让连着的手环现在测一次心率。没连着手环、或者到时间没测到，返回 null。
     * 会一直等到有结果或者超时，要在后台线程上调用。等待期间不时调用 [checkCancelled]，它可以抛出来中止。
     */
    fun measureHeartRate(
        timeoutMs: Long = BandSession.HEART_RATE_TIMEOUT_MILLIS + 2_000,
        checkCancelled: () -> Unit = {},
    ): Int? {
        val current = session ?: return null
        val latch = CountDownLatch(1)
        var result: Int? = null
        current.measureHeartRate { bpm ->
            result = bpm
            latch.countDown()
        }
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (latch.count > 0L) {
            checkCancelled()
            if (latch.await(200, TimeUnit.MILLISECONDS)) break
            if (SystemClock.uptimeMillis() >= deadline) break
        }
        return result
    }

    private fun await(timeoutMs: Long, checkCancelled: () -> Unit, done: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!done()) {
            checkCancelled()
            if (SystemClock.uptimeMillis() >= deadline) return false
            Thread.sleep(POLL_MILLIS)
        }
        return true
    }

    // ------------------------------------------------------------------ 内部

    /** 手环在蓝牙那边的名字；没取到就用地址。要跨进程问蓝牙，只在后台线程上叫。 */
    @SuppressLint("MissingPermission")
    private fun nameOf(address: String): String = try {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)?.name
            ?.takeIf(String::isNotBlank) ?: address
    } catch (_: RuntimeException) {
        address
    }

    private fun authenticated() {
        Log.i(TAG, "鉴权通过，连上了")
        BandTrace.event("LINK authenticated trigger=connect")
        attempting = false
        backoff = null
        cancelReconnect()
        watchBluetooth(false)
        show {
            copy(
                connected = true, reconnecting = false, waitingBluetooth = false, authFailed = false, monitoring = null,
                syncing = false, progress = "", error = null,
                name = name.ifBlank { keys.device()?.second.orEmpty() },
            )
        }
        // 每次连上先同步一次，之后每分钟一次；BandSession 在链路线程上跳过重叠请求。
        session?.sync()
        schedulePeriodicSync()
    }

    private fun authFailed() {
        BandTrace.event("LINK auth_failed")
        Log.w(TAG, "鉴权失败：不再重连，等改密钥")
        attempting = false
        dropLink()
        cancelPeriodicSync()
        show {
            copy(
                authFailed = true, connected = false, syncing = false, progress = "",
                reconnecting = false, waitingBluetooth = false, error = null,
            )
        }
        stopWanting()
    }

    /** 串口没连上，或者连上之后读断了。还想连就按间隔重连。 */
    private fun lost(reason: String?) {
        BandTrace.event("LINK lost stage=${if (state.connected) "connected" else "connecting"}")
        attempting = false
        dropLink()
        cancelPeriodicSync()
        if (wanted) {
            scheduleReconnect(reason)
        } else {
            show { copy(connected = false, syncing = false, progress = "", reconnecting = false, waitingBluetooth = false) }
        }
    }

    private fun scheduleReconnect(reason: String?) {
        val delay = BandPolicy.nextReconnectDelay(backoff).also { backoff = it }
        cancelReconnect()
        val step = Runnable { reconnect = null; attempt() }
        reconnect = step
        main.postDelayed(step, delay)
        Log.i(TAG, "链路断了，${delay / 1000} 秒后重连：$reason")
        show { copy(connected = false, syncing = false, progress = "", reconnecting = true, error = reason) }
    }

    private fun cancelReconnect() {
        reconnect?.let(main::removeCallbacks)
        reconnect = null
    }

    // Handler 的时间在手机休眠时会暂停。常驻服务使用唤醒型单次计时，屏幕保持关闭。
    private fun schedulePeriodicSync() {
        val step = object : AlarmManager.OnAlarmListener, Runnable {
            override fun onAlarm() = run()
            override fun run() {
                if (syncTick !== this) return
                syncTick = null
                if (!state.connected) return
                schedulePeriodicSync()
                if (!state.syncing) {
                    syncWake?.acquire(BandPolicy.SYNC_INTERVAL_MILLIS)
                    session?.sync()
                }
            }
        }
        syncTick = step
        try {
            if (alarms == null) main.postDelayed(step, BandPolicy.SYNC_INTERVAL_MILLIS)
            else alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + BandPolicy.SYNC_INTERVAL_MILLIS, TAG, step, main)
        } catch (_: SecurityException) {
            main.postDelayed(step, BandPolicy.SYNC_INTERVAL_MILLIS)
        }
    }

    private fun cancelPeriodicSync() {
        syncTick?.let {
            alarms?.cancel(it)
            if (it is Runnable) main.removeCallbacks(it)
        }
        syncTick = null
        releaseSyncWake()
    }

    private fun releaseSyncWake() {
        syncWake?.let { if (it.isHeld) it.release() }
    }

    /** 发起连接前在后台准备好的东西：手机这边蓝牙的状况、解开后的密钥、手环的名字。 */
    private class Prepared(val issue: String?, val raw: String?, val name: String)

    /**
     * 发起一次连接。先在后台把密钥解开、问清蓝牙的状况（这些不占主线程），准备好再回主线程真正去连。
     * 这中间又发了起别的准备、或者不想连了，这一次的结果就不要了。
     */
    private fun attempt() {
        val device = keys.device() ?: return stopWanting()
        preparing = true
        val mine = ++preparation
        offload({
            Prepared(
                context.bluetoothIssue(),
                try {
                    keys.key()
                } catch (_: Exception) {
                    null
                },
                nameOf(device.first),
            )
        }) { outcome ->
            if (mine != preparation) return@offload
            preparing = false
            if (!wanted) return@offload
            val ready = outcome.getOrNull()
            if (ready == null) {
                fail("没能准备好连接手环，请再试一次。")
                return@offload
            }
            when {
                // 蓝牙关着就改成等它打开
                ready.issue == BLUETOOTH_OFF -> {
                    BandTrace.event("LINK bluetooth_off")
                    Log.i(TAG, "蓝牙关着，等它打开再连")
                    show { copy(waitingBluetooth = true, reconnecting = false, connected = false, error = null) }
                    watchBluetooth(true)
                }
                ready.issue != null -> fail(ready.issue)
                ready.raw == null -> fail(KEY_UNREADABLE)
                else -> openLink(device.first, ready.raw, ready.name)
            }
        }
    }

    /** 后台准备齐了，回主线程真正去连。 */
    private fun openLink(address: String, raw: String, bandName: String) {
        dropLink()
        val mine = epoch.incrementAndGet()
        attempting = true
        show {
            copy(
                connected = false, syncing = false, progress = "", waitingBluetooth = false,
                reconnecting = false, authFailed = false, error = null, name = bandName,
            )
        }

        val crypto = XiaomiCrypto(
            XiaomiCrypto.keyBytes(raw),
            BandLink.device(Build.VERSION.SDK_INT, Build.MODEL, Locale.getDefault().language),
        )
        lateinit var fresh: BandLink
        val pipe = SppTransport(
            context, host,
            onBytes = { fresh.receive(it) },
            onOpen = {
                // 串口连上了才开始握手；同步状态机在这条链路上发命令
                val active = BandSession(store, fresh, host, listenerFor(mine))
                session = active
                fresh.start()
            },
            onLost = { reason -> post(mine) { lost(reason) } },
        )
        fresh = BandLink(crypto, pipe::write, host, object : BandLink.Listener {
            override fun onAuthenticated() {
                session?.onAuthenticated()
            }

            override fun onAuthFailed() {
                // 握手没过，串口不再用了，关掉让读线程收尾
                transport?.close()
                session?.onAuthFailed()
            }

            override fun onDead() {
                transport?.close()
                session?.onDead()
            }

            override fun onCommand(command: Command) {
                session?.onCommand(command)
            }

            override fun onActivityChunk(chunk: ByteArray) {
                session?.onActivityChunk(chunk)
            }
        })
        link = fresh
        transport = pipe
        BandTrace.event("LINK connecting")
        Log.i(TAG, "开始连接 $bandName")
        pipe.open(address)
    }

    /** 连不下去了（没权限、手机不支持蓝牙、密钥读不出）：不再想连，服务也撤掉。 */
    private fun fail(message: String) {
        BandTrace.event("LINK failed reason=${when (message) { KEY_UNREADABLE -> "key_unavailable"; PERMISSION -> "permission"; else -> "preparation" }}")
        Log.w(TAG, "连不上：$message")
        attempting = false
        preparing = false
        dropLink()
        cancelPeriodicSync()
        show {
            copy(
                error = message, connected = false, syncing = false, progress = "",
                reconnecting = false, waitingBluetooth = false,
            )
        }
        stopWanting()
    }

    /** 不再想连：记下来，界面上也放掉，重连和等蓝牙都停，常驻服务撤掉。 */
    private fun stopWanting() {
        wanted = false
        keys.setWanted(false)
        // 界面上的「还想连着」必须一起放掉，不然断开后顶栏停在“正在连接…”、「连接」按钮也不出来
        if (state.wanted) show { copy(wanted = false) }
        cancelReconnect()
        watchBluetooth(false)
        BandService.release(context)
    }

    /** 把链路和串口放下，它迟到的回调也一并作废；还在后台准备的那些也不要了。真正的收尾在链路线程上。 */
    private fun dropLink() {
        epoch.incrementAndGet()
        preparation++
        preparing = false
        transport?.close()
        val oldLink = link
        val oldSession = session
        link = null
        transport = null
        session = null
        host.post {
            oldSession?.abort()
            oldLink?.close()
        }
    }

    // ------------------------------------------------------------------ 蓝牙开关

    private var bluetoothReceiver: BroadcastReceiver? = null

    /** 蓝牙关着时守着它什么时候打开，一打开就接着连。 */
    private fun watchBluetooth(watch: Boolean) {
        if (!watch) {
            bluetoothReceiver?.let { runCatching { context.unregisterReceiver(it) } }
            bluetoothReceiver = null
            return
        }
        if (bluetoothReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) != BluetoothAdapter.STATE_ON) return
                Log.i(TAG, "蓝牙打开了，接着连")
                watchBluetooth(false)
                if (wanted && !state.connected) {
                    cancelReconnect()
                    backoff = null
                    attempt()
                }
            }
        }
        try {
            context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
            bluetoothReceiver = receiver
        } catch (_: RuntimeException) {
            // 守不着蓝牙开关（极少见）：退回到按间隔自己再试，别停在“等蓝牙打开”上不动
            bluetoothReceiver = null
            if (wanted && reconnect == null) scheduleReconnect(null)
        }
    }
}
