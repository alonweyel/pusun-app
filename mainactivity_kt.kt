package com.example.pusuncontroller

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_BLE_PERMISSIONS = 1001

        private val PRIMARY_SERVICE_UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        private val PRIMARY_WRITE_UUID   = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
        private val PRIMARY_NOTIFY_UUID  = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")

        private val FALLBACK_WRITE_SERVICE_UUID  = UUID.fromString("0000ffe5-0000-1000-8000-00805f9b34fb")
        private val FALLBACK_WRITE_CHAR_UUID     = UUID.fromString("0000ffe9-0000-1000-8000-00805f9b34fb")
        private val FALLBACK_NOTIFY_SERVICE_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        private val FALLBACK_NOTIFY_CHAR_UUID    = UUID.fromString("0000ffe4-0000-1000-8000-00805f9b34fb")

        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null

    private val txQueue = ConcurrentLinkedQueue<ByteArray>()
    @Volatile private var isWritingGatt = false

    private var pendingAcceptAll = false
    private var isScanning = false
    private var scanDialog: AlertDialog? = null
    private val foundDevices = mutableListOf<BluetoothDevice>()
    private val foundDeviceLabels = mutableListOf<String>()
    private var deviceListAdapter: ArrayAdapter<String>? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = btManager.adapter

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }

        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(AndroidBleBridge(), "AndroidBLE")
        webView.loadUrl("file:///android_asset/pusun-pb-mini-pro.html")
    }

    inner class AndroidBleBridge {
        @JavascriptInterface
        fun scanAndConnect(acceptAll: Boolean) {
            mainHandler.post {
                pendingAcceptAll = acceptAll
                if (hasBlePermissions()) startBleScan(acceptAll) else requestBlePermissions()
            }
        }

        @JavascriptInterface
        fun writeHex(hexString: String) {
            val bytes = hexToBytes(hexString)
            if (bytes.isEmpty()) return
            enqueueNativeTx(bytes)
        }

        @JavascriptInterface
        fun disconnect() {
            mainHandler.post { closeGatt() }
        }
    }

    private fun getRequiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun hasBlePermissions(): Boolean {
        return getRequiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBlePermissions() {
        ActivityCompat.requestPermissions(this, getRequiredPermissions(), REQ_BLE_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BLE_PERMISSIONS) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                startBleScan(pendingAcceptAll)
            } else {
                callJsError("נדרשות הרשאות Bluetooth כדי להתחבר למכונה")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan(acceptAll: Boolean) {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            callJsError("הפעל Bluetooth בטלפון ונסה שוב")
            return
        }
        bleScanner = adapter.bluetoothLeScanner
        if (bleScanner == null) {
            callJsError("סורק BLE אינו זמין במכשיר")
            return
        }

        stopBleScan()
        foundDevices.clear()
        foundDeviceLabels.clear()
        deviceListAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, foundDeviceLabels)

        scanDialog = AlertDialog.Builder(this)
            .setTitle(if (acceptAll) "סורק את כל מכשירי ה-Bluetooth..." else "מחפש מכונת Pusun (PB)...")
            .setAdapter(deviceListAdapter) { dialog, which ->
                stopBleScan()
                val chosen = foundDevices.getOrNull(which)
                dialog.dismiss()
                if (chosen != null) connectToDevice(chosen)
            }
            .setNegativeButton("ביטול") { dialog, _ ->
                stopBleScan()
                dialog.dismiss()
                callJsError("הסריקה בוטלה")
            }
            .setOnCancelListener {
                stopBleScan()
                callJsError("הסריקה בוטלה")
            }
            .create()

        scanDialog?.show()
        isScanning = true
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        bleScanner?.startScan(null, settings, scanCallback)

        mainHandler.postDelayed({
            if (isScanning) {
                stopBleScan()
                if (foundDevices.isEmpty()) {
                    scanDialog?.dismiss()
                    callJsError("לא נמצאה מכונה. ודא שהיא דולקת וקרובה אליך.")
                } else {
                    scanDialog?.setTitle("בחר מכונה להתחברות:")
                }
            }
        }, 10_000L)
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        if (isScanning) {
            try { bleScanner?.stopScan(scanCallback) } catch (_: Exception) {}
            isScanning = false
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val name = device.name?.trim() ?: ""
            if (!pendingAcceptAll && !name.contains("PB", ignoreCase = true)) return
            if (foundDevices.none { it.address == device.address }) {
                foundDevices.add(device)
                val displayName = if (name.isNotEmpty()) "$name  (${device.address})" else device.address
                mainHandler.post {
                    foundDeviceLabels.add(displayName)
                    deviceListAdapter?.notifyDataSetChanged()
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            mainHandler.post {
                stopBleScan()
                scanDialog?.dismiss()
                callJsError("סריקת Bluetooth נכשלה (קוד $errorCode)")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        closeGatt()
        callJsLog("Connecting to ${device.name ?: device.address}...", "info")
        bluetoothGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(this, false, gattCallback)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                callJsLog("GATT Connected. Discovering services...", "info")
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                closeGatt()
                callJs("window.onNativeBleDisconnected && window.onNativeBleDisconnected()")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                callJsError("שגיאה בגילוי שירותי Bluetooth (סטטוס $status)")
                closeGatt()
                return
            }

            var notifyChar: BluetoothGattCharacteristic? = null
            var protocolLabel = ""

            val primaryService = gatt.getService(PRIMARY_SERVICE_UUID)
            if (primaryService != null) {
                writeCharacteristic = primaryService.getCharacteristic(PRIMARY_WRITE_UUID)
                notifyChar = primaryService.getCharacteristic(PRIMARY_NOTIFY_UUID)
                protocolLabel = "Native PB9 (FFF0/FFF2)"
            }

            if (writeCharacteristic == null) {
                val fallbackWriteSvc = gatt.getService(FALLBACK_WRITE_SERVICE_UUID)
                writeCharacteristic = fallbackWriteSvc?.getCharacteristic(FALLBACK_WRITE_CHAR_UUID)
                val fallbackNotifySvc = gatt.getService(FALLBACK_NOTIFY_SERVICE_UUID)
                notifyChar = fallbackNotifySvc?.getCharacteristic(FALLBACK_NOTIFY_CHAR_UUID)
                protocolLabel = "Native PB Fallback (FFE5/FFE9)"
            }

            if (writeCharacteristic == null) {
                callJsError("לא נמצא ערוץ שליטה מתאים (FFF2 / FFE9) במכשיר")
                closeGatt()
                return
            }

            if (notifyChar != null) {
                gatt.setCharacteristicNotification(notifyChar, true)
                val descriptor = notifyChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(descriptor)
                    }
                }
            }

            val devName = gatt.device?.name?.trim() ?: "Pusun PB"
            callJs("window.onNativeBleConnected && window.onNativeBleConnected(${JSONObject.quote(devName)}, ${JSONObject.quote(protocolLabel)})")
        }

        // Serializes GATT writes so packets are never dropped during sequence/point sync
        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                callJsLog("GATT Write status=$status (retrying fallback)", "err")
            }
            mainHandler.postDelayed({
                isWritingGatt = false
                drainTxQueue()
            }, 45L)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            forwardNotifyToJs(value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            forwardNotifyToJs(data)
        }
    }

    private fun enqueueNativeTx(bytes: ByteArray) {
        txQueue.add(bytes)
        mainHandler.post { drainTxQueue() }
    }

    @SuppressLint("MissingPermission")
    private fun drainTxQueue() {
        if (isWritingGatt) return
        val gatt = bluetoothGatt ?: return
        val char = writeCharacteristic ?: return
        val next = txQueue.poll() ?: return

        isWritingGatt = true
        val hasNoResp = (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val hasDefault = (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
        val writeType = when {
            hasDefault -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            hasNoResp -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val res = gatt.writeCharacteristic(char, next, writeType)
                if (res != BluetoothStatusCodes.SUCCESS) {
                    callJsLog("writeCharacteristic failed code=$res", "err")
                    isWritingGatt = false
                }
            } else {
                @Suppress("DEPRECATION")
                char.writeType = writeType
                @Suppress("DEPRECATION")
                char.value = next
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
            // Safety fallback in case a firmware skips onCharacteristicWrite callback
            mainHandler.postDelayed({
                if (isWritingGatt) {
                    isWritingGatt = false
                    drainTxQueue()
                }
            }, 250L)
        } catch (e: Exception) {
            isWritingGatt = false
            callJsLog("Native Write Error: ${e.message}", "err")
            drainTxQueue()
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        txQueue.clear()
        isWritingGatt = false
        writeCharacteristic = null
        try {
            bluetoothGatt?.disconnect()
            bluetoothGatt?.close()
        } catch (_: Exception) {}
        bluetoothGatt = null
    }

    private fun forwardNotifyToJs(bytes: ByteArray) {
        val hex = bytes.joinToString("") { "%02X".format(it) }
        callJs("window.onNativeBleNotify && window.onNativeBleNotify(${JSONObject.quote(hex)})")
    }

    private fun callJsError(msg: String) {
        callJs("window.onNativeBleError && window.onNativeBleError(${JSONObject.quote(msg)})")
    }

    private fun callJsLog(msg: String, type: String) {
        callJs("window.onNativeBleLog && window.onNativeBleLog(${JSONObject.quote(msg)}, ${JSONObject.quote(type)})")
    }

    private fun callJs(script: String) {
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(Regex("[^0-9A-Fa-f]"), "")
        if (clean.length % 2 != 0) return ByteArray(0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    override fun onDestroy() {
        stopBleScan()
        closeGatt()
        super.onDestroy()
    }
}