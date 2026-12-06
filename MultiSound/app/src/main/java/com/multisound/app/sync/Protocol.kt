package com.multisound.app.sync

import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer

/**
 * Wire protocol between the host phone and each speaker device.
 *
 * Every frame is: 1 byte type, 4 byte payload length, payload.
 *
 * Synchronisation idea: the speaker estimates the host's clock (NTP style, keeping the sample with
 * the smallest round trip). The host sends START with an absolute host-clock time at which the first
 * sample must be heard; each speaker pre-buffers audio and starts its AudioTrack at that moment.
 */
object Proto {
    const val SERVICE_TYPE = "_multisound._tcp."
    const val DEFAULT_PORT = 48123

    const val T_PING: Byte = 1    // speaker -> host: payload = speaker clock (long)
    const val T_PONG: Byte = 2    // host -> speaker: payload = echoed speaker clock (long) + host clock (long)
    const val T_START: Byte = 3   // host -> speaker: session, sampleRate, channels, start time on host clock
    const val T_AUDIO: Byte = 4   // host -> speaker: raw 16-bit PCM
    const val T_STOP: Byte = 5    // host -> speaker: new session id (invalidates everything older)
    const val T_VOLUME: Byte = 6  // host -> speaker: float 0..1

    /** How far in the future the first sample is scheduled, so every speaker can pre-buffer. */
    const val LEAD_NANOS = 1_200_000_000L

    /** The host never sends more than this much audio ahead of real time. */
    const val AHEAD_NANOS = 3_000_000_000L

    /** Extra wait after the last sample before the next track is started. */
    const val TAIL_NANOS = 600_000_000L

    fun hostNow(): Long = SystemClock.elapsedRealtimeNanos()

    fun intBytes(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()
    fun floatBytes(v: Float): ByteArray = ByteBuffer.allocate(4).putFloat(v).array()
    fun longBytes(v: Long): ByteArray = ByteBuffer.allocate(8).putLong(v).array()

    fun startPayload(session: Int, rate: Int, channels: Int, startHostNanos: Long): ByteArray =
        ByteBuffer.allocate(20)
            .putInt(session).putInt(rate).putInt(channels).putLong(startHostNanos)
            .array()
}

class Frame(val type: Byte, val payload: ByteArray)

/** One TCP connection with framed, thread-safe writes. */
class Conn(private val socket: Socket) {
    private val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 16 * 1024))

    @Volatile
    var alive = true
        private set

    @Synchronized
    @Throws(IOException::class)
    fun send(type: Byte, payload: ByteArray = ByteArray(0)) {
        try {
            out.writeByte(type.toInt())
            out.writeInt(payload.size)
            out.write(payload)
            out.flush()
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    fun sendQuietly(type: Byte, payload: ByteArray = ByteArray(0)): Boolean =
        try {
            send(type, payload)
            true
        } catch (e: IOException) {
            false
        }

    @Throws(IOException::class)
    fun read(): Frame {
        val type = input.readByte()
        val len = input.readInt()
        if (len < 0 || len > 4 * 1024 * 1024) throw IOException("Bad frame length $len")
        val payload = ByteArray(len)
        input.readFully(payload)
        return Frame(type, payload)
    }

    fun close() {
        alive = false
        try {
            socket.close()
        } catch (e: IOException) {
            // ignore
        }
    }
}
