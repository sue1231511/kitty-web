package app.kitty.terminal.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase
import com.termux.terminal.TerminalSession
import java.util.concurrent.Executors

/** 由宿主 Application 提供终端通知使用的应用名。 */
interface TerminalAppNameProvider {
    val phoneAppName: String
}

/** A single, started + bound service owns the PTY, not the Activity or its composition. */
class TerminalService : Service() {
    sealed interface State {
        data class Starting(val message: String) : State
        data class Active(val session: TerminalSession) : State
        data class Failed(val reason: String) : State
        data class Exited(val code: Int) : State
    }

    interface Listener {
        fun stateChanged(state: State)
        fun screenUpdated()
        fun copy(text: String)
        fun paste()
    }

    inner class Connection : Binder() {
        fun attach(listener: Listener) {
            listeners.add(listener)
            listener.stateChanged(state)
        }
        fun detach(listener: Listener) { listeners.remove(listener) }
    }

    private val connection = Connection()
    private val listeners = mutableSetOf<Listener>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var state: State = State.Starting("正在启动终端…")
    private var started = false
    private var destroyed = false

    private val client = object : TermuxTerminalSessionClientBase() {
        override fun onTextChanged(changedSession: TerminalSession) {
            listeners.forEach { it.screenUpdated() }
        }
        override fun onColorsChanged(changedSession: TerminalSession) = onTextChanged(changedSession)
        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
            if (!text.isNullOrEmpty()) listeners.lastOrNull()?.copy(text)
        }
        override fun onPasteTextFromClipboard(session: TerminalSession?) {
            listeners.lastOrNull()?.paste()
        }
        override fun onSessionFinished(finishedSession: TerminalSession) {
            if ((state as? State.Active)?.session === finishedSession && !destroyed) {
                finish(State.Exited(finishedSession.exitStatus))
            }
        }
    }

    override fun onBind(intent: Intent) = connection

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (started) return START_NOT_STICKY
        started = true
        val channel = NotificationChannel("kitty.terminal", "终端会话", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(channel)
        val appName = (application as? TerminalAppNameProvider)?.phoneAppName?.takeIf { it.isNotBlank() }
            ?: applicationInfo.loadLabel(packageManager)
        val notification = Notification.Builder(this, channel.id)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle("${appName}终端")
            .setContentText("终端服务运行中，轻触返回")
            .setOngoing(true)
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.putExtra("page", "terminal")
            notification.setContentIntent(PendingIntent.getActivity(this, 101, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        startForeground(1, notification.build())
        publish(State.Starting("正在启动终端…"))
        worker.execute {
            try {
                val env = Bootstrap.prepare(applicationContext) { message ->
                    main.post { if (!destroyed) publish(State.Starting(message)) }
                }
                main.post { if (!destroyed) startSession(env) }
            } catch (e: Exception) {
                main.post { if (!destroyed) fail(e) }
            } catch (e: LinkageError) {
                main.post { if (!destroyed) fail(e) }
            }
        }
        return START_NOT_STICKY
    }

    private fun startSession(env: Array<String>) {
        val session = TerminalSession(Bootstrap.login.path, Bootstrap.home.path, arrayOf("-login"), env, 5000, client)
        try {
            // Start even if the view was detached during bootstrap. TerminalView will resize to pixels.
            session.updateSize(80, 24, 8, 16)
            publish(State.Active(session))
        } catch (e: RuntimeException) {
            session.finishIfRunning()
            fail(e)
        } catch (e: LinkageError) {
            session.finishIfRunning()
            fail(e)
        }
    }

    private fun publish(next: State) {
        state = next
        listeners.forEach { it.stateChanged(next) }
    }

    private fun fail(error: Throwable) {
        Log.e("KittyTerminal", "Failed to start terminal", error)
        finish(State.Failed(error.message ?: error.javaClass.simpleName))
    }

    private fun finish(result: State) {
        started = false
        publish(result)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        listeners.clear()
        (state as? State.Active)?.session?.finishIfRunning()
        worker.shutdown()
        super.onDestroy()
    }
}
