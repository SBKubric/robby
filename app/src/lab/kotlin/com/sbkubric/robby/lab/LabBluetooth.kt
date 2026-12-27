package com.sbkubric.robby.lab

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** What the phone itself knows about the module chosen in the call settings. */
internal data class LabDevice(val permitted: Boolean = true, val selected: Boolean = true, val hfp: Boolean = false, val sco: Boolean = false)

@SuppressLint("MissingPermission") // Checked first; a permission withdrawn in between ends in SecurityException, handled by callers.
internal class LabBluetooth(private val app: Context) {
    private val adapter: BluetoothAdapter? = app.getSystemService(BluetoothManager::class.java)?.adapter
    @Volatile private var headset: BluetoothHeadset? = null
    private var requested = false

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            headset = proxy as? BluetoothHeadset
        }

        /** The proxy reconnects by itself; [close] and a new request are needed only after Bluetooth was off. */
        override fun onServiceDisconnected(profile: Int) {
            headset = null
        }
    }

    fun permitted(): Boolean = app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun look(address: String): LabDevice {
        if (!permitted()) return LabDevice(permitted = false, selected = address.isNotEmpty())
        val device = device(address) ?: return LabDevice(selected = false)
        return try {
            requestProxy()
            val hfp = connected(device)
            LabDevice(hfp = hfp, sco = hfp && headset?.isAudioConnected(device) == true)
        } catch (_: SecurityException) {
            LabDevice(permitted = false)
        }
    }

    /** 2.4, 1: SPP is opened only while the module is connected as a headset. The engine tries again later. */
    fun socket(address: String): LabSocket {
        val device = device(address)
        if (device == null || !permitted() || device.bondState != BluetoothDevice.BOND_BONDED || !connected(device)) {
            throw IOException("The module is not connected as a headset")
        }
        return SppSocket(device.createRfcommSocketToServiceRecord(SPP_UUID))
    }

    @Synchronized
    private fun requestProxy() {
        if (adapter?.isEnabled != true) {
            requested = false
            headset = null
        } else if (!requested) {
            requested = adapter.getProfileProxy(app, listener, BluetoothProfile.HEADSET)
        }
    }

    @Synchronized
    fun close() {
        headset?.let { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        headset = null
        requested = false
    }

    private fun connected(device: BluetoothDevice) = headset?.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED

    private fun device(address: String): BluetoothDevice? =
        if (BluetoothAdapter.checkBluetoothAddress(address)) adapter?.getRemoteDevice(address) else null

    private class SppSocket(private val socket: BluetoothSocket) : LabSocket {
        override val input: InputStream get() = socket.inputStream
        override val output: OutputStream get() = socket.outputStream
        override fun connect() = socket.connect()
        override fun close() = socket.close()
    }

    private companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    }
}
