package com.fbmeylis.dinle

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile

/** Raw sound read from a WAV file written by a speech engine. */
class Pcm(val data: ByteArray, val offset: Int, val length: Int, val rate: Int, val channels: Int)

object Wav {
    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, o: Int) = le16(b, o) or (le16(b, o + 2) shl 16)

    /** Returns the 16-bit sound in the file, or null when the file is not usable. */
    fun read(f: File): Pcm? {
        val b = try {
            f.readBytes()
        } catch (e: Throwable) {
            return null
        }
        if (b.size < 44 || b[0] != 'R'.code.toByte() || b[1] != 'I'.code.toByte() || b[8] != 'W'.code.toByte()) return null
        var pos = 12
        var rate = 0
        var channels = 0
        var bits = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.ISO_8859_1)
            val size = le32(b, pos + 4)
            val body = pos + 8
            if (id == "fmt " && body + 16 <= b.size) {
                channels = le16(b, body + 2)
                rate = le32(b, body + 4)
                bits = le16(b, body + 14)
            } else if (id == "data") {
                if (rate <= 0 || channels <= 0 || bits != 16) return null
                var len = if (size <= 0 || body + size > b.size) b.size - body else size
                len -= len % (2 * channels)
                if (len <= 0) return null
                return Pcm(b, body, len, rate, channels)
            }
            if (size < 0) return null
            pos = body + size + (size and 1)
        }
        return null
    }
}

interface AudioSink {
    fun write(p: Pcm)
    fun finish()
    fun abort()
}

/** Compresses sound to AAC inside an .m4a file, about a tenth of the size of WAV. */
class M4aSink(out: File, private val rate: Int, private val channels: Int) : AudioSink {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val muxer: MediaMuxer
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var started = false
    private var frames = 0L

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, if (channels > 1) 96000 else 56000)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: Exception) {
            try { codec.release() } catch (_: Exception) {}
            throw e
        }
    }

    override fun write(p: Pcm) {
        if (p.rate != rate || p.channels != channels) return
        var off = p.offset
        val end = p.offset + p.length
        val frameBytes = 2 * channels
        var idle = 0
        while (off < end) {
            val i = codec.dequeueInputBuffer(10000)
            if (i >= 0) {
                idle = 0
                val buf = codec.getInputBuffer(i) ?: throw IllegalStateException("no input buffer")
                buf.clear()
                var n = minOf(buf.remaining(), end - off)
                n -= n % frameBytes
                if (n <= 0) throw IllegalStateException("input buffer too small")
                buf.put(p.data, off, n)
                codec.queueInputBuffer(i, 0, n, frames * 1_000_000L / rate, 0)
                frames += n / frameBytes
                off += n
            } else if (++idle > 2000) {
                throw IllegalStateException("encoder stalled")
            }
            drain(false)
        }
    }

    private fun drain(end: Boolean) {
        var idle = 0
        while (true) {
            val o = codec.dequeueOutputBuffer(info, if (end) 10000 else 0)
            if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!end) return
                if (++idle > 500) throw IllegalStateException("encoder did not finish")
            } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!started) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    started = true
                }
            } else if (o >= 0) {
                idle = 0
                val buf = codec.getOutputBuffer(o)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                if (buf != null && info.size > 0 && started) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    muxer.writeSampleData(track, buf, info)
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }
    }

    override fun finish() {
        try {
            var idle = 0
            while (true) {
                val i = codec.dequeueInputBuffer(10000)
                if (i >= 0) {
                    codec.queueInputBuffer(i, 0, 0, frames * 1_000_000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                drain(false)
                if (++idle > 2000) throw IllegalStateException("encoder stalled")
            }
            drain(true)
            if (!started) throw IllegalStateException("nothing encoded")
            codec.stop()
            muxer.stop()
        } finally {
            try { codec.release() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
    }

    override fun abort() {
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { muxer.release() } catch (_: Exception) {}
    }
}

/** Plain WAV output, used only if the phone's AAC encoder refuses the sound format. */
class WavSink(out: File, private val rate: Int, private val channels: Int) : AudioSink {
    private val raf = RandomAccessFile(out, "rw")
    private var bytes = 0L

    init {
        raf.setLength(0)
        raf.write(ByteArray(44))
    }

    override fun write(p: Pcm) {
        if (p.rate != rate || p.channels != channels) return
        raf.write(p.data, p.offset, p.length)
        bytes += p.length
    }

    private fun le(v: Long, n: Int): ByteArray = ByteArray(n) { i -> ((v shr (8 * i)) and 0xFF).toByte() }

    override fun finish() {
        try {
            raf.seek(0)
            raf.write("RIFF".toByteArray(Charsets.ISO_8859_1))
            raf.write(le(36 + bytes, 4))
            raf.write("WAVEfmt ".toByteArray(Charsets.ISO_8859_1))
            raf.write(le(16, 4))
            raf.write(le(1, 2))
            raf.write(le(channels.toLong(), 2))
            raf.write(le(rate.toLong(), 4))
            raf.write(le(rate.toLong() * channels * 2, 4))
            raf.write(le(channels * 2L, 2))
            raf.write(le(16, 2))
            raf.write("data".toByteArray(Charsets.ISO_8859_1))
            raf.write(le(bytes, 4))
        } finally {
            raf.close()
        }
    }

    override fun abort() {
        try { raf.close() } catch (_: Exception) {}
    }
}
