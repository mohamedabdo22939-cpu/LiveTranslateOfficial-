package com.mohamed.livetranslate

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat

class BluetoothScoHelper(private val context: Context) {
    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun canUseBt(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else true
    }

    fun startSco(): Boolean {
        val am = audioManager ?: return false
        return try {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                var selected = false
                if (canUseBt()) {
                    val btDevice = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    }
                    if (btDevice != null) {
                        selected = am.setCommunicationDevice(btDevice)
                    }
                }
                if (!selected) {
                    am.isSpeakerphoneOn = false
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                }
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoAvailableOffCall) {
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = true
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun stopSco() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    am.clearCommunicationDevice()
                } catch (_: Throwable) {
                }
            }
            am.isSpeakerphoneOn = false
            @Suppress("DEPRECATION")
            am.stopBluetoothSco()
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = false
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {
        }
    }

    fun connectedBluetoothNames(): List<String> {
        val am = audioManager ?: return emptyList()
        val names = mutableListOf<String>()
        return try {
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.forEach { d ->
                if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                ) {
                    val n = d.productName?.toString()?.trim().orEmpty()
                    if (n.isNotEmpty() && !names.contains(n)) names.add(n)
                }
            }
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bm?.adapter
            if (names.isEmpty() && adapter != null && adapter.isEnabled && canUseBt()) {
                try {
                    adapter.bondedDevices?.forEach { dev ->
                        if (dev.name != null && !names.contains(dev.name)) {
                            names.add(dev.name)
                        }
                    }
                } catch (_: SecurityException) {
                }
            }
            names
        } catch (_: Throwable) {
            names
        }
    }
}
