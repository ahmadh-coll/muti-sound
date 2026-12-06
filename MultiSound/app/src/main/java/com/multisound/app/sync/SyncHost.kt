package com.multisound.app.sync

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.multisound.app.data.WifiSpeaker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The "conductor": finds speakers on the network, connects to the selected ones and streams the
 * same decoded audio to all of them with a shared start time.
 *
 * All network writes happen on background threads (Android forbids sockets on the main thread).
 */
class SyncHost(private val context: Context) {

    private class Entry(val key: String, var name: String, val host: String, val port: Int) {
        var selected = false
        var volume = 1f
        var trimMs = 0
        var status = "Available"

        @Volatile
        var conn: Conn? = null
    }

    private val tag = "SyncHost"
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val ctl = Executors.newSingleThreadExecutor { r -> Thread(r, "sync-ctl") }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _speakers = MutableStateFlow<List<WifiSpeaker>>(emptyList())
    val speakers: StateFlow<List<WifiSpeaker>> = _speakers.asStateFlow()

    private val _discovering = MutableStateFlow(false)
    val discovering: StateFlow<Boolean> = _discovering.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Called (from a background thread) when a track has been played to its end. */
    @Volatile
    var onTrackEnded: (() -> Unit)? = null

    private val session = AtomicInteger(0)

    @Volatile
    private var streamThread: Thread? = null

    @Volatile
    var isPlaying = false
        private set

    @Volatile
    var durationMs = 0L
        private set

    @Volatile
    private var currentUri: Uri? = null

    @Volatile
    private var startHost = 0L

    @Volatile
    private var startPosMs = 0L

    @Volatile
    private var pausedPosMs = 0L

    val canResume: Boolean get() = currentUri != null && !isPlaying

    private val resyncRunnable = Runnable { resync() }

    // ------------------------------------------------------------------ speakers list

    private fun publish() {
        val list = synchronized(lock) {
            entries.values.map {
                WifiSpeaker(
                    it.key, it.name, it.host, it.port, it.selected,
                    it.conn?.alive == true, it.volume, it.trimMs, it.status
                )
            }
        }
        _speakers.value = list
    }

    private fun upsert(name: String, host: String, port: Int) {
        synchronized(lock) {
            val key = "$host:$port"
            val existing = entries[key]
            if (existing == null) entries[key] = Entry(key, name, host, port) else existing.name = name
        }
        publish()
    }

    fun addManual(host: String, port: Int = Proto.DEFAULT_PORT) {
        val h = host.trim()
        if (h.isEmpty()) return
        upsert(h, h, port)
    }

    private fun entry(key: String): Entry? = synchronized(lock) { entries[key] }

    fun setSelected(key: String, selected: Boolean) {
        val e = entry(key) ?: return
        e.selected = selected
        if (selected) {
            connect(e)
        } else {
            e.status = "Available"
            e.conn?.close()
            e.conn = null
        }
        publish()
    }

    fun setVolume(key: String, volume: Float) {
        val e = entry(key) ?: return
        e.volume = volume
        ctl.execute { e.conn?.sendQuietly(Proto.T_VOLUME, Proto.floatBytes(volume)) }
        publish()
    }

    /** Positive trim delays this speaker, negative makes it play earlier. Re-syncs shortly after the change. */
    fun setTrim(key: String, trimMs: Int) {
        val e = entry(key) ?: return
        e.trimMs = trimMs
        publish()
        mainHandler.removeCallbacks(resyncRunnable)
        mainHandler.postDelayed(resyncRunnable, 500)
    }

    private fun connections(): List<Pair<Conn, Int>> = synchronized(lock) {
        entries.values.mapNotNull { e ->
            if (!e.selected) null else e.conn?.takeIf { it.alive }?.let { it to e.trimMs }
        }
    }

    fun hasConnectedSpeakers(): Boolean = connections().isNotEmpty()

    private fun connect(e: Entry) {
        if (e.conn?.alive == true) return
        e.status = "Connecting…"
        publish()
        thread(name = "conn-${e.name}", isDaemon = true) {
            var c: Conn? = null
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(e.host, e.port), 4000)
                c = Conn(s)
                e.conn = c
                e.status = "Connected"
                c.sendQuietly(Proto.T_VOLUME, Proto.floatBytes(e.volume))
                publish()
                if (isPlaying) resync()
                // Answer clock-sync pings from the speaker until the connection ends.
                while (c.alive) {
                    val f = c.read()
                    if (f.type == Proto.T_PING) {
                        val t0 = ByteBuffer.wrap(f.payload).long
                        c.send(Proto.T_PONG, Proto.longBytes(t0) + Proto.longBytes(Proto.hostNow()))
                    }
                }
            } catch (ex: IOException) {
                e.status = if (c == null) "Couldn't connect" else "Disconnected"
            } finally {
                c?.close()
                if (e.conn === c) e.conn = null
                if (!e.selected) e.status = "Available"
                publish()
            }
        }
    }

    // ------------------------------------------------------------------ playback control

    fun currentPositionMs(): Long =
        if (isPlaying) startPosMs + maxOf(0L, (Proto.hostNow() - startHost) / 1_000_000L) else pausedPosMs

    fun play(uri: Uri, positionMs: Long) {
        currentUri = uri
        pausedPosMs = positionMs
        startPosMs = positionMs
        startHost = Proto.hostNow() + Proto.LEAD_NANOS
        isPlaying = true
        _error.value = null
        ctl.execute { startStream(uri, positionMs) }
    }

    fun pause() {
        if (!isPlaying) return
        pausedPosMs = currentPositionMs()
        isPlaying = false
        ctl.execute { stopSpeakers() }
    }

    fun resume() {
        currentUri?.let { play(it, pausedPosMs) }
    }

    fun stop() {
        isPlaying = false
        pausedPosMs = 0
        currentUri = null
        ctl.execute { stopSpeakers() }
    }

    fun setPausedPosition(ms: Long) {
        pausedPosMs = ms
    }

    /** Restarts the current track at the current position so all speakers line up again. */
    fun resync() {
        if (isPlaying) currentUri?.let { play(it, currentPositionMs()) }
    }

    private fun stopSpeakers() {
        val s = session.incrementAndGet()
        val payload = Proto.intBytes(s)
        connections().forEach { it.first.sendQuietly(Proto.T_STOP, payload) }
    }

    private fun startStream(uri: Uri, positionMs: Long) {
        val old = streamThread
        stopSpeakers()
        try {
            old?.join(1500)
        } catch (e: InterruptedException) {
            return
        }
        val s = session.incrementAndGet()
        streamThread = thread(name = "sync-stream", isDaemon = true) { runStream(uri, positionMs, s) }
    }

    private fun runStream(uri: Uri, positionMs: Long, s: Int) {
        var decoder: PcmDecoder? = null
        try {
            decoder = PcmDecoder(context, uri)
            durationMs = decoder.durationUs / 1000L
            if (positionMs > 0) decoder.seekToUs(positionMs * 1000L)
            var chunk = decoder.nextChunk()
            if (chunk == null) {
                finishTrack(s)
                return
            }
            val rate = decoder.sampleRate
            val channels = decoder.channels
            val frameBytes = 2 * channels
            val start = Proto.hostNow() + Proto.LEAD_NANOS
            startHost = start
            startPosMs = positionMs

            val targets = connections()
            for ((c, trimMs) in targets) {
                c.sendQuietly(Proto.T_START, Proto.startPayload(s, rate, channels, start + trimMs * 1_000_000L))
            }

            var framesSent = 0L
            while (chunk != null) {
                val sentNanos = framesSent * 1_000_000_000L / rate
                while (session.get() == s && Proto.hostNow() < start + sentNanos - Proto.AHEAD_NANOS) {
                    Thread.sleep(20)
                }
                if (session.get() != s) return
                for ((c, _) in targets) c.sendQuietly(Proto.T_AUDIO, chunk)
                framesSent += chunk.size / frameBytes
                chunk = decoder.nextChunk()
            }

            val endHost = start + framesSent * 1_000_000_000L / rate
            while (session.get() == s && Proto.hostNow() < endHost + Proto.TAIL_NANOS) Thread.sleep(50)
            if (session.get() == s) finishTrack(s)
        } catch (e: Exception) {
            Log.e(tag, "Streaming failed", e)
            if (session.get() == s) {
                isPlaying = false
                _error.value = "Can't play this file: ${e.message}"
            }
        } finally {
            decoder?.close()
        }
    }

    private fun finishTrack(s: Int) {
        if (session.get() != s) return
        isPlaying = false
        pausedPosMs = 0
        onTrackEnded?.invoke()
    }

    // ------------------------------------------------------------------ discovery (mDNS / NSD)

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val resolveQueue = java.util.ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    fun startDiscovery() {
        if (discoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                _discovering.value = true
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.contains("_multisound")) enqueueResolve(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName
                synchronized(lock) {
                    entries.values.removeAll { it.name == name && !it.selected && it.conn == null }
                }
                publish()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _discovering.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _discovering.value = false
                discoveryListener = null
                _error.value = "Speaker discovery failed (code $errorCode). You can add speakers by IP address."
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        try {
            nsd.discoverServices(Proto.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            discoveryListener = null
            _error.value = "Speaker discovery failed: ${e.message}"
        }
    }

    fun stopDiscovery() {
        val l = discoveryListener ?: return
        discoveryListener = null
        try {
            nsd.stopServiceDiscovery(l)
        } catch (e: Exception) {
            _discovering.value = false
        }
    }

    private fun enqueueResolve(info: NsdServiceInfo) {
        synchronized(resolveQueue) { resolveQueue.add(info) }
        resolveNext()
    }

    private fun resolveNext() {
        val info = synchronized(resolveQueue) {
            if (resolving) return
            val next = resolveQueue.poll() ?: return
            resolving = true
            next
        }
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    resolveDone()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val address = serviceInfo.host?.hostAddress
                    if (address != null) upsert(serviceInfo.serviceName, address, serviceInfo.port)
                    resolveDone()
                }
            })
        } catch (e: Exception) {
            resolveDone()
        }
    }

    private fun resolveDone() {
        synchronized(resolveQueue) { resolving = false }
        resolveNext()
    }

    fun release() {
        stopDiscovery()
        mainHandler.removeCallbacks(resyncRunnable)
        isPlaying = false
        session.incrementAndGet()
        synchronized(lock) { entries.values.forEach { it.conn?.close() } }
        ctl.shutdownNow()
    }
}
