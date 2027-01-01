package app.kitty.device

import android.Manifest.permission
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// buttplug 870a0a2f89d8c45ec0285ca387278c33a34ee84a / protocols/lovense.yml
// 仅使用 communication.btle 的广告条件，不把连接后的 GATT services 当成广播。
private object LovenseAdvertisement {
    private val services = setOf(
        "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
        "50300001-0024-4bd4-bbd5-a6920e4c5653",
        "57300001-0023-4bd4-bbd5-a6920e4c5653",
        "5a300001-0024-4bd4-bbd5-a6920e4c5653",
        "50300001-0023-4bd4-bbd5-a6920e4c5653",
        "53300001-0023-4bd4-bbd5-a6920e4c5653",
        "5a300001-0023-4bd4-bbd5-a6920e4c5653",
        "4f300001-0023-4bd4-bbd5-a6920e4c5653",
        "42300001-0023-4bd4-bbd5-a6920e4c5653",
        "43300001-0023-4bd4-bbd5-a6920e4c5653",
        "4c300001-0023-4bd4-bbd5-a6920e4c5653",
        "4c410001-0023-4bd4-bbd5-a6920e4c5653",
        "56300001-0023-4bd4-bbd5-a6920e4c5653",
        "58300001-0023-4bd4-bbd5-a6920e4c5653",
        "52300001-0023-4bd4-bbd5-a6920e4c5653",
        "46300001-0023-4bd4-bbd5-a6920e4c5653",
        "50300011-0023-4bd4-bbd5-a6920e4c5653",
        "4a300001-0023-4bd4-bbd5-a6920e4c5653",
        "45440001-0023-4bd4-bbd5-a6920e4c5653",
        "45420001-0023-4bd4-bbd5-a6920e4c5653",
        "54300001-0023-4bd4-bbd5-a6920e4c5653",
        "45490001-0023-4bd4-bbd5-a6920e4c5653",
        "4e300001-0023-4bd4-bbd5-a6920e4c5653",
        "45410001-0023-4bd4-bbd5-a6920e4c5653",
        "51300001-0023-4bd4-bbd5-a6920e4c5653",
        "45460001-0023-4bd4-bbd5-a6920e4c5653",
        "454c0001-0023-4bd4-bbd5-a6920e4c5653",
        "55300001-0023-4bd4-bbd5-a6920e4c5653",
        "53440001-0023-4bd4-bbd5-a6920e4c5653",
        "48300001-0023-4bd4-bbd5-a6920e4c5653",
        "46530001-0023-4bd4-bbd5-a6920e4c5653",
        "42410001-0023-4bd4-bbd5-a6920e4c5653",
        "43410001-0023-4bd4-bbd5-a6920e4c5653",
        "4f430001-0023-4bd4-bbd5-a6920e4c5653",
        "455a0001-0023-4bd4-bbd5-a6920e4c5653",
        "57440001-0023-4bd4-bbd5-a6920e4c5653",
        "414e0001-0023-4bd4-bbd5-a6920e4c5653",
        "51420001-0023-4bd4-bbd5-a6920e4c5653",
    ).mapTo(hashSetOf()) { ParcelUuid.fromString(it) }

    fun matches(record: ScanRecord): Boolean {
        val name = record.deviceName.orEmpty()
        if (name.startsWith("LVS-") || name.startsWith("LOVE-")) return true
        val data = record.getManufacturerSpecificData(620)
        if (data != null && data.size >= 2 && data[0] == 0xff.toByte() && data[1] == 0x21.toByte()) return true
        return record.serviceUuids?.any { it in services } == true
    }
}

internal fun Context.granted(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

internal fun Context.missingBlePermissions(): List<String> = buildList {
    // target 28 允许粗略位置。Android 12 起同时申请精确和粗略位置，附近设备独立申请。
    if (!granted(permission.ACCESS_COARSE_LOCATION) && !granted(permission.ACCESS_FINE_LOCATION)) {
        add(permission.ACCESS_COARSE_LOCATION)
        add(permission.ACCESS_FINE_LOCATION)
    } else if (Build.VERSION.SDK_INT >= 31) {
        if (!granted(permission.BLUETOOTH_SCAN)) add(permission.BLUETOOTH_SCAN)
        if (!granted(permission.BLUETOOTH_CONNECT)) add(permission.BLUETOOTH_CONNECT)
    }
}

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
internal fun Context.bleIssue(): String? = try {
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter
    when {
        adapter == null || !packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) -> "手机不支持低功耗蓝牙"
        missingBlePermissions().isNotEmpty() -> "请允许位置和附近设备权限"
        !adapter.isEnabled -> "请先打开蓝牙"
        !(if (Build.VERSION.SDK_INT >= 28) getSystemService(LocationManager::class.java)?.isLocationEnabled == true
          else Settings.Secure.getInt(contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0) -> "请打开系统定位开关后再扫描"
        else -> null
    }
} catch (_: RuntimeException) {
    "无法访问蓝牙，请检查系统权限和蓝牙开关"
}

internal data class Nearby(val address: String, val name: String, val rssi: Int)

@SuppressLint("MissingPermission")
internal class BleScan(private val context: Context) {
    val results = mutableStateMapOf<String, Nearby>()
    var scanning by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { stop() }
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null

    fun start() {
        if (scanning || DeviceSession.state.active || !stop()) return
        context.bleIssue()?.let { message = it; return }
        results.clear()
        try {
            val le = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
                ?: return report("蓝牙扫描不可用，请重新打开蓝牙")
            val listener = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (callback !== this || !scanning || !result.isConnectable) return
                    val ad = result.scanRecord ?: return
                    if (!LovenseAdvertisement.matches(ad)) return
                    val address = try { result.device.address } catch (_: SecurityException) {
                        stop(); message = "蓝牙授权已失效"; return
                    }
                    val name = ad.deviceName?.takeIf { it.isNotBlank() } ?: results[address]?.name ?: "未命名设备"
                    results[address] = Nearby(address, name, result.rssi)
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
                }

                override fun onScanFailed(errorCode: Int) {
                    if (callback !== this) return
                    report("扫描失败（$errorCode），请稍后重试并检查蓝牙权限")
                }
            }
            scanner = le
            callback = listener
            scanning = true
            message = "正在扫描附近的设备，最长 15 秒"
            le.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), listener)
            handler.postDelayed(timeout, 15_000)
        } catch (_: RuntimeException) {
            stop()
            message = "无法开始扫描，请检查蓝牙、定位和应用权限"
        }
    }

    private fun report(text: String) {
        handler.removeCallbacks(timeout)
        scanning = false
        callback = null
        scanner = null
        message = text
    }

    fun stop(): Boolean {
        val current = callback ?: return true
        handler.removeCallbacks(timeout)
        scanning = false
        try {
            scanner?.stopScan(current)
        } catch (_: RuntimeException) {
            message = "未能结束扫描，请检查蓝牙权限后重试"
            return false
        }
        report(if (results.isEmpty()) "没有发现匹配设备，请确认设备已开机且未被占用" else "扫描已结束")
        return true
    }
}
