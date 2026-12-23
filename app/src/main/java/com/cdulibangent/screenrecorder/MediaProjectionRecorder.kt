package com.cdulibangent.screenrecorder

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean

/** Hardware video capture with an optional microphone/AAC track. */
class MediaProjectionRecorder(
    private val context: Context,
    private val projection: MediaProjection,
    private val config: RecorderConfig
) {
    private val stopping = AtomicBoolean(false)
    @Volatile private var paused = false
    private var codec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var surface: Surface? = null
    private var display: android.hardware.display.VirtualDisplay? = null
    private var muxer: MediaMuxer? = null
    private var descriptor: android.os.ParcelFileDescriptor? = null
    private var outputUri: android.net.Uri? = null
    private var drainThread: Thread? = null
    private var audioThread: Thread? = null
    private val muxerLock = Object()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    @Volatile private var failure: Throwable? = null

    fun start() {
        check(drainThread == null)
        val mime = config.mime
        val encoderName = config.hardwareEncoderName?.takeIf { name ->
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any {
                it.isEncoder && it.name == name && it.supportedTypes.any { t -> t.equals(mime, true) }
            }
        } ?: findHardwareEncoder(mime) ?: throw IllegalStateException("No compatible hardware encoder for $mime")
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "ScreenRecord_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ScreenRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Cannot create output video")
        outputUri = uri
        try {
            descriptor = context.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("Cannot open output video")
            val outputMuxer = MediaMuxer(descriptor!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outputMuxer
            val format = MediaFormat.createVideoFormat(mime, config.width, config.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val outputCodec = MediaCodec.createByCodecName(encoderName)
            codec = outputCodec
            outputCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = outputCodec.createInputSurface()
            outputCodec.start()

            if (config.microphoneEnabled) startAudioEncoder()

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
            display = projection.createVirtualDisplay("AndroidScreenRecorder", config.width, config.height,
                metrics.densityDpi, android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, null) ?: throw IllegalStateException("Cannot create virtual display")
            drainThread = Thread({ drainVideo(outputCodec, outputMuxer) }, "Recorder-VideoDrain").apply {
                priority = Thread.NORM_PRIORITY
                start()
            }
            if (config.microphoneEnabled) {
                audioThread = Thread({ captureAudio() }, "Recorder-AudioCapture").apply {
                    priority = Thread.NORM_PRIORITY
                    start()
                }
            }
        } catch (error: Throwable) {
            release(deleteOutput = true)
            throw error
        }
    }

    private fun startAudioEncoder() {
        val sampleRate = 44_100
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuffer > 0) { "Microphone audio configuration is unavailable" }
        val recorder = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer * 2, 8192))
        check(recorder.state == AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            "Unable to initialize microphone"
        }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            audioRecord = recorder
            audioCodec = encoder
            recorder.startRecording()
        } catch (error: Throwable) {
            recorder.release()
            runCatching { encoder.stop() }; encoder.release()
            throw error
        }
    }

    @Synchronized fun pause() {
        if (stopping.get() || paused) return
        display?.setSurface(null)
        paused = true
    }

    @Synchronized fun resume() {
        if (stopping.get() || !paused) return
        display?.setSurface(surface)
        paused = false
    }

    fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        runCatching { codec?.signalEndOfInputStream() }
        runCatching { audioRecord?.stop() }
        drainThread?.join(10_000)
        audioThread?.join(10_000)
        if (drainThread?.isAlive == true || audioThread?.isAlive == true) {
            failure = failure ?: IllegalStateException("Encoder shutdown timed out")
        }
        release(deleteOutput = failure != null)
        failure?.let { throw IllegalStateException("Recording failed", it) }
    }

    private fun registerTrack(isAudio: Boolean, format: MediaFormat, outputMuxer: MediaMuxer) {
        synchronized(muxerLock) {
            if (isAudio) {
                check(audioTrack == -1) { "Audio format changed twice" }
                audioTrack = outputMuxer.addTrack(format)
            } else {
                check(videoTrack == -1) { "Video format changed twice" }
                videoTrack = outputMuxer.addTrack(format)
            }
            val expected = if (config.microphoneEnabled) 2 else 1
            if (!muxerStarted && videoTrack >= 0 && (!config.microphoneEnabled || audioTrack >= 0)) {
                outputMuxer.start()
                muxerStarted = true
                muxerLock.notifyAll()
            }
        }
    }

    private fun writeSample(track: Int, buffer: java.nio.ByteBuffer, info: MediaCodec.BufferInfo, outputMuxer: MediaMuxer) {
        synchronized(muxerLock) {
            val deadline = System.currentTimeMillis() + 5_000
            while (!muxerStarted && !stopping.get() && System.currentTimeMillis() < deadline) {
                muxerLock.wait(50)
            }
            if (muxerStarted && info.size > 0) outputMuxer.writeSampleData(track, buffer, info)
        }
    }

    private fun drainVideo(outputCodec: MediaCodec, outputMuxer: MediaMuxer) {
        val info = MediaCodec.BufferInfo()
        var eos = false
        try {
            while (!eos) {
                val index = outputCodec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                        registerTrack(false, outputCodec.outputFormat, outputMuxer)
                    index >= 0 -> {
                        val buffer = outputCodec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            writeSample(videoTrack, buffer, info, outputMuxer)
                        }
                        eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        outputCodec.releaseOutputBuffer(index, false)
                    }
                }
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            synchronized(muxerLock) { muxerLock.notifyAll() }
        }
    }

    private fun captureAudio() {
        val recorder = audioRecord ?: return
        val encoder = audioCodec ?: return
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(4096)
        var samplesQueued = 0L
        var inputEnded = false
        var outputEnded = false
        try {
            while (!inputEnded && !stopping.get()) {
                if (paused) {
                    Thread.sleep(20)
                    continue
                }
                val count = recorder.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (count <= 0) continue
                var inputIndex = encoder.dequeueInputBuffer(10_000)
                if (inputIndex < 0) continue
                val input = encoder.getInputBuffer(inputIndex) ?: continue
                input.clear()
                val bytes = minOf(count, input.remaining())
                input.put(pcm, 0, bytes)
                val samples = bytes / 2
                val ptsUs = samplesQueued * 1_000_000L / 44_100L
                encoder.queueInputBuffer(inputIndex, 0, bytes, ptsUs, 0)
                samplesQueued += samples
                drainAudioOutput(encoder, info, muxer!!, false)
            }
            if (!inputEnded) {
                val index = encoder.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val ptsUs = samplesQueued * 1_000_000L / 44_100L
                    encoder.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputEnded = true
                }
            }
            val deadline = System.currentTimeMillis() + 8_000
            while (!outputEnded && System.currentTimeMillis() < deadline) {
                outputEnded = drainAudioOutput(encoder, info, muxer!!, true)
            }
            if (!outputEnded) throw IllegalStateException("AAC encoder did not finish")
        } catch (error: Throwable) {
            if (!stopping.get()) failure = error
        }
    }

    private fun drainAudioOutput(
        encoder: MediaCodec,
        info: MediaCodec.BufferInfo,
        outputMuxer: MediaMuxer,
        waitForOutput: Boolean
    ): Boolean {
        var ended = false
        do {
            val index = encoder.dequeueOutputBuffer(info, if (waitForOutput) 10_000 else 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return ended
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                    registerTrack(true, encoder.outputFormat, outputMuxer)
                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        buffer.position(info.offset); buffer.limit(info.offset + info.size)
                        writeSample(audioTrack, buffer, info, outputMuxer)
                    }
                    ended = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(index, false)
                    if (ended) return true
                }
            }
        } while (waitForOutput)
        return ended
    }

    private fun findHardwareEncoder(mime: String): String? =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } &&
                (if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                 else !info.name.startsWith("OMX.google.", true) && !info.name.startsWith("c2.android.", true))
        }?.name

    private fun release(deleteOutput: Boolean) {
        runCatching { audioRecord?.release() }; audioRecord = null
        runCatching { audioCodec?.stop() }; runCatching { audioCodec?.release() }; audioCodec = null
        runCatching { display?.release() }; display = null
        runCatching { surface?.release() }; surface = null
        runCatching { codec?.stop() }; runCatching { codec?.release() }; codec = null
        synchronized(muxerLock) {
            if (muxerStarted) runCatching { muxer?.stop() }
            muxerStarted = false
        }
        runCatching { muxer?.release() }; muxer = null
        runCatching { descriptor?.close() }; descriptor = null
        outputUri?.let { uri ->
            if (deleteOutput) runCatching { context.contentResolver.delete(uri, null, null) }
            else if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                runCatching { context.contentResolver.update(uri, values, null, null) }
            }
        }
        outputUri = null
    }
}
