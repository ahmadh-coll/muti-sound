package com.multisound.app.sync

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class ReceiverUiState(
    val running: Boolean = false,
    val ip: String? = null,
    val port: Int = 0,
    val hostConnected: Boolean = false,
    val playing: Boolean = false,
    val volume: Float = 1f,
    val error: String? = null,
)

/**
 * The "speaker" side: accepts a connection from the host, keeps a clock offset to the host, buffers
 * the incoming PCM and starts the AudioTrack exactly at the time the host scheduled.
 */
class SyncReceiver(
    private val context: Context,
    private val state: MutableStateFlow<ReceiverUiState>,
) {
    private sealed class Msg {
        class Start(val session: Int, val rate: Int, val channels: Int, val startHost: Long) : Msg()
        class Data(val session: Int, val bytes: ByteArray) : Msg()
        object Stop : Msg()
    }

    private val tag = "SyncReceiver"
    private val queue = LinkedBlockingQueue<Msg>()

    @Volatile
    private var latestSession = -1

    @Volatile
    private var running = false

    @Volatile
    private var offsetNanos = 0L

    @Volatile
    private var synced = false

    @Volatile
    private var volume = 1f

    private var server: ServerSocket? = null
    private var player: PlayerThread? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager

    private fun hostNow(): Long = SystemClock.elapsedRealtimeNanos() + offsetNanos

    fun start() {
        if (running) return
        running = true
        val ss = try {
            ServerSocket(Proto.DEFAULT_PORT)
        } catch (e: IOException) {
            ServerSocket(0)
        }
        server = ss
        state.update { it.copy(running = true, ip = localIpv4(), port = ss.localPort, error = null) }
        registerService(ss.localPort)
        player = PlayerThread().also { it.start() }
        thread(name = "sync-accept", isDaemon = true) { acceptLoop(ss) }
    }

    fun stop() {
        running = false
        latestSession = -3
        try {
            server?.close()
        } catch (e: IOException) {
            // ignore
        }
        server = null
        nsdListener?.let { runCatching { nsd.unregisterService(it) } }
        nsdListener = null
        player?.interrupt()
        player = null
        state.update { ReceiverUiState() }
    }

    private fun registerService(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = "MultiSound ${Build.MODEL}"
            serviceType = Proto.SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                state.update { it.copy(error = "Auto-discovery unavailable. Use the IP address on the host.") }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        nsdListener = listener
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            nsdListener = null
            state.update { it.copy(error = "Auto-discovery unavailable. Use the IP address on the host.") }
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (e: IOException) {
                break
            }
            handle(socket)
        }
    }

    private fun handle(socket: java.net.Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = 15_000
        val conn = Conn(socket)
        synced = false
        val samples = ArrayDeque<LongArray>()
        state.update { it.copy(hostConnected = true) }

        val pinger = thread(name = "sync-ping", isDaemon = true) {
            var i = 0
            try {
                while (conn.alive && running) {
                    conn.send(Proto.T_PING, Proto.longBytes(SystemClock.elapsedRealtimeNanos()))
                    Thread.sleep(if (i++ < 20) 300L else 5000L)
                }
            } catch (e: Exception) {
                // connection closed
            }
        }

        try {
            while (running) {
                val f = conn.read()
                when (f.type) {
                    Proto.T_PONG -> onPong(f.payload, samples)
                    Proto.T_START -> {
                        val b = ByteBuffer.wrap(f.payload)
                        val session = b.int
                        val rate = b.int
                        val channels = b.int
                        val startHost = b.long
                        latestSession = session
                        queue.put(Msg.Start(session, rate, channels, startHost))
                    }
                    Proto.T_AUDIO -> queue.put(Msg.Data(latestSession, f.payload))
                    Proto.T_STOP -> {
                        latestSession = ByteBuffer.wrap(f.payload).int
                        queue.put(Msg.Stop)
                    }
                    Proto.T_VOLUME -> {
                        volume = ByteBuffer.wrap(f.payload).float
                        player?.applyVolume()
                        state.update { it.copy(volume = volume) }
                    }
                }
            }
        } catch (e: IOException) {
            // host went away
        } finally {
            conn.close()
            pinger.interrupt()
            latestSession = -2
            queue.put(Msg.Stop)
            state.update { it.copy(hostConnected = false, playing = false) }
        }
    }

    /** NTP-style estimate: keep the sample with the smallest round trip of the last 10. */
    private fun onPong(payload: ByteArray, samples: ArrayDeque<LongArray>) {
        val b = ByteBuffer.wrap(payload)
        val t0 = b.long
        val tHost = b.long
        val t1 = SystemClock.elapsedRealtimeNanos()
        val rtt = t1 - t0
        if (rtt < 0) return
        samples.addLast(longArrayOf(rtt, tHost - (t0 + rtt / 2)))
        if (samples.size > 10) samples.removeFirst()
        offsetNanos = samples.minByOrNull { it[0] }!![1]
        synced = true
    }

    private inner class PlayerThread : Thread("sync-player") {
        @Volatile
        private var track: AudioTrack? = null
        private var session = -1
        private var started = false
        private var startHost = 0L
        private var rate = 44100
        private var frameBytes = 4
        private var lateChecked = false
        private var skipBytes = 0L

        override fun run() {
            while (running) {
                val m = try {
                    queue.poll(2, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                }
                if (m == null) {
                    maybePlay()
                    continue
                }
                when (m) {
                    is Msg.Start -> if (m.session == latestSession) begin(m)
                    is Msg.Data -> if (m.session == latestSession && m.session == session) write(m.bytes, m.session)
                    is Msg.Stop -> end()
                }
            }
            end()
        }

        fun applyVolume() {
            track?.setVolume(volume)
        }

        private fun begin(m: Msg.Start) {
            end()
            val mask = if (m.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val frame = 2 * (if (m.channels == 1) 1 else 2)
            val minBuf = AudioTrack.getMinBufferSize(m.rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val bufSize = maxOf(minBuf, m.rate * frame)
            try {
                val t = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(m.rate)
                            .setChannelMask(mask)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                t.setVolume(volume)
                track = t
            } catch (e: Exception) {
                Log.e(tag, "AudioTrack failed", e)
                state.update { it.copy(error = "Audio output failed: ${e.message}") }
                return
            }
            session = m.session
            rate = m.rate
            frameBytes = frame
            startHost = m.startHost
            started = false
            lateChecked = false
            skipBytes = 0
        }

        private fun write(bytes: ByteArray, sess: Int) {
            val t = track ?: return
            while (!synced && running && sess == latestSession) Thread.sleep(5)
            if (!lateChecked) {
                // If the start time has already passed, skip the part of the audio that is already "over".
                val late = hostNow() - startHost
                if (late > 0) skipBytes = (late * rate / 1_000_000_000L) * frameBytes
                lateChecked = true
            }
            var off = 0
            if (skipBytes > 0) {
                val s = minOf(skipBytes, bytes.size.toLong()).toInt()
                off = s
                skipBytes -= s
            }
            while (off < bytes.size && running && sess == latestSession) {
                maybePlay()
                val n = t.write(bytes, off, bytes.size - off, AudioTrack.WRITE_NON_BLOCKING)
                if (n > 0) off += n else if (n == 0) Thread.sleep(2) else break
            }
        }

        /** Starts the track at the scheduled host time (spins for the last ~2 ms for accuracy). */
        private fun maybePlay() {
            val t = track ?: return
            if (started || !synced || !lateChecked) return
            var remaining = startHost - hostNow()
            if (remaining > 2_500_000L) return
            while (remaining > 0) remaining = startHost - hostNow()
            t.play()
            started = true
            state.update { it.copy(playing = true) }
        }

        private fun end() {
            track?.let {
                try {
                    it.stop()
                } catch (e: Exception) {
                    // ignore
                }
                it.release()
            }
            track = null
            session = -1
            started = false
            state.update { it.copy(playing = false) }
        }
    }

    companion object {
        /** Best guess of this device's Wi-Fi IPv4 address (prefers wlan/ap interfaces). */
        fun localIpv4(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("ap")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
        } catch (e: Exception) {
            null
        }
    }
}
