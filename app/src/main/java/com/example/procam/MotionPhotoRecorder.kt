package com.example.procam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.camera.core.ImageProxy
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * Real rolling-buffer Motion Photo clip recorder (ProCam v10.0).
 *
 * Fixes the v9.x bug where "Motion ON" saved a plain JPEG because nothing recorded the companion MP4!
 * Buffers the last ~1.5 seconds (up to 24 frames @ ~15 fps) of live ImageAnalysis YUV frames in memory,
 * then encodes them on demand into a compact H.264 MP4 and returns the bytes for MotionPhoto.assemble().
 */
class MotionPhotoClipRecorder(private val maxFrames: Int = 24) {
    private class BufferedFrame(val nv12: ByteArray, val width: Int, val height: Int, val timestampNs: Long)

    private val lock = Any()
    private val ring = ArrayDeque<BufferedFrame>(maxFrames + 1)
    private var lastAcceptedNs = 0L
    private val minFrameIntervalNs = 60_000_000L // ~16 fps rolling buffer

    fun clear() {
        synchronized(lock) {
            ring.clear()
            lastAcceptedNs = 0L
        }
    }

    /** Lightweight YUV frame intake called by CameraX ImageAnalysis (always closes image). */
    fun offer(image: ImageProxy) {
        try {
            val nowNs = System.nanoTime()
            if (nowNs - lastAcceptedNs < minFrameIntervalNs) return
            val w = image.width and 1.inv()
            val h = image.height and 1.inv()
            if (w < 64 || h < 64) return
            val nv12 = yuv420ToNv12(image, w, h)
            synchronized(lock) {
                lastAcceptedNs = nowNs
                if (ring.size >= maxFrames) ring.removeFirst()
                ring.addLast(BufferedFrame(nv12, w, h, nowNs))
            }
        } catch (_: Throwable) {
            // Drop malformed frame safely
        } finally {
            image.close()
        }
    }

    /**
     * Encodes the currently buffered ~1.5s clip into an H.264 MP4 file and returns its bytes +
     * presentation timestamp in microseconds (end of clip = still shutter moment).
     */
    fun encodeClip(cacheDir: File): Pair<ByteArray, Long>? {
        val snapshot: List<BufferedFrame> = synchronized(lock) {
            if (ring.size < 4) return null
            ring.toList()
        }
        val w = snapshot[0].width
        val h = snapshot[0].height
        val startNs = snapshot[0].timestampNs
        val tmpMp4 = File(cacheDir, "motion_${System.currentTimeMillis()}.mp4")
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
                setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            codec = enc
            val mux = MediaMuxer(tmpMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux

            val info = MediaCodec.BufferInfo()
            var lastPtsUs = -1L

            for (f in snapshot) {
                val inIdx = enc.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf = enc.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val copyLen = minOf(inBuf.remaining(), f.nv12.size)
                        inBuf.put(f.nv12, 0, copyLen)
                        var ptsUs = ((f.timestampNs - startNs) / 1000L).coerceAtLeast(0L)
                        if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 66_000L
                        lastPtsUs = ptsUs
                        enc.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0)
                    }
                }
                drain(enc, mux, info, endOfStream = false, onTrack = { fmt ->
                    if (!muxerStarted) {
                        trackIndex = mux.addTrack(fmt)
                        mux.start()
                        muxerStarted = true
                    }
                }, trackIdx = { trackIndex }, isStarted = { muxerStarted })
            }

            // Signal EOS
            val eosIdx = enc.dequeueInputBuffer(10_000L)
            if (eosIdx >= 0) {
                enc.queueInputBuffer(eosIdx, 0, 0, (lastPtsUs + 66_000L).coerceAtLeast(0L), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drain(enc, mux, info, endOfStream = true, onTrack = { fmt ->
                if (!muxerStarted) {
                    trackIndex = mux.addTrack(fmt)
                    mux.start()
                    muxerStarted = true
                }
            }, trackIdx = { trackIndex }, isStarted = { muxerStarted })

            try { if (muxerStarted) mux.stop() } catch (_: Exception) {}
            if (tmpMp4.exists() && tmpMp4.length() > 1024L) {
                val bytes = tmpMp4.readBytes()
                val presUs = lastPtsUs.coerceAtLeast(0L)
                Pair(bytes, presUs)
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { codec?.stop(); codec?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            tmpMp4.delete()
        }
    }

    private fun drain(
        enc: MediaCodec,
        mux: MediaMuxer,
        info: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        onTrack: (MediaFormat) -> Unit,
        trackIdx: () -> Int,
        isStarted: () -> Boolean
    ) {
        var guard = 0
        while (guard < 80) {
            guard++
            val outIdx = enc.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) return
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onTrack(enc.outputFormat)
                outIdx >= 0 -> {
                    val data: ByteBuffer? = enc.getOutputBuffer(outIdx)
                    if (data != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0 && isStarted() && trackIdx() >= 0) {
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        runCatching { mux.writeSampleData(trackIdx(), data, info) }
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }
    }

    private fun yuv420ToNv12(image: ImageProxy, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 3 / 2)
        val yp = image.planes[0]
        val up = image.planes[1]
        val vp = image.planes[2]

        var pos = 0
        for (row in 0 until h) {
            val base = row * yp.rowStride
            for (col in 0 until w) {
                out[pos++] = yp.buffer.get(base + col * yp.pixelStride)
            }
        }
        val cw = w / 2
        val ch = h / 2
        for (row in 0 until ch) {
            for (col in 0 until cw) {
                out[pos++] = up.buffer.get(row * up.rowStride + col * up.pixelStride)
                out[pos++] = vp.buffer.get(row * vp.rowStride + col * vp.pixelStride)
            }
        }
        return out
    }
}
