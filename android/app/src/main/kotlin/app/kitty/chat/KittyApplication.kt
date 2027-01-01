package app.kitty.chat

import android.app.Application
import android.os.PowerManager
import app.kitty.band.BandService
import app.kitty.band.PhoneServiceHost
import app.kitty.band.data.HeartCheckin
import app.kitty.band.data.HeartCheckinHost
import app.kitty.band.data.SqliteBandStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// 前台手环服务被系统单独拉起时也有这个入口，不要求打开聊天或另发通知。
class KittyApplication : Application(), HeartCheckinHost, PhoneServiceHost,
    app.kitty.terminal.runtime.TerminalAppNameProvider {
    override val phoneAppName get() = AppConfig.current.phoneAppName
    internal val config by lazy {
        ConfigLoader(this, phoneScope) { if (phoneClient != null) calls.configChanged() }
    }

    override fun onCreate() {
        super.onCreate()
        config.select(vault.server)
    }

    private val vault by lazy { ChatVault(this) }
    private val phoneScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var serviceStarted = false
    private var phoneClient: KittyApi? = null
    private var restorePhone: Job? = null
    private var phoneLink: PhoneLink? = null
    private var signedOut = false
    internal val calls by lazy { VoiceCalls(this) }

    // 登录和手环服务可以按任意顺序启动。只有一个连接，切账号或登出先取消旧连接和在途调用。
    internal fun phoneLogin(client: KittyApi) {
        signedOut = false
        restorePhone?.cancel()
        val old = phoneClient
        if (old == null || old.base != client.base || old.token != client.token) {
            phoneLink?.stop()
            phoneLink = null
        }
        phoneClient = client
        calls.login(client)
        BandService.phoneConnection(this, true)
        if (serviceStarted && phoneLink == null) phoneLink = PhoneLink(this, client).also { it.start() }
    }

    internal fun phoneLogout() {
        signedOut = true
        restorePhone?.cancel()
        phoneClient = null
        calls.logout()
        phoneLink?.stop()
        phoneLink = null
        BandService.phoneConnection(this, false)
    }

    override fun phoneServiceStarted() {
        serviceStarted = true
        val client = phoneClient
        if (client != null) { phoneLogin(client); return }
        if (signedOut) { BandService.phoneConnection(this, false); return }
        restorePhone = phoneScope.launch {
            val saved = try { login() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            ensureActive()
            if (saved == null) BandService.phoneConnection(this@KittyApplication, false)
            else {
                restorePhone = null
                phoneLogin(saved)
            }
        }
    }

    override fun phoneServiceStopped() {
        serviceStarted = false
        restorePhone?.cancel()
        phoneLink?.stop()
        phoneLink = null
    }
    private val updates by lazy {
        val queue = Channel<SqliteBandStore>(Channel.CONFLATED)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (store in queue) {
                val lock = getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KittyBand:checkin")
                try {
                    lock?.acquire(180_000L)
                    val client = login()
                    val pending = store.collectHeartCheckins(client?.ownerKey(), System.currentTimeMillis())
                    if (client != null) for (checkin in pending) {
                        if (login()?.token != client.token) break
                        if (sendCheckin(client, checkin)) store.finishHeartCheckin(checkin.cid)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* 断网或系统暂时无法读密钥，下次同步继续。 */ }
                finally { if (lock?.isHeld == true) lock.release() }
            }
        }
        queue
    }

    private suspend fun login(): KittyApi? {
        val base = serverAddress(vault.server.takeIf { it.isNotBlank() } ?: return null)
        return vault.load("token:$base")?.takeIf { it.isNotBlank() }?.let { KittyApi(base, it) }
    }

    override fun onBandSynced(store: SqliteBandStore) { updates.trySend(store) }
}

private val checkinTime = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx", Locale.ROOT)

internal suspend fun sendCheckin(client: KittyApi, checkin: HeartCheckin, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    val body = JSONObject().put("client_msg_id", checkin.cid).put("kind", checkin.kind)
        .put("bpm", checkin.bpm).put("time", checkinTime.format(Instant.ofEpochMilli(checkin.time).atZone(zone)))
    return try {
        client.request("/api/band/checkin", "POST", body).optBoolean("ok")
    } catch (e: ApiError) {
        // 服务器忙、生成失败或回执丢失，保留原 CID 等下次同步。主动停止的不要重发。
        e.code == "stopped" || e.code == "cid_conflict"
    } catch (_: java.io.IOException) { false }
}
