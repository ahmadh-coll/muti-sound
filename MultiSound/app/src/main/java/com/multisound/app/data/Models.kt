package com.multisound.app.data

import android.net.Uri

enum class PlaybackMode { BLUETOOTH, WIFI }

data class Track(val uri: Uri, val title: String)

/** A Bluetooth audio device seen by the phone (paired and/or found by scanning). */
data class BtSpeaker(
    val address: String,
    val name: String,
    val bonded: Boolean,
    val connected: Boolean,
    val rssi: Int?,
)

/** What this phone's Bluetooth stack reports it can do. */
data class BtCapabilities(
    val bluetoothOn: Boolean,
    val leAudio: Boolean?,
    val auracastBroadcast: Boolean?,
    val activeBluetoothOutputs: Int,
)

/** A Wi-Fi sync speaker: another phone/tablet running MultiSound in Speaker mode. */
data class WifiSpeaker(
    val key: String,
    val name: String,
    val host: String,
    val port: Int,
    val selected: Boolean,
    val connected: Boolean,
    val volume: Float,
    val trimMs: Int,
    val status: String,
)
