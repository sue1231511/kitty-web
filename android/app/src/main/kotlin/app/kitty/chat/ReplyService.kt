package app.kitty.chat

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
import app.kitty.R

/**
 * 助手回复期间人切到了别的应用：挂一条前台服务，连接循环和本机那根流在后台照常跑。
 * 回到獭獭或回复结束就撤掉（ChatModel.updateConnection 掂量着叫）。
 *
 * 系统从 startForegroundService() 起就掐着表，服务没在限时内调 startForeground() 就把整个进程杀掉
 * （2026-12-26 在真机上崩过一次，这个异常由系统抛在主线程上，App 接不住）。
 * 所以通知和渠道都在 [hold] 里提前备好，服务一创建第一句就挂上去，onStartCommand 里再兜一次。
 */
class ReplyService : Service() {
    companion object {
        const val CHANNEL = "kitty_chat_reply"
        const val ID = 7302
        val TITLE get() = "正在接收${AppConfig.current.assistantName}的回复"
        val TEXT get() = "回复期间保持连接，回到${AppConfig.current.phoneAppName}后消失"
        private const val TAG = "KittyChat"
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        /** 已经拉起来了：服务在跑，或者正在起来的路上。 */
        @Volatile
        private var requested = false

        /** 现在这个服务实例。onDestroy 时靠它分清是当前实例在收尾，还是已被停掉的旧实例。 */
        @Volatile
        private var instance: ReplyService? = null

        /** 拉起之前就建好的通知，服务一创建就能直接挂上。 */
        @Volatile
        private var prepared: Notification? = null

        /** 要托住后台连接时叫。服务已经在跑（或正在起来）就什么都不做，不重复拉。 */
        fun hold(context: Context) {
            if (requested) return
            val app = context.applicationContext
            createChannel(app)
            prepared = notification(app)
            requested = true
            try {
                app.startForegroundService(Intent(app, ReplyService::class.java))
            } catch (e: IllegalStateException) {
                // Android 12 起系统可以拒绝从后台拉起前台服务（ForegroundServiceStartNotAllowedException）：
                // 连接循环照常跑，只是后台可能被系统收回
                requested = false
                Log.w(TAG, "系统不让拉起前台服务", e)
            } catch (e: RuntimeException) {
                requested = false
                Log.w(TAG, "拉不起前台服务", e)
            }
        }

        /** 不用托着了：撤掉服务和通知。 */
        fun release(context: Context) {
            if (!requested) return
            requested = false
            context.applicationContext.stopService(Intent(context.applicationContext, ReplyService::class.java))
        }

        private fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, "聊天连接", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "${AppConfig.current.assistantName}回复期间保持连接"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }

        private fun notification(context: Context): Notification {
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_reply_hold)
                .setContentTitle(TITLE)
                .setContentText(TEXT)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                builder.setContentIntent(PendingIntent.getActivity(context, ID, launch, FLAGS))
            }
            return builder.build()
        }
    }

    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        // 第一句就挂上：系统从 startForegroundService() 起就在掐表
        try {
            goForeground()
        } catch (e: RuntimeException) {
            // 系统不让挂：连接循环照常跑，只是后台可能被系统收回
            Log.w(TAG, "挂不上前台服务", e)
            requested = false
            stopSelf()
        }
        instance = this
        super.onCreate()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // onCreate 里已经挂上了；留着这一段兜底
        if (!foreground) {
            try {
                goForeground()
            } catch (e: RuntimeException) {
                Log.w(TAG, "挂不上前台服务", e)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val ongoing = prepared ?: notification(applicationContext)
        // 和设备页、手环页同一个类型、同一组权限，不多要权限。
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID, ongoing, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else startForeground(ID, ongoing)
        foreground = true
    }

    override fun onDestroy() {
        foreground = false
        // 只有当前实例收尾才放掉“已拉起”。服务是因为停掉才销毁的，不放的话之后再叫 hold 就不会再拉了
        if (instance === this) {
            instance = null
            requested = false
        }
        super.onDestroy()
    }
}
