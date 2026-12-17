package com.obdscanner.app

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult as BleScanResult
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.obdscanner.core.Elm327
import com.obdscanner.core.ObdTransport
import com.obdscanner.core.Pids
import com.obdscanner.core.ScanResult
import com.obdscanner.core.Scanner
import com.obdscanner.core.SimulatorTransport
import com.obdscanner.core.Units
import com.obdscanner.core.buildReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class ConnectionMode(val label: String) {
    CLASSIC("Bluetooth (paired)"),
    BLE("Bluetooth LE"),
    DEMO("Demo car"),
}

data class DeviceItem(val name: String, val address: String, val device: BluetoothDevice?)

private val OBD_NAME_HINTS = listOf("OBD", "ELM", "VGATE", "ICAR", "VEEPEAK", "VLINK", "V-LINK", "KONNWEI", "SCAN", "CAR")

private fun looksLikeObd(name: String) = OBD_NAME_HINTS.any { name.uppercase().contains(it) }

@SuppressLint("MissingPermission")
class ScannerViewModel(app: Application) : AndroidViewModel(app) {

    var mode by mutableStateOf(ConnectionMode.CLASSIC)
    var connected by mutableStateOf(false)
        private set
    var connectedName by mutableStateOf("")
        private set
    var busy by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    var result by mutableStateOf<ScanResult?>(null)
        private set
    var units by mutableStateOf(Units.IMPERIAL)
    var liveRunning by mutableStateOf(false)
        private set
    var bleScanning by mutableStateOf(false)
        private set

    val pairedDevices = mutableStateListOf<DeviceItem>()
    val bleDevices = mutableStateListOf<DeviceItem>()
    val liveValues = mutableStateMapOf<Int, Double>()
    val log = mutableStateListOf<String>()

    var supportedPids by mutableStateOf<Set<Int>>(emptySet())
        private set
    var adapterInfo by mutableStateOf("")
        private set
    var protocolInfo by mutableStateOf("")
        private set

    /** All adapter traffic runs on one background thread, one command at a time. */
    private val obdThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private var transport: ObdTransport? = null
    private var scanner: Scanner? = null
    private var liveJob: Job? = null

    private val btAdapter: BluetoothAdapter?
        get() = (getApplication<Application>().getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?)?.adapter

    private fun addLog(dir: String, text: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$time $dir ${text.replace("\r", " | ")}"
        viewModelScope.launch(Dispatchers.Main) {
            log.add(line)
            if (log.size > 500) log.removeRange(0, log.size - 500)
        }
    }

    private fun bluetoothReady(): BluetoothAdapter? {
        val a = btAdapter
        when {
            a == null -> message = "This phone has no Bluetooth adapter."
            !a.isEnabled -> message = "Bluetooth is off. Turn it on in Settings, then try again."
            else -> return a
        }
        return null
    }

    fun loadPairedDevices() {
        val a = bluetoothReady() ?: return
        val items = try {
            a.bondedDevices.orEmpty().map { DeviceItem(it.name ?: "Unknown", it.address, it) }
        } catch (e: SecurityException) {
            message = "Bluetooth permission is needed to list paired devices."
            return
        }
        pairedDevices.clear()
        pairedDevices.addAll(items.sortedByDescending { looksLikeObd(it.name) })
    }

    private val bleCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: BleScanResult) {
            val name = r.scanRecord?.deviceName ?: r.device.name ?: return
            if (bleDevices.none { it.address == r.device.address }) {
                bleDevices.add(DeviceItem(name, r.device.address, r.device))
                bleDevices.sortByDescending { looksLikeObd(it.name) }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            bleScanning = false
            message = "Bluetooth scan failed (code $errorCode). Try turning Bluetooth off and on."
        }
    }

    fun startBleScan() {
        val a = bluetoothReady() ?: return
        val leScanner = a.bluetoothLeScanner ?: run { message = "Bluetooth LE is not available."; return }
        if (bleScanning) return
        bleDevices.clear()
        try {
            leScanner.startScan(bleCallback)
        } catch (e: SecurityException) {
            message = "Bluetooth permission is needed to scan."
            return
        }
        bleScanning = true
        viewModelScope.launch {
            delay(10_000)
            stopBleScan()
        }
    }

    fun stopBleScan() {
        if (!bleScanning) return
        try { btAdapter?.bluetoothLeScanner?.stopScan(bleCallback) } catch (_: Exception) { }
        bleScanning = false
    }

    fun connect(item: DeviceItem?) {
        if (busy != null) return
        stopBleScan()
        val app = getApplication<Application>()
        viewModelScope.launch {
            busy = "Connecting to ${item?.name ?: "demo car"}..."
            try {
                withContext(obdThread) {
                    closeTransport()
                    val t: ObdTransport = when (mode) {
                        ConnectionMode.DEMO -> SimulatorTransport()
                        ConnectionMode.CLASSIC -> ClassicBluetoothTransport(btAdapter!!, item!!.device!!).also { it.connect() }
                        ConnectionMode.BLE -> BleTransport(app, item!!.device!!).also { it.connect() }
                    }
                    transport = t
                    val s = Scanner(Elm327(t, ::addLog))
                    try {
                        s.connect()
                    } catch (e: Exception) {
                        t.close()
                        transport = null
                        throw e
                    }
                    scanner = s
                }
                val s = scanner!!
                connected = true
                connectedName = item?.name ?: "Demo car"
                supportedPids = s.supportedPids
                adapterInfo = s.elm.adapterVersion
                protocolInfo = s.elm.protocolName
                message = "Connected to $connectedName. Reading codes..."
                runFullScanInternal()
            } catch (e: Exception) {
                message = e.message ?: "Connection failed."
            } finally {
                busy = null
            }
        }
    }

    private fun closeTransport() {
        try { transport?.close() } catch (_: Exception) { }
        transport = null
        scanner = null
    }

    fun disconnect() {
        stopLive()
        viewModelScope.launch {
            withContext(obdThread) { closeTransport() }
            connected = false
            connectedName = ""
            liveValues.clear()
            message = "Disconnected."
        }
    }

    private suspend fun runFullScanInternal() {
        val s = scanner ?: return
        busy = "Reading trouble codes and analyzing..."
        try {
            result = withContext(obdThread) { s.fullScan() }
            val n = result?.codes?.size ?: 0
            message = if (n == 0) "Scan complete: no trouble codes." else "Scan complete: $n code(s) found."
        } catch (e: Exception) {
            message = "Scan failed: ${e.message}"
        }
    }

    fun readCodes() {
        if (busy != null || scanner == null) return
        stopLive()
        viewModelScope.launch {
            try { runFullScanInternal() } finally { busy = null }
        }
    }

    fun clearCodes() {
        val s = scanner ?: return
        if (busy != null) return
        stopLive()
        viewModelScope.launch {
            busy = "Clearing codes..."
            try {
                val ok = withContext(obdThread) { s.clearCodes() }
                message = if (ok) "Codes cleared. Re-reading..." else "The car did not confirm the clear. Make sure the engine is OFF with the key ON."
                runFullScanInternal()
            } catch (e: Exception) {
                message = "Clear failed: ${e.message}"
            } finally {
                busy = null
            }
        }
    }

    fun livePids(): List<Int> = Pids.all.map { it.pid }.filter { supportedPids.isEmpty() || it in supportedPids }

    fun startLive() {
        val s = scanner ?: return
        if (liveRunning || busy != null) return
        liveRunning = true
        liveJob = viewModelScope.launch {
            val pids = livePids()
            var failures = 0
            while (isActive && liveRunning) {
                for (pid in pids) {
                    if (!liveRunning) break
                    try {
                        val v = withContext(obdThread) { s.readPid(pid) }
                        if (v != null) liveValues[pid] = v
                        failures = 0
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (++failures >= 5) {
                            message = "Live data stopped: ${e.message}"
                            liveRunning = false
                        }
                    }
                }
            }
        }
    }

    fun stopLive() {
        liveRunning = false
        liveJob?.cancel()
        liveJob = null
    }

    fun sendRaw(command: String) {
        val t = transport ?: run { message = "Connect first."; return }
        if (busy != null) return
        viewModelScope.launch {
            try {
                withContext(obdThread) { Elm327(t, ::addLog).sendRaw(command.trim().uppercase(), 10_000) }
            } catch (e: Exception) {
                addLog("!!", e.message ?: "error")
            }
        }
    }

    fun shareReport(context: Context) {
        val r = result ?: run { message = "Read codes first."; return }
        val text = buildReport(r, units)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "OBD2 diagnostic report" + (r.vin?.let { " - $it" } ?: ""))
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(send, "Share report"))
    }

    override fun onCleared() {
        stopLive()
        stopBleScan()
        closeTransport()
        obdThread.close()
    }
}
