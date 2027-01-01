package app.kitty.chat

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import app.kitty.R

internal val ServerConfig.callerName get() = assistantName.ifBlank { "语音助手" }

internal fun voiceIntent(context: Context, id: String, action: String = "show") =
    Intent(context, VoiceActivity::class.java).apply {
        data = Uri.Builder().scheme("kitty-call").authority(action).appendPath(id).build()
        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

/** 系统负责铃声、振动和锁屏唤醒，遵循来电音量和勿扰模式。 */
internal class RingAlert(private val app: Application) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val channelId = "kitty_incoming_calls"
    private val notificationId = 42101
    private var tone: Ringtone? = null

    fun start(ring: IncomingRing, left: Long, update: Boolean = false) {
        if (update && tone != null) return
        val config = AppConfig.current
        val name = config.callerName
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        fun intent(action: String) = PendingIntent.getActivity(app, 0,
            voiceIntent(app, ring.id, action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val posted = runCatching {
            if (manager == null || !manager.areNotificationsEnabled()) return@runCatching false
            manager.createNotificationChannel(NotificationChannel(channelId, "${name}来电", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(sound, audio)
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
            val show = intent("show")
            val icon = cachedAvatar(config.avatarUrl)?.let { Icon.createWithBitmap(it) }
                ?: Icon.createWithResource(app, R.drawable.otter)
            val builder = Notification.Builder(app, channelId)
                .setSmallIcon(R.drawable.ic_reply_hold).setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(true).setTimeoutAfter(left.coerceAtLeast(1))
                .setContentTitle(name).setContentText("邀请你语音通话…").setContentIntent(show)
                .setLargeIcon(icon).setOnlyAlertOnce(update)
                .setFullScreenIntent(show, true)
            val decline = intent("decline")
            val answer = intent("answer")
            if (Build.VERSION.SDK_INT >= 31) {
                val caller = Person.Builder().setName(name).setIcon(icon).build()
                builder.setStyle(Notification.CallStyle.forIncomingCall(caller, decline, answer))
            } else {
                builder.addAction(Notification.Action.Builder(null, "挂断", decline).build())
                builder.addAction(Notification.Action.Builder(null, "接听", answer).build())
            }
            manager.notify(notificationId, builder.build().apply { flags = flags or Notification.FLAG_INSISTENT })
            true
        }.getOrDefault(false)
        if (!posted) runCatching {
            tone = RingtoneManager.getRingtone(app, sound)?.apply {
                audioAttributes = audio
                if (Build.VERSION.SDK_INT >= 28) isLooping = true
                play()
            }
        }
    }

    fun stop() {
        manager?.cancel(notificationId)
        tone?.stop()
        tone = null
    }
}
