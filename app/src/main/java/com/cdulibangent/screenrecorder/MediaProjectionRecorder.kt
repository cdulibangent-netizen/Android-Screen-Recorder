package com.cdulibangent.screenrecorder

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean

/** Hardware capture pipeline. Pause detaches the capture surface without restarting the encoder. */
class MediaProjectionRecorder(
    private val context: Context,
    private val projection: MediaProjection,
    private val config: RecorderConfig
) {
    private val stopping = AtomicBoolean(false)
    @Volatile private var paused = false
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var muxer: MediaMuxer? = null
    private var descriptor: android.os.ParcelFileDescriptor? = null
    private var outputUri: android.net.Uri? = null
    private var drainThread: Thread? = null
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
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
            display = projection.createVirtualDisplay("AndroidScreenRecorder", config.width, config.height,
                metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
                ?: throw IllegalStateException("Cannot create virtual display")
            drainThread = Thread({ drain(outputCodec, outputMuxer) }, "Recorder-EncoderDrain").apply {
                priority = Thread.NORM_PRIORITY
                start()
            }
        } catch (error: Throwable) {
            release(deleteOutput = true)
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
        if (stopping.compareAndSet(false, true)) runCatching { codec?.signalEndOfInputStream() }
        drainThread?.join(8_000)
        if (drainThread?.isAlive == true) {
            runCatching { codec?.stop() }
            drainThread?.join(1_000)
        }
        release(deleteOutput = failure != null)
        failure?.let { throw IllegalStateException("Recording failed", it) }
    }

    private fun drain(outputCodec: MediaCodec, outputMuxer: MediaMuxer) {
        val info = MediaCodec.BufferInfo()
        var track = -1
        var muxerStarted = false
        var eos = false
        try {
            while (!eos) {
                val index = outputCodec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!muxerStarted) { "Output format changed twice" }
                        track = outputMuxer.addTrack(outputCodec.outputFormat)
                        outputMuxer.start()
                        muxerStarted = true
                    }
                    index >= 0 -> {
                        val buffer = outputCodec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 && muxerStarted) {
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            outputMuxer.writeSampleData(track, buffer, info)
                        }
                        eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        outputCodec.releaseOutputBuffer(index, false)
                    }
                }
            }
            check(muxerStarted) { "Encoder returned no output format" }
        } catch (error: Throwable) {
            failure = error
        } finally {
            if (muxerStarted) runCatching { outputMuxer.stop() }
        }
    }

    private fun findHardwareEncoder(mime: String): String? =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } &&
                (if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                 else !info.name.startsWith("OMX.google.", true) && !info.name.startsWith("c2.android.", true))
        }?.name

    private fun release(deleteOutput: Boolean) {
        runCatching { display?.release() }; display = null
        runCatching { surface?.release() }; surface = null
        runCatching { codec?.stop() }; runCatching { codec?.release() }; codec = null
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