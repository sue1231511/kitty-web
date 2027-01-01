package app.kitty.band

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import app.kitty.ui.Brand

/** 由宿主负责登录与手机工具连接，手环模块不接触登录凭据。 */
interface PhoneServiceHost {
    fun phoneServiceStarted()
    fun phoneServiceStopped()
}

/**
 * 手环与手机工具共用一个常驻服务。只有两个连接都不再需要时才撤掉通知。
 *
 * 系统从 startForegroundService() 起就掐着表，服务没在限时内调 startForeground() 就把整个进程杀掉
 * （聊天那个前台服务 2026-12-26 在真机上这么崩过）。所以通知和渠道在 [hold] 里提前备好，
 * 服务一创建第一句就挂上去；那时候不碰运行时，免得被它的初始化拖住。
 */
class BandService : Service() {
    companion object {
        const val CHANNEL = "kitty_band"
        const val ID = 7304
        private const val TAG = "KittyBand"
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        /** 服务在跑，或者正在起来的路上。 */
        @Volatile
        private var running = false

        /** 现在这个服务实例。onDestroy 时靠它分清是当前实例在收尾，还是已被停掉的旧实例。 */
        @Volatile
        private var instance: BandService? = null

        /** 拉起之前就建好的通知，服务一创建就能直接挂上。 */
        @Volatile
        private var prepared: Notification? = null

        /**
         * 要连手环时叫。服务已经在跑（或正在起来）就不再拉一次，通知由它自己的监听器跟着状态走。
         * [state] 是眼下该显示的样子，通知在这里就先建好。
         */
        fun hold(context: Context, state: BandState) {
            val app = context.applicationContext
            createChannel(app)
            if (running) return
            prepared = notification(app, state)
            running = true
            try {
                app.startForegroundService(Intent(app, BandService::class.java))
            } catch (e: IllegalStateException) {
                // Android 12 起系统可以拒绝从后台拉起前台服务（ForegroundServiceStartNotAllowedException）：
                // 连接照常试，只是没有常驻通知托着，后台可能被系统收回
                running = false
                Log.w(TAG, "系统不让拉起手环前台服务", e)
            } catch (e: RuntimeException) {
                running = false
                Log.w(TAG, "拉不起手环前台服务", e)
            }
        }

        private var phoneWanted = false

        // 两个使用方都在主线程更新。手环断开不能让已登录的手机离线，反之亦然。
        fun phoneConnection(context: Context, needed: Boolean) {
            phoneWanted = needed
            if (!needed && !running) return
            val state = BandRuntime.get(context).state
            if (needed) hold(context, state) else if (!state.wanted) { release(context); return }
            instance?.updateNotification(state)
        }

        fun release(context: Context) {
            if (phoneWanted || !running) return
            running = false
            context.applicationContext.stopService(Intent(context.applicationContext, BandService::class.java))
        }

        private fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "手环连接", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "手环连着、重连、同步的时候挂一条"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }

        private fun notification(context: Context, state: BandState): Notification {
            val phoneOnly = phoneWanted && !state.wanted
            val appName = Brand.current.phoneAppName
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_band_notify)
                .setContentTitle(if (phoneOnly) appName else "手环 · ${state.name.ifBlank { appName }}")
                .setContentText(if (phoneOnly) "手机工具服务运行中" else state.status)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (!phoneOnly) launch.putExtra("page", "band")
                builder.setContentIntent(PendingIntent.getActivity(context, ID, launch, FLAGS))
            }
            return builder.build()
        }
    }

    private var foreground = false

    /** 已经挂上运行时的监听器。 */
    private var attached = false

    private val listener: (BandState) -> Unit = { state -> updateNotification(state) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        // 第一句就挂上：系统从 startForegroundService() 起就在掐表。这里只用提前建好的通知，不碰运行时。
        try {
            goForeground()
        } catch (e: RuntimeException) {
            // 系统不让挂：连接照常试，只是后台可能被系统收回
            Log.w(TAG, "挂不上手环前台服务", e)
            stopSelf()
        }
        instance = this
        running = true
        super.onCreate()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // onCreate 里已经挂上了；留着这一段兜底
        if (!foreground) {
            try {
                goForeground()
            } catch (e: RuntimeException) {
                Log.w(TAG, "挂不上手环前台服务", e)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // 被系统自己拉起来的时候没人替它建渠道（渠道是持久的，建过就在，这里只是保险）
        createChannel(applicationContext)
        val runtime = BandRuntime.get(applicationContext)
        if (!attached) {
            runtime.addListener(listener)
            attached = true
            (application as? PhoneServiceHost)?.phoneServiceStarted()
        }
        updateNotification(runtime.state)
        // intent 为 null 是被系统重新拉起来的：还想要连接的话运行时自己会接着连
        runtime.serviceUp()
        return START_STICKY
    }

    private fun goForeground() {
        val ongoing = prepared ?: notification(applicationContext, BandState(status = BandPolicy.CONNECTING, wanted = true))
        // 和设备页、聊天回复同一个类型、同一组权限，不多要权限
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID, ongoing, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else startForeground(ID, ongoing)
        foreground = true
    }

    private fun updateNotification(state: BandState) {
        if (!foreground) return
        getSystemService(NotificationManager::class.java)?.notify(ID, notification(this, state))
    }

    override fun onDestroy() {
        foreground = false
        // 只有当前实例收尾才放掉“在跑”。服务是因为停掉才销毁的，不放的话之后再叫 hold 就不会再拉了
        if (instance === this) {
            instance = null
            running = false
            if (attached) {
                attached = false
                BandRuntime.get(applicationContext).removeListener(listener)
                (application as? PhoneServiceHost)?.phoneServiceStopped()
            }
        }
        super.onDestroy()
    }
}
