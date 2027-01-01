package app.kitty.band.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import app.kitty.band.spp.LinkHost
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/**
 * 链路用的那条后台线程：收包、发命令、定时都在它上面按先后执行。
 * 这样链路里的状态不用加锁。
 */
internal class QueueHost(name: String = "kitty-band") : LinkHost {
    private val thread = HandlerThread(name).apply { start() }
    private val handler = Handler(thread.looper)

    override fun post(task: () -> Unit) {
        handler.post(task)
    }

    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
        val runnable = Runnable(task)
        handler.postDelayed(runnable, delayMs)
        return { handler.removeCallbacks(runnable) }
    }

    /** 放弃还没执行的任务并结束这条线程。 */
    fun quit() {
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }
}

/** 蓝牙没开时 [bluetoothIssue] 给的那句话，调用方靠它认出“等蓝牙打开再连”。 */
internal const val BLUETOOTH_OFF = "请先打开蓝牙"

/** 手机这边可以主动检查的蓝牙状况；没问题返回 null。 */
internal fun Context.bluetoothIssue(): String? = try {
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter
    when {
        adapter == null -> "手机不支持蓝牙"
        !adapter.isEnabled -> BLUETOOTH_OFF
        else -> null
    }
} catch (_: RuntimeException) {
    "无法访问蓝牙，请检查蓝牙权限"
}

/**
 * 经典蓝牙串口（SPP）上的连接，照上游 AbstractBTBRDeviceSupport 的做法：
 * 用串口服务的标准 UUID 建套接字，连上后一条线程专门读。
 *
 * 这里只有收发，不认识协议；解包和握手交给 BandLink。
 */
internal class SppTransport(
    private val context: Context,
    private val host: QueueHost,
    private val onBytes: (ByteArray) -> Unit,
    private val onOpen: () -> Unit,
    private val onLost: (String?) -> Unit,
) {
    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var output: OutputStream? = null

    /** 每连一次加一。旧的读线程靠它知道自己是过期的。 */
    @Volatile
    private var generation = 0

    /** BandLink 写一帧时调用，在链路线程上。写不出去返回 false，链路会当作断了。 */
    fun write(frame: ByteArray): Boolean {
        val stream = output ?: return false
        return try {
            stream.write(frame)
            stream.flush()
            true
        } catch (_: IOException) {
            false
        }
    }

    /** 连一只已经在系统里配过对的手环。会先关掉已有的连接。 */
    @SuppressLint("MissingPermission")
    fun open(address: String) {
        close()
        val mine = generation
        val device = try {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)
        } catch (_: RuntimeException) {
            null
        }
        if (device == null) {
            lost(mine, "找不到这只手环，请确认它还在系统的蓝牙配对列表里")
            return
        }

        Thread({
            try {
                connectAndRead(mine, device)
            } catch (e: Exception) {
                lost(mine, reason(e))
            }
        }, "kitty-band-io").start()
    }

    /** 主动断开，或者换一只手环之前。 */
    fun close() {
        generation++
        output = null
        socket?.let { runCatching { it.close() } }
        socket = null
    }

    @SuppressLint("MissingPermission")
    private fun connectAndRead(mine: Int, device: BluetoothDevice) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        // 发现设备的时候串口连不上，所以先停掉
        runCatching { adapter?.cancelDiscovery() }
        val fresh = device.createRfcommSocketToServiceRecord(SPP_UUID)
        socket = fresh

        // connect 会一直阻塞到连上或者出错；到时间没连上就把套接字关掉，让它醒来
        val watchdog = Thread {
            runCatching {
                Thread.sleep(CONNECT_TIMEOUT_MILLIS)
                if (!fresh.isConnected) fresh.close()
            }
        }.apply { isDaemon = true }
        watchdog.start()

        fresh.connect()
        if (mine != generation) {
            fresh.close()
            return
        }

        val input = fresh.inputStream
        output = fresh.outputStream
        host.post { onOpen() }

        val buffer = ByteArray(4096)
        while (mine == generation) {
            val count = input.read(buffer)
            if (count < 0) throw EOFException("手环断开了串口")
            onBytes(buffer.copyOf(count))
        }
        fresh.close()
    }

    private fun lost(mine: Int, reason: String?) {
        if (mine != generation) return
        close()
        host.post { onLost(reason) }
    }

    private fun reason(e: Exception): String = when (e) {
        is SecurityException -> "没有蓝牙权限，请允许“附近设备”后再连接"
        is InterruptedException -> "连接已取消"
        else -> "连不上手环。请确认它在附近、已在系统蓝牙里配对，并且没有别的应用正连着它"
    }

    companion object {
        /** 串口服务的标准 UUID，和上游 XiaomiUuids 里的一样。 */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val CONNECT_TIMEOUT_MILLIS = 15_000L
    }
}
