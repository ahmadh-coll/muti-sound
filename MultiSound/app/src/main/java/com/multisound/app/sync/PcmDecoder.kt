package com.multisound.app.sync

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

/** Decodes a local audio file (mp3, aac, flac, ogg, wav ...) to 16-bit PCM chunks. */
class PcmDecoder(context: Context, uri: Uri) : AutoCloseable {

    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false

    var sampleRate: Int = 44100
        private set
    var channels: Int = 2
        private set
    val durationUs: Long

    init {
        extractor.setDataSource(context, uri, null)
        var trackIndex = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
            if (mime != null && mime.startsWith("audio/")) {
                trackIndex = i
                break
            }
        }
        require(trackIndex >= 0) { "No audio track found" }
        extractor.selectTrack(trackIndex)
        val format = extractor.getTrackFormat(trackIndex)
        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
            format.getLong(MediaFormat.KEY_DURATION)
        } else 0L
        codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
    }

    fun seekToUs(positionUs: Long) {
        extractor.seekTo(positionUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        codec.flush()
        inputDone = false
        outputDone = false
    }

    /**
     * Returns the next block of decoded PCM, or null at the end of the file.
     * Call it once before reading [sampleRate] / [channels]: some codecs (HE-AAC) only reveal their
     * real output format when the first buffer comes out.
     */
    fun nextChunk(): ByteArray? {
        while (!outputDone) {
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(0)
                if (inIndex >= 0) {
                    val buf = codec.getInputBuffer(inIndex)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, 10_000)
            when {
                outIndex >= 0 -> {
                    val out = codec.getOutputBuffer(outIndex)!!
                    val bytes = ByteArray(info.size)
                    if (info.size > 0) {
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        out.get(bytes)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    if (bytes.isNotEmpty()) return bytes
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> readOutputFormat()
            }
        }
        return null
    }

    private fun readOutputFormat() {
        val f = codec.outputFormat
        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
            f.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT
        ) {
            throw UnsupportedOperationException("This file decodes to a PCM format that is not supported yet")
        }
        if (channels > 2) {
            throw UnsupportedOperationException("Files with more than 2 channels are not supported yet")
        }
    }

    override fun close() {
        try {
            codec.stop()
        } catch (e: Exception) {
            // ignore
        }
        try {
            codec.release()
        } catch (e: Exception) {
            // ignore
        }
        try {
            extractor.release()
        } catch (e: Exception) {
            // ignore
        }
    }
}
