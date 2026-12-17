package com.obdscanner.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import com.obdscanner.core.ObdTransport
import com.obdscanner.core.TransportException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** Classic Bluetooth (SPP serial) ELM327 adapter. The adapter must be paired in phone Settings first. */
@SuppressLint("MissingPermission")
class ClassicBluetoothTransport(
    private val adapter: BluetoothAdapter,
    private val device: BluetoothDevice,
) : ObdTransport {
    private var socket: BluetoothSocket? = null

    fun connect() {
        adapter.cancelDiscovery()
        val attempts: List<() -> BluetoothSocket> = listOf(
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            { // Fallback used by many cheap ELM327 clones: connect directly to RFCOMM channel 1.
                device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    .invoke(device, 1) as BluetoothSocket
            },
        )
        var last: Exception? = null
        for (make in attempts) {
            try {
                val s = make()
                s.connect()
                socket = s
                return
            } catch (e: Exception) {
                last = e
            }
        }
        throw TransportException(
            "Could not connect to ${device.name ?: device.address}. Make sure the adapter is plugged in, " +
                "the ignition is ON, and no other app is connected to it.",
            last,
        )
    }

    override fun write(data: ByteArray) {
        try {
            val out = socket?.outputStream ?: throw TransportException("Not connected")
            out.write(data)
            out.flush()
        } catch (e: IOException) {
            throw TransportException("Bluetooth connection lost.", e)
        }
    }

    override fun read(timeoutMs: Long): ByteArray {
        val input = socket?.inputStream ?: throw TransportException("Not connected")
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < deadline) {
                val n = input.available()
                if (n > 0) {
                    val buf = ByteArray(n)
                    val read = input.read(buf)
                    return buf.copyOf(maxOf(read, 0))
                }
                Thread.sleep(10)
            }
        } catch (e: IOException) {
            throw TransportException("Bluetooth connection lost.", e)
        }
        return ByteArray(0)
    }

    override fun clearInput() {
        try {
            val input = socket?.inputStream ?: return
            while (input.available() > 0) input.read(ByteArray(input.available()))
        } catch (_: IOException) {
        }
    }

    override fun close() {
        try { socket?.close() } catch (_: IOException) { }
        socket = null
    }
}

/** Bluetooth Low Energy ELM327 adapter (Vgate iCar Pro BLE, Veepeak BLE, OBDLink CX, etc.). */
@SuppressLint("MissingPermission")
class BleTransport(
    private val context: Context,
    private val device: BluetoothDevice,
) : ObdTransport {
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val rx = ByteArrayOutputStream()
    private val lock = Object()
    private val ready = CountDownLatch(1)
    private val writeSlot = Semaphore(1)
    @Volatile private var error: String? = null
    @Volatile private var disconnected = false

    // Known UART-style services used by BLE OBD2 adapters: (service, notify char, write char)
    private val knownUarts = listOf(
        Triple("0000fff0", "0000fff1", "0000fff2"),
        Triple("0000ffe0", "0000ffe1", "0000ffe1"),
        Triple("000018f0", "00002af0", "00002af1"),
    )

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                disconnected = true
                if (ready.count > 0) { error = "The adapter disconnected (status $status)."; ready.countDown() }
                synchronized(lock) { lock.notifyAll() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val pair = findUart(g)
            if (pair == null) {
                error = "This Bluetooth device doesn't look like an OBD2 adapter (no serial service found)."
                ready.countDown()
                return
            }
            val (notify, write) = pair
            writeChar = write
            g.setCharacteristicNotification(notify, true)
            val cccd = notify.getDescriptor(CCCD_UUID)
            if (cccd == null) { ready.countDown(); return }
            val value = if (notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, value)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ready.countDown()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeSlot.release()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            received(value)
        }

        @Deprecated("Used on Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return // newer callback above handles it
            @Suppress("DEPRECATION")
            c.value?.let { received(it) }
        }
    }

    private fun received(data: ByteArray) {
        synchronized(lock) {
            rx.write(data)
            lock.notifyAll()
        }
    }

    private fun findUart(g: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        for ((svc, n, w) in knownUarts) {
            val service = g.services.firstOrNull { it.uuid.toString().startsWith(svc) } ?: continue
            val notify = service.characteristics.firstOrNull { it.uuid.toString().startsWith(n) }
            val write = service.characteristics.firstOrNull { it.uuid.toString().startsWith(w) }
            if (notify != null && write != null) return notify to write
        }
        val skip = setOf("1800", "1801", "180a", "180f")
        for (service in g.services) {
            if (service.uuid.toString().substring(4, 8) in skip) continue
            val notify = service.characteristics.firstOrNull {
                it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            }
            val write = service.characteristics.firstOrNull {
                it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            }
            if (notify != null && write != null) return notify to write
        }
        return null
    }

    fun connect() {
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (!ready.await(20, TimeUnit.SECONDS)) {
            close()
            throw TransportException("Timed out connecting to the BLE adapter. Is the ignition ON and the adapter's light on?")
        }
        error?.let { close(); throw TransportException(it) }
    }

    override fun write(data: ByteArray) {
        val g = gatt ?: throw TransportException("Not connected")
        val c = writeChar ?: throw TransportException("Not connected")
        val noResponse = c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        val type = if (noResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        for (chunk in data.toList().chunked(20)) {
            if (disconnected) throw TransportException("Bluetooth connection lost.")
            if (!writeSlot.tryAcquire(3, TimeUnit.SECONDS)) throw TransportException("BLE write timed out.")
            val bytes = chunk.toByteArray()
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, bytes, type) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.value = bytes
                c.writeType = type
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            if (!ok) { writeSlot.release(); throw TransportException("BLE write failed.") }
        }
    }

    override fun read(timeoutMs: Long): ByteArray {
        synchronized(lock) {
            if (rx.size() == 0 && !disconnected) lock.wait(timeoutMs)
            if (disconnected && rx.size() == 0) throw TransportException("Bluetooth connection lost.")
            val bytes = rx.toByteArray()
            rx.reset()
            return bytes
        }
    }

    override fun clearInput() {
        synchronized(lock) { rx.reset() }
    }

    override fun close() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }
}
