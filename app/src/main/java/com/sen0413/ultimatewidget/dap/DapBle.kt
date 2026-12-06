package com.sen0413.ultimatewidget.dap

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Bluetooth LE side of the DAP link (permissions are checked by the screen before it calls
 * anything here): finding a player, connecting, pairing with a token, handing over Wi-Fi
 * credentials and commands, and watching the player's status.
 */
@SuppressLint("MissingPermission")
class DapBle(context: Context) {
    data class Found(val name: String, val address: String, val rssi: Int)

    private val app = context.applicationContext
    private val adapter: BluetoothAdapter? = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())

    fun isAvailable(): Boolean = adapter != null
    fun isEnabled(): Boolean = adapter?.isEnabled == true

    /** Players advertising our service within [timeoutMs]. */
    suspend fun scan(timeoutMs: Long = 10_000): List<Found> = suspendCancellableCoroutine { cont ->
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            cont.resume(emptyList())
            return@suspendCancellableCoroutine
        }
        val found = LinkedHashMap<String, Found>()
        val finished = AtomicBoolean(false)
        lateinit var callback: ScanCallback
        fun finish() {
            if (!finished.compareAndSet(false, true)) return
            runCatching { scanner.stopScan(callback) }
            if (cont.isActive) cont.resume(found.values.toList())
        }
        callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device.name ?: DapProtocol.DEVICE_PREFIX.trimEnd('-')
                found[result.device.address] = Found(name, result.device.address, result.rssi)
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "scan failed: $errorCode")
                finish()
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(DapProtocol.SERVICE))).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(listOf(filter), settings, callback)
        } catch (t: Throwable) {
            Log.w(TAG, "startScan failed", t)
            finish()
            return@suspendCancellableCoroutine
        }
        main.postDelayed({ finish() }, timeoutMs)
        cont.invokeOnCancellation { finish() }
    }

    /** Connects to a player; null when it could not be reached after a few tries. */
    suspend fun connect(address: String): Link? {
        val device = try { adapter?.getRemoteDevice(address) } catch (e: IllegalArgumentException) { null } ?: return null
        repeat(3) {
            val link = Link(app, device)
            if (link.open()) return link
            link.close()
            delay(600)
        }
        return null
    }

    /** One open connection to a player. */
    @Suppress("DEPRECATION")
    class Link internal constructor(private val app: Context, private val device: BluetoothDevice) {
        private var gatt: BluetoothGatt? = null
        private var service: BluetoothGattService? = null
        private val mutex = Mutex()
        @Volatile private var pending: CompletableDeferred<Int>? = null
        @Volatile private var readValue: ByteArray? = null
        @Volatile private var connectResult: CompletableDeferred<Boolean>? = null

        private val _status = MutableStateFlow<DapStatus?>(null)
        val status: StateFlow<DapStatus?> = _status.asStateFlow()

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    _connected.value = true
                    connectResult?.complete(true)
                } else {
                    _connected.value = false
                    connectResult?.complete(false)
                    pending?.complete(-3)
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { pending?.complete(status) }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { pending?.complete(status) }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { pending?.complete(status) }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { pending?.complete(status) }

            @Deprecated("Used on Android 12 and older")
            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                readValue = c.value
                pending?.complete(status)
            }

            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                readValue = value
                pending?.complete(status)
            }

            @Deprecated("Used on Android 12 and older")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                c.value?.let(::onNotify)
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                onNotify(value)
            }
        }

        private fun onNotify(value: ByteArray) {
            DapStatus.parse(String(value, Charsets.UTF_8))?.let { _status.value = it }
        }

        private suspend fun op(timeoutMs: Long = 8_000, start: () -> Boolean): Int = mutex.withLock {
            val done = CompletableDeferred<Int>()
            pending = done
            if (!start()) {
                pending = null
                return@withLock -1
            }
            val result = withTimeoutOrNull(timeoutMs) { done.await() } ?: -2
            pending = null
            result
        }

        /** Connects, negotiates a larger message size, finds the service and turns on status updates. */
        suspend fun open(): Boolean {
            val result = CompletableDeferred<Boolean>()
            connectResult = result
            gatt = device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (withTimeoutOrNull(12_000) { result.await() } != true) return false
            val g = gatt ?: return false
            op { g.requestMtu(DapProtocol.MTU) }
            if (op { g.discoverServices() } != BluetoothGatt.GATT_SUCCESS) return false
            service = g.getService(UUID.fromString(DapProtocol.SERVICE)) ?: return false
            val statusChar = characteristic(DapProtocol.STATUS) ?: return false
            g.setCharacteristicNotification(statusChar, true)
            val cccd = statusChar.getDescriptor(UUID.fromString(DapProtocol.CCCD))
            if (cccd != null) {
                op {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        g.writeDescriptor(cccd)
                    }
                }
            }
            readStatus()
            return true
        }

        private fun characteristic(uuid: String): BluetoothGattCharacteristic? =
            service?.getCharacteristic(UUID.fromString(uuid))

        /** Reads the status once (also done automatically when the player notifies). */
        suspend fun readStatus(): DapStatus? {
            val g = gatt ?: return null
            val c = characteristic(DapProtocol.STATUS) ?: return null
            readValue = null
            if (op { g.readCharacteristic(c) } != BluetoothGatt.GATT_SUCCESS) return _status.value
            val parsed = readValue?.let { DapStatus.parse(String(it, Charsets.UTF_8)) }
            if (parsed != null) _status.value = parsed
            return parsed ?: _status.value
        }

        private suspend fun write(uuid: String, text: String): Boolean {
            val g = gatt ?: return false
            val c = characteristic(uuid) ?: return false
            val bytes = text.toByteArray(Charsets.UTF_8)
            val result = op {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                } else {
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    c.value = bytes
                    g.writeCharacteristic(c)
                }
            }
            return result == BluetoothGatt.GATT_SUCCESS
        }

        /** Proves (or sets) the pairing token. True when the player now treats this connection as paired. */
        suspend fun authenticate(token: String): Boolean {
            if (!write(DapProtocol.PAIR, DapProtocol.pairJson(token))) return false
            repeat(6) {
                val s = readStatus()
                if (s != null && s.auth) return true
                delay(400)
            }
            return false
        }

        suspend fun sendWifi(ssid: String, pass: String): Boolean = write(DapProtocol.WIFI, DapProtocol.wifiJson(ssid, pass))

        suspend fun sendCommand(json: String): Boolean = write(DapProtocol.CMD, json)

        /** Waits until the player reports a status matching [test]; null on timeout. */
        suspend fun waitFor(timeoutMs: Long, test: (DapStatus) -> Boolean): DapStatus? =
            withTimeoutOrNull(timeoutMs) { status.first { it != null && test(it) } }

        fun close() {
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
            gatt = null
            _connected.value = false
        }
    }

    private companion object {
        const val TAG = "DapBle"
    }
}
