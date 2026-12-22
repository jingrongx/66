package com.lvyoubao.app.data.walkie

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.BLE_COMPANY_ID
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.BLE_TYPE_LOC
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.BleRelayFrame
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * BLE 蓝牙低功耗控制面（无网多跳位置包与在线心跳接力）。
 *
 * - 使用 22 字节 Legacy Advertising Manufacturer Data，无需建连即可多机顺路接力；
 * - 内置 msgId LRU 去重与 TTL 限跳（默认 3 跳）+ 随机退避（80~320ms）防广播风暴；
 * - 权限缺失或设备不支持 BLE 时静默降级并给出清晰状态提示，不崩溃。
 */
class WalkieBleRelay(
    private val context: Context,
    private val onRemoteFrame: (frame: BleRelayFrame, rssiDbm: Int) -> Unit,
) {

    data class BleStatus(
        val active: Boolean = false,
        val available: Boolean = true,
        val relayedCount: Long = 0,
        val hint: String = "未开启",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val seen = WalkieTalkieProtocol.SeenCache(512)
    private val seq = AtomicInteger(Random.nextInt(1, 10000))

    private val _status = MutableStateFlow(BleStatus())
    val status: StateFlow<BleStatus> = _status.asStateFlow()

    @Volatile private var groupHash = 0
    @Volatile private var myNodeHash = 0
    @Volatile private var relayEnabled = true
    @Volatile private var scanner: BluetoothLeScanner? = null
    @Volatile private var advertiser: BluetoothLeAdvertiser? = null
    @Volatile private var scanCallback: ScanCallback? = null
    @Volatile private var activeAdvCallback: AdvertiseCallback? = null
    @Volatile private var broadcastJob: Job? = null

    @Volatile private var myLatProvider: () -> Double? = { null }
    @Volatile private var myLonProvider: () -> Double? = { null }
    @Volatile private var myAccProvider: () -> Float = { -1f }

    fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun start(
        groupId: String,
        nodeId: String,
        relayEnabled: Boolean,
        myLatProvider: () -> Double?,
        myLonProvider: () -> Double?,
        myAccProvider: () -> Float,
    ) {
        if (!hasBlePermissions()) {
            _status.value = BleStatus(active = false, available = true, hint = "缺少蓝牙权限")
            return
        }
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _status.value = BleStatus(active = false, available = adapter != null, hint = "蓝牙未打开")
            return
        }
        this.groupHash = WalkieTalkieProtocol.shortHash4(groupId)
        this.myNodeHash = WalkieTalkieProtocol.shortHash4(nodeId)
        this.relayEnabled = relayEnabled
        this.myLatProvider = myLatProvider
        this.myLonProvider = myLonProvider
        this.myAccProvider = myAccProvider
        stop()

        runCatching {
            val sc = adapter.bluetoothLeScanner
            val adv = adapter.bluetoothLeAdvertiser
            scanner = sc
            advertiser = adv
            if (sc == null) {
                _status.value = BleStatus(active = false, available = false, hint = "设备不支持 BLE 扫描")
                return
            }
            val filter = ScanFilter.Builder()
                .setManufacturerData(BLE_COMPANY_ID, byteArrayOf())
                .build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .build()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    val rec = result?.scanRecord ?: return
                    val data = rec.getManufacturerSpecificData(BLE_COMPANY_ID) ?: return
                    val frame = WalkieTalkieProtocol.decodeBleFrame(data, groupHash) ?: return
                    if (frame.nodeHash == myNodeHash) return
                    if (!seen.markIfNew(frame.msgId.toLong())) return
                    onRemoteFrame(frame, result.rssi)
                    if (this@WalkieBleRelay.relayEnabled && frame.ttl > 1 && adv != null) {
                        scope.launch {
                            delay(Random.nextLong(80L, 320L))
                            val fwd = frame.copy(ttl = frame.ttl - 1, hops = frame.hops + 1)
                            advertiseOnce(adv, fwd, durationMs = 1200L)
                            _status.value = _status.value.copy(relayedCount = _status.value.relayedCount + 1)
                        }
                    }
                }
            }
            scanCallback = cb
            sc.startScan(listOf(filter), settings, cb)

            // 周期性广播本机位置/在线心跳（每 6 秒广播 1.5 秒，低功耗）
            if (adv != null) {
                broadcastJob = scope.launch {
                    while (isActive) {
                        val lat = myLatProvider() ?: 0.0
                        val lon = myLonProvider() ?: 0.0
                        val rawAcc = myAccProvider()
                        val accByte = if (lat != 0.0 && rawAcc >= 0f) rawAcc.toInt().coerceIn(0, 254) else 255
                        val msgId = (myNodeHash xor seq.incrementAndGet())
                        seen.markIfNew(msgId.toLong())
                        val frame = BleRelayFrame(
                            groupHash = groupHash,
                            type = BLE_TYPE_LOC,
                            ttl = 3,
                            hops = 0,
                            msgId = msgId,
                            nodeHash = myNodeHash,
                            lat = lat,
                            lon = lon,
                            accuracyM = accByte,
                        )
                        advertiseOnce(adv, frame, durationMs = 1500L)
                        delay(6000L)
                    }
                }
            }
            _status.value = BleStatus(
                active = true,
                available = true,
                relayedCount = _status.value.relayedCount,
                hint = if (adv != null) "BLE 广播+扫描接力中" else "BLE 仅扫描接收中",
            )
            LogStore.log("walkie_ble", "BLE 位置接力已启动 group=$groupId")
        }.onFailure { e ->
            _status.value = BleStatus(active = false, available = true, hint = "BLE 启动失败：${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun advertiseOnce(adv: BluetoothLeAdvertiser, frame: BleRelayFrame, durationMs: Long) {
        if (!hasBlePermissions()) return
        runCatching {
            activeAdvCallback?.let { runCatching { adv.stopAdvertising(it) } }
            val payload = WalkieTalkieProtocol.encodeBleFrame(frame)
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addManufacturerData(BLE_COMPANY_ID, payload)
                .build()
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .setTimeout(durationMs.toInt().coerceIn(500, 3000))
                .build()
            val cb = object : AdvertiseCallback() {}
            activeAdvCallback = cb
            adv.startAdvertising(settings, data, cb)
            delay(durationMs)
            runCatching { adv.stopAdvertising(cb) }
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        broadcastJob?.cancel(); broadcastJob = null
        runCatching {
            if (hasBlePermissions()) {
                scanCallback?.let { scanner?.stopScan(it) }
                activeAdvCallback?.let { advertiser?.stopAdvertising(it) }
            }
        }
        scanCallback = null
        activeAdvCallback = null
        scanner = null
        advertiser = null
        _status.value = _status.value.copy(active = false, hint = "未开启")
    }

    fun updateRelayEnabled(enabled: Boolean) {
        relayEnabled = enabled
    }
}
