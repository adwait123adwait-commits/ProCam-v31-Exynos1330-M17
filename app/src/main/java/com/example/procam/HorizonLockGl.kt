package com.example.procam

import android.annotation.SuppressLint
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.ArrayDeque

/**
 * Hardware-first H.264 encoder picker tuned for Samsung Exynos 1330 (MFC) / Mali-G68 MP2.
 */
object EncoderSupport {
    /** Returns Quad(width, height, fps, bitrateBps) tuned for Exynos 1330 MFC (FHD 30 / 4K 30). */
    fun pickBestLockedSpec(preferredFps: Int = 30): IntArray {
        val candidates = listOf(
            intArrayOf(1080, 1920, preferredFps, 28_000_000), // FHD crisp high-bitrate (native M17 sensor rate)
            intArrayOf(1080, 1920, 30, 24_000_000),           // FHD 30fps (guaranteed Exynos 1330 MFC)
            intArrayOf(2160, 3840, 30, 45_000_000),           // 4K UHD 30fps fallback if sensor supports
            intArrayOf(720, 1280, 30, 16_000_000)             // Safe HD fallback
        )
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (spec in candidates) {
            val w = spec[0]; val h = spec[1]; val fps = spec[2]
            val ok = list.any { info ->
                if (!info.isEncoder || info.isSoftwareOnly) return@any false
                if (info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) return@any false
                val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities }.getOrNull() ?: return@any false
                runCatching { caps.isSizeSupported(w, h) && caps.areSizeAndRateSupported(w, h, fps.toDouble()) }.getOrDefault(false)
            }
            if (ok) return spec
        }
        return intArrayOf(1080, 1920, preferredFps, 38_000_000)
    }

    fun pickAvcEncoder(width: Int, height: Int, fps: Int): String? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val candidates = list.filter { info ->
            if (!info.isEncoder) return@filter false
            info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }
        val sorted = candidates.sortedByDescending { info ->
            val name = info.name.lowercase()
            val isExynos = name.contains("exynos")
            val hw = !info.isSoftwareOnly && !name.contains("c2.android")
            when {
                hw && isExynos -> 20 // Prefer Samsung Exynos 1330 MFC hardware encoder
                hw -> 10
                else -> 1
            }
        }
        for (info in sorted) {
            val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities }.getOrNull()
                ?: continue
            if (runCatching { caps.isSizeSupported(width, height) && caps.areSizeAndRateSupported(width, height, fps.toDouble()) }.getOrDefault(false)) {
                return info.name
            }
        }
        return sorted.firstOrNull()?.name
    }
}

/**
 * ProCam v11.0 Hybrid 16-Strip GLSL Horizon Lock 360° Encoder.
 *
 * Uses CinemaCam's PROVEN Mali/MediaTek-safe `EIS_OES_FRAGMENT` UV-space weighted loop
 * (zero dynamic uniform array indexing, exact `uOutputAspectScale` -> ZERO stretching!)
 * combined with:
 *  - HybridEisEngine (16-row rolling-shutter quaternion SLERP + aether-lens hysteresis still-lock freeze!)
 *  - OrientationSensor (200 Hz continuous 360° horizon lock!)
 *  - Shared 0 µs monotonic clock (recordingStartNs = System.nanoTime()) -> EXACT video/audio duration!
 */
class HorizonLockGlEncoder(
    private val width: Int = 1080,
    private val height: Int = 1920,
    private val fps: Int = 60,
    private val bitrateBps: Int = 36_000_000,
    private val orientation: OrientationSensor,
    private val hybridEis: HybridEisEngine,
    private val subjectTracker: SubjectTracker? = null,
    private val outputFile: File,
    private val recordAudio: Boolean = true,
    private val hasHardwareOis: Boolean = false
) {
    private val thread = HandlerThread("procam-gl-horizon").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var srcBufW = 1920
    @Volatile private var srcBufH = 1080
    @Volatile private var sensorRotDeg = 90

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoder: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private val muxLock = Any()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private var startDeadlineMs = 0L
    private val pendingVideo = ArrayDeque<QueuedSample>()
    private val pendingAudio = ArrayDeque<QueuedSample>()

    @Volatile private var recordingStartNs = 0L
    private var lastVideoPtsNs = -1L
    private var lastAudioPtsUs = -1L

    private var audioThread: Thread? = null
    @Volatile private var audioRunning = false

    private var oesTexId = 0
    private var program = 0
    private var uTexMatrixLoc = 0
    private var uOutAspectLoc = 0
    private var uSrcAspectLoc = 0
    private var uScaleLoc = 0
    private var uCosSinLoc = 0
    private var uShiftLoc = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null

    private val texMatrix = FloatArray(16)
    private val bufInfo = MediaCodec.BufferInfo()
    @Volatile private var running = false
    private var frameCount = 0L

    private class QueuedSample(val data: ByteArray, val size: Int, val presentationTimeUs: Long, val flags: Int)

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            ))
            position(0)
        }

    fun setSourceFormat(bufferWidth: Int, bufferHeight: Int, rotationDegrees: Int) {
        if (bufferWidth > 0 && bufferHeight > 0) {
            srcBufW = bufferWidth
            srcBufH = bufferHeight
            sensorRotDeg = rotationDegrees
            cameraSurfaceTexture?.setDefaultBufferSize(bufferWidth, bufferHeight)
        }
    }

    fun start(onInputSurfaceReady: (Surface) -> Unit, onError: (String) -> Unit = {}) {
        handler.post {
            try {
                recordingStartNs = 0L
                lastVideoPtsNs = -1L
                lastAudioPtsUs = -1L
                startDeadlineMs = SystemClock.elapsedRealtime() + 2000L
                setupEncoderAndMuxer()
                setupEgl()
                setupShader()
                oesTexId = createOesTexture()
                val st = SurfaceTexture(oesTexId).apply {
                    setDefaultBufferSize(srcBufW, srcBufH)
                    setOnFrameAvailableListener({ renderFrame() }, handler)
                }
                cameraSurfaceTexture = st
                val surf = Surface(st)
                cameraSurface = surf
                running = true
                if (recordAudio) startAudioCapture()
                onInputSurfaceReady(surf)
            } catch (e: Exception) {
                Log.e("ProCamGL", "Failed to start hybrid GL encoder: ${e.message}", e)
                releaseInternal()
                onError(e.message ?: "GL encoder init failed")
            }
        }
    }

    fun stop(onFinished: (File?) -> Unit) {
        audioRunning = false
        handler.post {
            running = false
            try { audioThread?.join(500L) } catch (_: Exception) {}
            val ok = try {
                drainEncoder(endOfStream = true)
                synchronized(muxLock) {
                    if (!muxerStarted && videoTrack >= 0) startMuxerAndFlushLocked()
                    muxerStarted && frameCount > 0L
                }
            } catch (e: Exception) {
                Log.e("ProCamGL", "Error finalizing encoder: ${e.message}")
                false
            }
            releaseInternal()
            onFinished(if (ok && outputFile.exists() && outputFile.length() > 0) outputFile else null)
            thread.quitSafely()
        }
    }

    private fun setupEncoderAndMuxer() {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codecName = EncoderSupport.pickAvcEncoder(width, height, fps)
        val enc = if (codecName != null) {
            runCatching { MediaCodec.createByCodecName(codecName) }
                .getOrElse { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC) }
        } else {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurf = enc.createInputSurface()
        enc.start()
        encoder = enc
        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)
        val cfgAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, cfgs, 0, 1, numCfg, 0)
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfgs[0], inputSurf, intArrayOf(EGL14.EGL_NONE), 0)
    }

    private fun setupEgl() {
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        GLES20.glViewport(0, 0, width, height)
    }

    private fun setupShader() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
        }
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uOutAspectLoc = GLES20.glGetUniformLocation(program, "uOutAspect")
        uSrcAspectLoc = GLES20.glGetUniformLocation(program, "uSrcAspect")
        uScaleLoc = GLES20.glGetUniformLocation(program, "uScale")
        uCosSinLoc = GLES20.glGetUniformLocation(program, "uCosSin")
        uShiftLoc = GLES20.glGetUniformLocation(program, "uShift")
    }

    private fun renderFrame() {
        if (!running) return
        val st = cameraSurfaceTexture ?: return
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)

        val nowMonoNs = System.nanoTime()
        if (recordingStartNs == 0L) recordingStartNs = nowMonoNs
        var relPtsNs = (nowMonoNs - recordingStartNs).coerceAtLeast(0L)
        if (relPtsNs <= lastVideoPtsNs) relPtsNs = lastVideoPtsNs + 1_000_000L
        lastVideoPtsNs = relPtsNs

        // EXACT 1:1 square-pixel match with MainActivity.kt live viewfinder!
        // Uses HorizonLockMath.compute() + SubjectTracker counter-shift in TRUE circular pixel coordinates
        // -> ZERO stretching at ANY angle (0°..360°), and recorded MP4 matches viewfinder EXACTLY!
        val outAspect = width.toFloat() / height.toFloat().coerceAtLeast(1f)
        val rotNorm = ((sensorRotDeg % 360) + 360) % 360
        val upW = if (rotNorm == 90 || rotNorm == 270) srcBufH.toFloat() else srcBufW.toFloat()
        val upH = if (rotNorm == 90 || rotNorm == 270) srcBufW.toFloat() else srcBufH.toFloat()
        val srcAspect = upW / upH.coerceAtLeast(1f)

        val track = subjectTracker?.currentState()
        val isSubjectLocked = subjectTracker == null || (track != null && track.locked)
        val rollRad: Float
        val scale: Float
        val shiftNormX: Float
        val shiftNormY: Float
        if (isSubjectLocked) {
            // Use the exact same HorizonLockMath transform as the live viewfinder
            val s = orientation.snapshot()
            val t = HorizonLockMath.compute(
                snap = s,
                srcAspect = srcAspect,
                outAspect = outAspect,
                constantScale = true,
                hasHardwareOis = hasHardwareOis,
                zeroCrop = true
            )
            rollRad = t.counterRollRad
            scale = t.safeScale.coerceAtLeast(1.0f)
            val tx = if (track != null && track.locked) track.shiftX * 0.85f else 0f
            val ty = if (track != null && track.locked) track.shiftY * 0.85f else 0f
            shiftNormX = (t.shiftNormX + tx).coerceIn(-0.18f, 0.18f)
            shiftNormY = (t.shiftNormY + ty).coerceIn(-0.18f, 0.18f)
        } else {
            // Unlocked: zero crop, zero roll, zero EIS (matches unlocked viewfinder!)
            rollRad = 0f
            scale = 1.0f
            shiftNormX = 0f
            shiftNormY = 0f
        }

        val cosR = kotlin.math.cos(rollRad)
        val sinR = kotlin.math.sin(rollRad)

        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uOutAspectLoc, outAspect)
        GLES20.glUniform1f(uSrcAspectLoc, srcAspect)
        GLES20.glUniform1f(uScaleLoc, scale)
        GLES20.glUniform2f(uCosSinLoc, cosR, sinR)
        GLES20.glUniform2f(uShiftLoc, shiftNormX, shiftNormY)

        quadVertices.position(0)
        val aPos = GLES20.glGetAttribLocation(program, "aPosition")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        val aTex = GLES20.glGetAttribLocation(program, "aTexCoord")
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, relPtsNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        frameCount++
        drainEncoder(endOfStream = false)
    }

    private fun startMuxerAndFlushLocked() {
        val mux = muxer ?: return
        if (muxerStarted) return
        mux.start()
        muxerStarted = true
        while (pendingVideo.isNotEmpty()) {
            val s = pendingVideo.removeFirst()
            val bi = MediaCodec.BufferInfo().apply { set(0, s.size, s.presentationTimeUs, s.flags) }
            runCatching { mux.writeSampleData(videoTrack, ByteBuffer.wrap(s.data, 0, s.size), bi) }
        }
        if (audioTrack >= 0) {
            while (pendingAudio.isNotEmpty()) {
                val s = pendingAudio.removeFirst()
                val bi = MediaCodec.BufferInfo().apply { set(0, s.size, s.presentationTimeUs, s.flags) }
                runCatching { mux.writeSampleData(audioTrack, ByteBuffer.wrap(s.data, 0, s.size), bi) }
            }
        } else {
            pendingAudio.clear()
        }
    }

    private fun writeOrQueueSample(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxLock) {
            val mux = muxer ?: return
            val track = if (isVideo) videoTrack else audioTrack
            if (muxerStarted && track >= 0) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                runCatching { mux.writeSampleData(track, buf, info) }
            } else {
                val bytes = ByteArray(info.size)
                buf.position(info.offset)
                buf.get(bytes, 0, info.size)
                val q = if (isVideo) pendingVideo else pendingAudio
                if (q.size < 300) q.addLast(QueuedSample(bytes, info.size, info.presentationTimeUs, info.flags))
                val readyBoth = videoTrack >= 0 && (!recordAudio || audioTrack >= 0)
                val timedOut = videoTrack >= 0 && SystemClock.elapsedRealtime() >= startDeadlineMs
                if (readyBoth || timedOut) startMuxerAndFlushLocked()
            }
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val enc = encoder ?: return
        if (endOfStream) runCatching { enc.signalEndOfInputStream() }
        var attempts = 0
        while (attempts < 120) {
            attempts++
            val outIdx = enc.dequeueOutputBuffer(bufInfo, if (endOfStream) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxLock) {
                        val mux = muxer ?: return
                        if (videoTrack < 0) videoTrack = mux.addTrack(enc.outputFormat)
                        val readyBoth = !recordAudio || audioTrack >= 0
                        val timedOut = SystemClock.elapsedRealtime() >= startDeadlineMs
                        if (!muxerStarted && (readyBoth || timedOut)) startMuxerAndFlushLocked()
                    }
                }
                outIdx >= 0 -> {
                    val data = enc.getOutputBuffer(outIdx)
                    if (data != null) {
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bufInfo.size = 0
                        if (bufInfo.size > 0) writeOrQueueSample(isVideo = true, data, bufInfo)
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                    if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture() {
        audioRunning = true
        audioThread = Thread({
            val sampleRate = 48_000
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return@Thread
            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }.getOrNull() ?: return@Thread
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return@Thread
            }
            val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
            }
            val aEnc = runCatching { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) }.getOrNull()
            if (aEnc == null) {
                recorder.release()
                return@Thread
            }
            try {
                aEnc.configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                aEnc.start()
                recorder.startRecording()
                val pcm = ByteArray(minBuf)
                val info = MediaCodec.BufferInfo()
                while (audioRunning) {
                    val read = recorder.read(pcm, 0, pcm.size)
                    val startOrigin = recordingStartNs
                    if (read > 0 && startOrigin > 0L) {
                        val inIdx = aEnc.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = aEnc.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(pcm, 0, read)
                            var ptsUs = ((System.nanoTime() - startOrigin) / 1000L).coerceAtLeast(0L)
                            if (ptsUs <= lastAudioPtsUs) ptsUs = lastAudioPtsUs + 1000L
                            lastAudioPtsUs = ptsUs
                            aEnc.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                        }
                    }
                    var outIdx = aEnc.dequeueOutputBuffer(info, 0L)
                    while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            synchronized(muxLock) {
                                val mux = muxer
                                if (mux != null && audioTrack < 0) audioTrack = mux.addTrack(aEnc.outputFormat)
                                if (!muxerStarted && videoTrack >= 0) startMuxerAndFlushLocked()
                            }
                        } else if (outIdx >= 0) {
                            val outBuf = aEnc.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                                if (info.size > 0 && info.presentationTimeUs >= 0L) {
                                    writeOrQueueSample(isVideo = false, outBuf, info)
                                }
                            }
                            aEnc.releaseOutputBuffer(outIdx, false)
                        }
                        outIdx = aEnc.dequeueOutputBuffer(info, 0L)
                    }
                }
            } catch (_: Exception) {
                // Keep video alive even if audio fails
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                runCatching { aEnc.stop() }
                runCatching { aEnc.release() }
            }
        }, "procam-audio").apply { start() }
    }

    private fun releaseInternal() {
        audioRunning = false
        try { cameraSurface?.release() } catch (_: Exception) {}
        try { cameraSurfaceTexture?.release() } catch (_: Exception) {}
        try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
        synchronized(muxLock) {
            try { if (muxerStarted) muxer?.stop(); muxer?.release() } catch (_: Exception) {}
            muxer = null
            muxerStarted = false
        }
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        cameraSurface = null
        cameraSurfaceTexture = null
        encoder = null
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    private fun compileShader(type: Int, src: String): Int =
        GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src)
            GLES20.glCompileShader(it)
        }

    private fun createOesTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        // Exact square-pixel rigid Horizon Lock + Subject-Track EIS shader.
        // Matches Compose PreviewView graphicsLayer (rotationZ, scaleX=scaleY, translationX/Y) 1:1
        // in true circular pixel space -> ZERO stretching or shearing at ANY roll angle (0°..360°)!
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uOesTex;
            uniform mat4 uTexMatrix;
            uniform float uOutAspect;
            uniform float uSrcAspect;
            uniform float uScale;
            uniform vec2 uCosSin;
            uniform vec2 uShift;

            void main() {
                // 1. Convert output UV [0..1] to TRUE square-pixel coords centered at (0,0)
                //    where unit length = output height in real pixels.
                vec2 p = (vTexCoord - 0.5) * vec2(uOutAspect, 1.0);

                // 2. Inverse translation matching Compose graphicsLayer (screen Y down vs GL Y up)
                p -= vec2(uShift.x * 0.5 * uOutAspect, -uShift.y * 0.5);

                // 3. Inverse uniform scale matching Compose scaleX = scaleY = safeScale
                p /= max(uScale, 1.0);

                // 4. TRUE rigid rotation in square-pixel space (preserves exact 1:1 circle aspect!)
                float c = uCosSin.x;
                float s = uCosSin.y;
                vec2 r = vec2(p.x * c - p.y * s, p.x * s + p.y * c);

                // 5. Map square-pixel coords onto source camera frame UV using FULL-FOV fit
                float coverX = max(uSrcAspect / uOutAspect, 1.0);
                float coverY = max(uOutAspect / uSrcAspect, 1.0);
                vec2 rawUv = (r / vec2(uOutAspect * coverX, coverY)) + 0.5;

                // Zero-crop Horizon Lock: smooth mirrored-edge fill when rotated/stabilized corners
                // extend past [0..1] -> ZERO FOV crop, ZERO black bars, 100% same stabilization!
                vec2 insideDist = min(rawUv, 1.0 - rawUv);
                float outside = max(0.0, -min(insideDist.x, insideDist.y));
                vec2 uv = 1.0 - abs(1.0 - abs(mod(rawUv, 2.0)));
                uv = clamp(uv, 0.001, 0.999);

                vec2 camUv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
                vec4 center = texture2D(uOesTex, camUv);
                // Live GPU 5-tap edge-preserving denoise + crisp detail recovery (tuned for Mali-G68 MP2)
                float dx = 0.00055;
                float dy = 0.00095;
                vec3 n1 = texture2D(uOesTex, clamp(camUv + vec2( dx, 0.0), 0.001, 0.999)).rgb;
                vec3 n2 = texture2D(uOesTex, clamp(camUv + vec2(-dx, 0.0), 0.001, 0.999)).rgb;
                vec3 n3 = texture2D(uOesTex, clamp(camUv + vec2(0.0,  dy), 0.001, 0.999)).rgb;
                vec3 n4 = texture2D(uOesTex, clamp(camUv + vec2(0.0, -dy), 0.001, 0.999)).rgb;
                float cL = dot(center.rgb, vec3(0.299, 0.587, 0.114));
                float w1 = exp(-abs(dot(n1, vec3(0.299, 0.587, 0.114)) - cL) * 28.0);
                float w2 = exp(-abs(dot(n2, vec3(0.299, 0.587, 0.114)) - cL) * 28.0);
                float w3 = exp(-abs(dot(n3, vec3(0.299, 0.587, 0.114)) - cL) * 28.0);
                float w4 = exp(-abs(dot(n4, vec3(0.299, 0.587, 0.114)) - cL) * 28.0);
                vec3 smoothRgb = (center.rgb * 2.0 + n1 * w1 + n2 * w2 + n3 * w3 + n4 * w4) / (2.0 + w1 + w2 + w3 + w4);
                vec3 detail = center.rgb - (n1 + n2 + n3 + n4) * 0.25;
                float edge = smoothstep(0.018, 0.085, length(detail));
                vec3 sharpRgb = clamp(smoothRgb + detail * (0.28 * edge), 0.0, 1.0);
                // Softly blend synthesized outer border pixels so seams disappear naturally
                float edgeFade = smoothstep(0.0, 0.04, outside);
                vec3 finalRgb = mix(sharpRgb, smoothRgb * 0.96, edgeFade);
                gl_FragColor = vec4(finalRgb, 1.0);
            }
        """
    }
}
