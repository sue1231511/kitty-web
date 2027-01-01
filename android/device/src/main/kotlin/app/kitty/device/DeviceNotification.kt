package app.kitty.device

import android.Manifest.permission
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build

internal class DeviceNotification(private val context: Context) {
    companion object {
        const val CHANNEL = "kitty_device_control"
        const val ID = 7301
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    }

    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    // target 28：Android 13+ 由系统在前台 Activity 创建首个渠道时决定是否弹窗。
    fun createChannel() {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "蓝牙设备控制", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "连接状态和全部停止入口"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        })
    }

    fun appAllowed(): Boolean = manager.areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 || context.granted(permission.POST_NOTIFICATIONS))

    fun visible(): Boolean = appAllowed() && (manager.getNotificationChannel(CHANNEL)?.importance ?: 0) > 0

    fun build(state: DeviceState): Notification {
        val text = state.note.ifBlank { state.title }
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_device_stop)
            .setContentTitle("蓝牙设备 · ${state.title}")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(state.active)
            .setAutoCancel(!state.active)
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            launch.putExtra("page", "device")
            launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            builder.setContentIntent(PendingIntent.getActivity(context, ID, launch, FLAGS))
        }
        if (state.active) {
            if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            val stop = Intent(context, DeviceService::class.java).setAction(DeviceService.STOP)
            builder.addAction(Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_device_stop), "全部停止",
                PendingIntent.getService(context, ID, stop, FLAGS),
            ).build())
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    fun update(state: DeviceState) {
        if (visible()) manager.notify(ID, build(state))
    }
}
