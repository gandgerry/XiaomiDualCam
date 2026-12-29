package com.xiaomi15t.dualcam.media

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import com.xiaomi15t.dualcam.camera.GlDualCompositor
import com.xiaomi15t.dualcam.camera.LandscapeCropProcessor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware-accelerated Dual Camera MP4 recorder built on:
 * - Video: `MediaCodec` (`video/avc`) surface input fed directly from [GlDualCompositor]
 * - Audio: `AudioRecord` (48kHz mono PCM-16) -> `MediaCodec` (`audio/mp4a-latm` AAC-LC 128kbps)
 * - Muxer: `MediaMuxer` writing directly to `DCIM/DualCam/` via Scoped Storage `MediaStore`
 *
 * Sets accurate MP4 `orientationHint` metadata so Forced Landscape 16:9 front clips and
 * Dual reaction videos play upright in every gallery app without re-encoding.
 */
class VideoCompositorRecorder(
    private val context: Context,
    private val compositor: GlDualCompositor
) {
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var pendingMedia: MediaStoreSaver.PendingMedia? = null
    private var inputSurface: Surface? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private val muxerLock = Any()

    private val isRecording = AtomicBoolean(false)
    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null
    private var audioEnabled = true
    private var startTimeNs = 0L
    private var lastAudioPtsUs = 0L

    fun startRecording(
        spec: LandscapeCropProcessor.VideoOutputSpec,
        enableAudio: Boolean,
        onStarted: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isRecording.compareAndSet(false, true)) return
        audioEnabled = enableAudio

        try {
            val fileName = MediaStoreSaver.createVideoFileName()
            val pending = MediaStoreSaver.createPendingVideo(context, fileName)
                ?: throw IllegalStateException("Unable to create MediaStore video entry in DCIM/DualCam/")
            pendingMedia = pending

            val pfd = MediaStoreSaver.openWriteDescriptor(context, pending.uri)
                ?: throw IllegalStateException("Unable to open MediaStore file descriptor")
            outputPfd = pfd

            val width = spec.width.let { if (it % 2 == 0) it else it - 1 }.coerceAtLeast(320)
            val height = spec.height.let { if (it % 2 == 0) it else it - 1 }.coerceAtLeast(240)
            val bitrate = estimateBitrate(width, height)

            // 1. Configure H.264 video encoder (surface input from GlDualCompositor)
            val videoFormat = MediaFormat.createVideoFormat(VIDEO_MIME, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val vEncoder = MediaCodec.createEncoderByType(VIDEO_MIME)
            vEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = vEncoder.createInputSurface()
            vEncoder.start()
            videoEncoder = vEncoder
            inputSurface = surface

            // 2. Configure MediaMuxer with explicit orientation hint
            val mediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                setOrientationHint(spec.orientationHintDegrees)
            }
            muxer = mediaMuxer
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false

            // 3. Configure AAC microphone encoder if permitted & enabled
            if (audioEnabled) {
                setupAudioPipeline()
            }

            startTimeNs = System.nanoTime()
            lastAudioPtsUs = 0L

            // 4. Start drain & audio capture threads
            videoDrainThread = Thread({ drainVideoLoop(vEncoder) }, "DualCam-VideoDrain").apply { start() }
            if (audioEnabled && audioRecord != null && audioEncoder != null) {
                audioThread = Thread({ recordAndEncodeAudioLoop() }, "DualCam-AudioEncode").apply { start() }
            }

            // 5. Hook compositor into encoder input surface
            compositor.startRecordingSurface(surface, width, height) {
                onStarted()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start dual video recording", t)
            cleanup(deleteOutput = true)
            onError("Recording failed to start: ${t.message}")
        }
    }

    /**
     * Stops recording cleanly, signals EOS on both video & audio codecs, finalizes the MP4,
     * commits `MediaStore` `IS_PENDING = 0`, and returns the saved video [Uri].
     */
    fun stopRecording(): Uri? {
        if (!isRecording.compareAndSet(true, false)) return null

        // Stop sending new frames to the encoder surface first
        compositor.stopRecordingSurface()

        // Signal video EOS
        runCatching { videoEncoder?.signalEndOfInputStream() }
        // Wait for video & audio drain loops to flush all buffered frames
        runCatching { videoDrainThread?.join(2500) }
        runCatching { audioThread?.join(2500) }

        val finalUri = pendingMedia?.uri
        val didMuxStart = synchronized(muxerLock) { muxerStarted }

        cleanup(deleteOutput = !didMuxStart)
        if (didMuxStart && finalUri != null) {
            return finalUri
        }
        return null
    }

    fun release() {
        if (isRecording.get()) {
            stopRecording()
        } else {
            cleanup(deleteOutput = true)
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioPipeline() {
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                audioEnabled = false
                Log.w(TAG, "AudioRecord failed to initialize; continuing video-only")
                return
            }

            val audioFormat = MediaFormat.createAudioFormat(AUDIO_MIME, AUDIO_SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
            }
            val aEncoder = MediaCodec.createEncoderByType(AUDIO_MIME)
            aEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aEncoder.start()
            recorder.startRecording()

            audioRecord = recorder
            audioEncoder = aEncoder
        } catch (t: Throwable) {
            Log.w(TAG, "Audio setup failed; continuing video-only", t)
            audioEnabled = false
            runCatching { audioRecord?.release() }
            runCatching { audioEncoder?.stop(); audioEncoder?.release() }
            audioRecord = null
            audioEncoder = null
        }
    }

    private fun drainVideoLoop(encoder: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        var eosReached = false
        while (!eosReached) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (t: Throwable) {
                Log.w(TAG, "Video dequeueOutputBuffer interrupted", t)
                break
            }

            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!isRecording.get()) {
                        // Give codec brief window to emit EOS
                        continue
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val m = muxer ?: return
                        if (videoTrackIndex == -1) {
                            videoTrackIndex = m.addTrack(encoder.outputFormat)
                            tryStartMuxerLocked()
                        }
                    }
                }
                outIndex >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(outIndex)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                runCatching {
                                    muxer?.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                                }
                            }
                        }
                    }
                    eosReached = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(outIndex, false)
                }
            }
        }
    }

    private fun recordAndEncodeAudioLoop() {
        val recorder = audioRecord ?: return
        val encoder = audioEncoder ?: return
        val pcmBuffer = ByteArray(2048)
        val bufferInfo = MediaCodec.BufferInfo()

        while (isRecording.get()) {
            val readBytes = recorder.read(pcmBuffer, 0, pcmBuffer.size)
            if (readBytes > 0) {
                val inputIndex = runCatching { encoder.dequeueInputBuffer(10_000L) }.getOrDefault(-1)
                if (inputIndex >= 0) {
                    val inputBuf = encoder.getInputBuffer(inputIndex)
                    inputBuf?.clear()
                    inputBuf?.put(pcmBuffer, 0, readBytes)
                    val ptsUs = ((System.nanoTime() - startTimeNs) / 1000L).coerceAtLeast(lastAudioPtsUs + 1L)
                    lastAudioPtsUs = ptsUs
                    runCatching {
                        encoder.queueInputBuffer(inputIndex, 0, readBytes, ptsUs, 0)
                    }
                }
            }
            drainAudioEncoder(encoder, bufferInfo, endOfStream = false)
        }

        // Send audio EOS
        val eosIndex = runCatching { encoder.dequeueInputBuffer(10_000L) }.getOrDefault(-1)
        if (eosIndex >= 0) {
            val ptsUs = ((System.nanoTime() - startTimeNs) / 1000L).coerceAtLeast(lastAudioPtsUs + 1L)
            runCatching {
                encoder.queueInputBuffer(eosIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        }
        drainAudioEncoder(encoder, bufferInfo, endOfStream = true)
    }

    private fun drainAudioEncoder(
        encoder: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean
    ) {
        var keepDraining = true
        while (keepDraining) {
            val outIndex = runCatching { encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L) }
                .getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> keepDraining = endOfStream
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val m = muxer ?: return
                        if (audioTrackIndex == -1) {
                            audioTrackIndex = m.addTrack(encoder.outputFormat)
                            tryStartMuxerLocked()
                        }
                    }
                }
                outIndex >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(outIndex)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrackIndex >= 0) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                runCatching {
                                    muxer?.writeSampleData(audioTrackIndex, encodedData, bufferInfo)
                                }
                            }
                        }
                    }
                    val eos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(outIndex, false)
                    if (eos) keepDraining = false
                }
            }
        }
    }

    private fun tryStartMuxerLocked() {
        val m = muxer ?: return
        val needsAudio = audioEnabled && audioEncoder != null
        val ready = videoTrackIndex >= 0 && (!needsAudio || audioTrackIndex >= 0)
        if (ready && !muxerStarted) {
            m.start()
            muxerStarted = true
            Log.i(TAG, "MediaMuxer started (videoTrack=$videoTrackIndex, audioTrack=$audioTrackIndex)")
        }
    }

    private fun cleanup(deleteOutput: Boolean) {
        val pending = pendingMedia
        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { muxer?.stop() }.onFailure { Log.w(TAG, "MediaMuxer stop failed", it) }
            }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
            videoTrackIndex = -1
            audioTrackIndex = -1
        }

        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null

        runCatching { outputPfd?.close() }
        outputPfd = null

        if (pending != null) {
            if (deleteOutput) {
                MediaStoreSaver.deletePending(context, pending)
            } else {
                MediaStoreSaver.commitPending(context, pending)
            }
        }
        pendingMedia = null
        videoDrainThread = null
        audioThread = null
    }

    private fun estimateBitrate(width: Int, height: Int): Int {
        val pixels = width * height
        return when {
            pixels >= 1920 * 1080 -> 12_000_000 // 12 Mbps crisp 1080p30
            pixels >= 1280 * 720 -> 7_500_000   // 7.5 Mbps 720p30
            else -> 4_500_000
        }
    }

    companion object {
        private const val TAG = "VideoCompositorRecorder"
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val TARGET_FPS = 30
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_BITRATE = 128_000
    }
}
