package app.kitty.band

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 手机开机、或者獭獭刚更新完：配对过就自动把手环连上（照 Gadgetbridge 的 AutoStartReceiver）。 */
class BandBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        BandRuntime.autoConnect(context)
    }
}
