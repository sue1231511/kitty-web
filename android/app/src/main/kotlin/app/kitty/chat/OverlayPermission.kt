package app.kitty.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

private const val CHANNEL = "kitty_permission"
private const val NOTICE_ID = 7301

internal fun overlaySettingsIntent(context: Context): Intent =
    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

internal fun notifyOverlayNeeded(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "权限提醒", NotificationManager.IMPORTANCE_HIGH))
    val open = PendingIntent.getActivity(context, NOTICE_ID, overlaySettingsIntent(context),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val notice = Notification.Builder(context, CHANNEL)
        .setSmallIcon(context.applicationInfo.icon)
        .setContentTitle("${AppConfig.current.assistantName}设闹钟没成功")
        .setContentText("${AppConfig.current.phoneAppName}需要「悬浮窗」权限才能在后台设系统闹钟，点这里去开启")
        .setAutoCancel(true)
        .setContentIntent(open)
        .build()
    try { manager.notify(NOTICE_ID, notice) } catch (_: SecurityException) {}
}

// 进程优先级会受常驻服务等影响。只在主界面实际处于 RESUMED 时走前台路径。
internal object AlarmVisibility : DefaultLifecycleObserver {
    @Volatile private var resumed = 0

    override fun onResume(owner: LifecycleOwner) { resumed++ }
    override fun onPause(owner: LifecycleOwner) { resumed-- }

    fun canLaunchClock(context: Context): Boolean = resumed > 0 || Settings.canDrawOverlays(context)
}
