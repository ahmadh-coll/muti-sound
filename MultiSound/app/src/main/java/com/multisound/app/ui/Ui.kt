package com.multisound.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.multisound.app.MainViewModel
import com.multisound.app.data.PlaybackMode
import com.multisound.app.sync.ReceiverService

private fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun MultiSoundApp(vm: MainViewModel = viewModel()) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val titles = listOf("Player", "Bluetooth", "Wi-Fi", "Speaker")
    val icons = listOf("♪", "B", "≈", "◉")
    Scaffold(
        bottomBar = {
            NavigationBar {
                titles.forEachIndexed { i, title ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Text(icons[i]) },
                        label = { Text(title) },
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (tab) {
                0 -> PlayerScreen(vm)
                1 -> BluetoothScreen(vm)
                2 -> WifiScreen(vm)
                else -> SpeakerScreen()
            }
        }
    }
}

// ------------------------------------------------------------------------------------------ Player

@Composable
fun PlayerScreen(vm: MainViewModel) {
    val tracks by vm.tracks.collectAsStateWithLifecycle()
    val index by vm.index.collectAsStateWithLifecycle()
    val mode by vm.mode.collectAsStateWithLifecycle()
    val playing by vm.playing.collectAsStateWithLifecycle()
    val pos by vm.positionMs.collectAsStateWithLifecycle()
    val dur by vm.durationMs.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val hostError by vm.host.error.collectAsStateWithLifecycle()
    val wifiSpeakers by vm.host.speakers.collectAsStateWithLifecycle()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.addTracks(uris)
    }
    var seeking by remember { mutableStateOf(false) }
    var seekValue by remember { mutableFloatStateOf(0f) }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("MultiSound", style = MaterialTheme.typography.headlineMedium)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode == PlaybackMode.BLUETOOTH,
                onClick = { vm.setMode(PlaybackMode.BLUETOOTH) },
                label = { Text("Bluetooth / phone") },
            )
            FilterChip(
                selected = mode == PlaybackMode.WIFI,
                onClick = { vm.setMode(PlaybackMode.WIFI) },
                label = { Text("Wi-Fi sync") },
            )
        }
        Text(
            if (mode == PlaybackMode.BLUETOOTH) {
                "Plays through whatever Android is connected to (speaker, headphones or Bluetooth speaker)."
            } else {
                val connected = wifiSpeakers.count { it.selected && it.connected }
                "Streams in sync to $connected connected Wi-Fi speaker(s). Choose speakers on the Wi-Fi tab."
            },
            style = MaterialTheme.typography.bodySmall,
        )

        OutlinedButton(onClick = { picker.launch(arrayOf("audio/*")) }) { Text("Add songs") }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (tracks.isEmpty()) {
                Text("No songs yet. Tap “Add songs” to pick music from your phone.")
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(tracks) { i, t ->
                        Text(
                            text = (if (i == index) "▶  " else "") + t.title,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { vm.playIndex(i) }
                                .padding(vertical = 12.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (i == index) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                        HorizontalDivider()
                    }
                }
            }
        }

        (msg ?: hostError)?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        Text(
            tracks.getOrNull(index)?.title ?: "Nothing selected",
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Slider(
            value = if (seeking) seekValue else pos.toFloat(),
            onValueChange = {
                seeking = true
                seekValue = it
            },
            onValueChangeFinished = {
                vm.seekTo(seekValue.toLong())
                seeking = false
            },
            valueRange = 0f..maxOf(dur, 1L).toFloat(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatTime(if (seeking) seekValue.toLong() else pos), style = MaterialTheme.typography.bodySmall)
            Text(formatTime(dur), style = MaterialTheme.typography.bodySmall)
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(onClick = { vm.previous() }) { Text("⏮") }
            Button(onClick = { vm.togglePlay() }) { Text(if (playing) "Pause" else "Play") }
            OutlinedButton(onClick = { vm.next() }) { Text("⏭") }
        }
    }
}

// ------------------------------------------------------------------------------------------ Bluetooth

@Composable
fun BluetoothScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val speakers by vm.bt.speakers.collectAsStateWithLifecycle()
    val scanning by vm.bt.scanning.collectAsStateWithLifecycle()
    val error by vm.bt.error.collectAsStateWithLifecycle()
    val selected by vm.selectedBt.collectAsStateWithLifecycle()
    val volume by vm.volume.collectAsStateWithLifecycle()
    val caps = remember(speakers, scanning) { vm.bt.capabilities() }

    val permissions = if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    fun hasPermissions() = permissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        vm.bt.onPermissionsChanged()
        if (result.values.all { it }) vm.bt.startScan()
    }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Bluetooth speakers", style = MaterialTheme.typography.headlineSmall)

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("What this phone supports", style = MaterialTheme.typography.titleSmall)
                Text("Bluetooth: " + if (caps.bluetoothOn) "on" else "off", style = MaterialTheme.typography.bodySmall)
                Text("LE Audio: " + yesNo(caps.leAudio), style = MaterialTheme.typography.bodySmall)
                Text("Auracast broadcast: " + yesNo(caps.auracastBroadcast), style = MaterialTheme.typography.bodySmall)
                Text(
                    "Speakers receiving audio right now: ${caps.activeBluetoothOutputs}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Android decides how many classic Bluetooth speakers can play at once (often one, " +
                        "two on some Samsung phones). For true multi-speaker playback on any phone use Wi-Fi sync.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { if (hasPermissions()) vm.bt.startScan() else launcher.launch(permissions) }) {
                Text(if (scanning) "Scanning…" else "Scan for speakers")
            }
            OutlinedButton(
                enabled = selected.isNotEmpty(),
                onClick = {
                    selected.filterNot { vm.bt.isBonded(it) }.forEach { vm.bt.pair(it) }
                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                },
            ) { Text("Connect selected") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (speakers.isEmpty()) {
                item { Text("No speakers yet. Put your speaker in pairing mode and tap Scan.") }
            }
            items(speakers, key = { it.address }) { s ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = s.address in selected, onCheckedChange = { vm.toggleBtSelected(s.address) })
                        Column(Modifier.weight(1f)) {
                            Text(s.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                when {
                                    s.connected -> "Connected"
                                    s.bonded -> "Paired, not connected"
                                    else -> "Not paired" + (s.rssi?.let { " · signal $it dBm" } ?: "")
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (!s.bonded) {
                            OutlinedButton(onClick = { vm.bt.pair(s.address) }) { Text("Pair") }
                        }
                    }
                }
            }
        }

        Text("Master volume (applies to the connected Bluetooth output)", style = MaterialTheme.typography.bodySmall)
        Slider(value = volume, onValueChange = { vm.setMasterVolume(it) })
    }
}

private fun yesNo(v: Boolean?): String = when (v) {
    true -> "yes"
    false -> "no"
    null -> "unknown"
}

// ------------------------------------------------------------------------------------------ Wi-Fi sync

@Composable
fun WifiScreen(vm: MainViewModel) {
    val speakers by vm.host.speakers.collectAsStateWithLifecycle()
    val discovering by vm.host.discovering.collectAsStateWithLifecycle()
    var manualHost by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        vm.host.startDiscovery()
        onDispose { vm.host.stopDiscovery() }
    }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Wi-Fi sync speakers", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Install MultiSound on other phones or tablets on the same Wi-Fi, open the Speaker tab on them and " +
                "turn Speaker mode on. They appear here. " + if (discovering) "Searching…" else "",
            style = MaterialTheme.typography.bodySmall,
        )

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (speakers.isEmpty()) {
                item { Text("No speakers found yet. You can also add one by IP address below.") }
            }
            items(speakers, key = { it.key }) { s ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = s.selected, onCheckedChange = { vm.host.setSelected(s.key, it) })
                            Column(Modifier.weight(1f)) {
                                Text(s.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${s.host}:${s.port} · ${s.status}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (s.selected && s.connected) {
                            var trim by remember(s.key) { mutableFloatStateOf(s.trimMs.toFloat()) }
                            Text("Volume", style = MaterialTheme.typography.bodySmall)
                            Slider(value = s.volume, onValueChange = { vm.host.setVolume(s.key, it) })
                            Text(
                                "Delay trim: ${trim.toInt()} ms (positive = later, use if this speaker sounds early/late)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Slider(
                                value = trim,
                                onValueChange = { trim = it },
                                onValueChangeFinished = { vm.host.setTrim(s.key, trim.toInt()) },
                                valueRange = -300f..300f,
                            )
                        }
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = manualHost,
                onValueChange = { manualHost = it },
                modifier = Modifier.weight(1f),
                label = { Text("Speaker IP address") },
                singleLine = true,
            )
            Button(onClick = {
                vm.host.addManual(manualHost)
                manualHost = ""
            }) { Text("Add") }
        }
    }
}

// ------------------------------------------------------------------------------------------ Speaker mode

@Composable
fun SpeakerScreen() {
    val context = LocalContext.current
    val state by ReceiverService.state.collectAsStateWithLifecycle()

    val notificationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            // The speaker works even if the notification is hidden, so start either way.
            ReceiverService.start(context)
        }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Speaker mode", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Use this phone or tablet as a speaker for another device running MultiSound. " +
                "Keep it on the same Wi-Fi network as the host.",
            style = MaterialTheme.typography.bodyMedium,
        )

        if (state.running) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Speaker is on", style = MaterialTheme.typography.titleMedium)
                    Text("Address: ${state.ip ?: "unknown"}:${state.port}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Host: " + if (state.hostConnected) "connected" else "waiting for a host",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text("Playing: " + if (state.playing) "yes" else "no", style = MaterialTheme.typography.bodyMedium)
                    Text("Volume from host: ${(state.volume * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "You can also change this device's own volume with its volume buttons.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(onClick = { ReceiverService.stop(context) }) { Text("Turn speaker mode off") }
        } else {
            Button(onClick = {
                val needsPermission = Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                if (needsPermission) {
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    ReceiverService.start(context)
                }
            }) { Text("Turn speaker mode on") }
        }
    }
}
