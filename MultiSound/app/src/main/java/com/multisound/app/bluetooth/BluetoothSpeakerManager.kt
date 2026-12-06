package com.multisound.app.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.multisound.app.data.BtCapabilities
import com.multisound.app.data.BtSpeaker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Discovers Bluetooth audio devices, lists paired/connected ones and reports connection state.
 *
 * Android does not let an app connect an A2DP speaker or route audio to several of them itself,
 * so connecting is done through the system Bluetooth settings; this class only observes the result.
 */
@SuppressLint("MissingPermission")
class BluetoothSpeakerManager(private val context: Context) {

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val found = LinkedHashMap<String, BluetoothDevice>()
    private val rssiByAddress = HashMap<String, Int>()
    private var a2dp: BluetoothProfile? = null
    private var registered = false

    private val _speakers = MutableStateFlow<List<BtSpeaker>>(emptyList())
    val speakers: StateFlow<List<BtSpeaker>> = _speakers.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    val isSupported: Boolean get() = adapter != null
    val isEnabled: Boolean get() = adapter?.isEnabled == true

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = deviceFrom(intent) ?: return
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                    if (rssi != Short.MIN_VALUE) rssiByAddress[device.address] = rssi.toInt()
                    found[device.address] = device
                    refresh()
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    _scanning.value = false
                }
                else -> refresh()
            }
        }
    }

    private fun deviceFrom(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        }

    fun register() {
        if (registered) return
        registered = true
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        onPermissionsChanged()
    }

    fun release() {
        if (registered) {
            registered = false
            runCatching { context.unregisterReceiver(receiver) }
        }
        runCatching { adapter?.closeProfileProxy(BluetoothProfile.A2DP, a2dp) }
        a2dp = null
        runCatching { if (adapter?.isDiscovering == true) adapter.cancelDiscovery() }
    }

    /** Call after the Bluetooth permissions were granted. */
    fun onPermissionsChanged() {
        val a = adapter ?: return
        if (a2dp == null) {
            try {
                a.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        a2dp = proxy
                        refresh()
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        a2dp = null
                        refresh()
                    }
                }, BluetoothProfile.A2DP)
            } catch (e: SecurityException) {
                // Permission not granted yet.
            }
        }
        refresh()
    }

    fun startScan() {
        val a = adapter
        if (a == null) {
            _error.value = "This device has no Bluetooth."
            return
        }
        if (!a.isEnabled) {
            _error.value = "Turn Bluetooth on first."
            return
        }
        try {
            _error.value = null
            onPermissionsChanged()
            if (a.isDiscovering) a.cancelDiscovery()
            _scanning.value = a.startDiscovery()
            refresh()
        } catch (e: SecurityException) {
            _error.value = "Bluetooth permission is missing."
        }
    }

    fun stopScan() {
        try {
            if (adapter?.isDiscovering == true) adapter.cancelDiscovery()
        } catch (e: SecurityException) {
            // ignore
        }
        _scanning.value = false
    }

    /** Starts pairing with a speaker that is not paired yet. */
    fun pair(address: String) {
        try {
            val device = adapter?.getRemoteDevice(address) ?: return
            if (device.bondState == BluetoothDevice.BOND_NONE) device.createBond()
        } catch (e: Exception) {
            _error.value = "Could not start pairing: ${e.message}"
        }
    }

    fun isBonded(address: String): Boolean = try {
        adapter?.getRemoteDevice(address)?.bondState == BluetoothDevice.BOND_BONDED
    } catch (e: Exception) {
        false
    }

    private fun isAudioDevice(d: BluetoothDevice): Boolean =
        d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO

    private fun refresh() {
        val a = adapter
        if (a == null) {
            _speakers.value = emptyList()
            return
        }
        try {
            val connected: Set<String> =
                a2dp?.connectedDevices?.map { it.address }?.toSet() ?: emptySet()
            val result = LinkedHashMap<String, BtSpeaker>()
            val bonded = if (a.isEnabled) a.bondedDevices.orEmpty() else emptySet()
            for (d in bonded) {
                if (!isAudioDevice(d)) continue
                result[d.address] = BtSpeaker(
                    d.address, d.name ?: d.address, true, d.address in connected, rssiByAddress[d.address]
                )
            }
            for ((address, d) in found) {
                if (address in result || !isAudioDevice(d)) continue
                result[address] = BtSpeaker(
                    address, d.name ?: address, d.bondState == BluetoothDevice.BOND_BONDED,
                    address in connected, rssiByAddress[address]
                )
            }
            _speakers.value = result.values.sortedWith(
                compareByDescending<BtSpeaker> { it.connected }
                    .thenByDescending { it.bonded }
                    .thenBy { it.name.lowercase() }
            )
        } catch (e: SecurityException) {
            // Permission not granted yet; keep the previous list.
        }
    }

    fun capabilities(): BtCapabilities {
        val activeOutputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .count { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        return BtCapabilities(
            bluetoothOn = isEnabled,
            leAudio = feature("isLeAudioSupported"),
            auracastBroadcast = feature("isLeAudioBroadcastSourceSupported"),
            activeBluetoothOutputs = activeOutputs,
        )
    }

    /** Reads a BluetoothAdapter feature flag reflectively so the app also compiles/runs on older Android. */
    private fun feature(method: String): Boolean? {
        if (Build.VERSION.SDK_INT < 33) return false
        val a = adapter ?: return null
        return try {
            val code = BluetoothAdapter::class.java.getMethod(method).invoke(a) as Int
            val supported = Class.forName("android.bluetooth.BluetoothStatusCodes")
                .getField("FEATURE_SUPPORTED").getInt(null)
            code == supported
        } catch (e: Exception) {
            null
        }
    }

    // ---- Master volume (Android controls Bluetooth volume per output, not per app) ----

    fun masterVolume(): Float {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
    }

    fun setMasterVolume(fraction: Float) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC, (fraction.coerceIn(0f, 1f) * max).toInt(), 0
        )
    }
}
