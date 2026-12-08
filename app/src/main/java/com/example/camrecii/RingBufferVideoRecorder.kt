package com.example.camrecii

import android.content.ContentValues
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import kotlin.math.abs

enum class PhoneMountMode(val title: String, val degrees: Int) {
    AUTO("Авто (определить при запуске)", -1),
    PORTRAIT("Вертикально (обычно)", 90),
    LANDSCAPE_LEFT("Горизонтально (кнопками вверх)", 0),
    LANDSCAPE_RIGHT("Горизонтально (кнопками вниз)", 180),
    PORTRAIT_UPSIDE_DOWN("Вертикально (вверх ногами)", 270)
}

enum class VideoResolutionOption(val label: String, val width: Int, val height: Int) {
    SD_480("640×480 (SD)", 640, 480),
    HD_720("1280×720 (HD)", 1280, 720),
    FHD_1080("1920×1080 (FullHD)", 1920, 1080)
}

data class DashcamConfig(
    val secondsBefore: Int = 5,
    val secondsAfter: Int = 4,
    val triggerWordsRaw: String = "запись, записать, сохранить, сохрани",
    val mountMode: PhoneMountMode = PhoneMountMode.AUTO,
    val soundEnabled: Boolean = true,
    val recordAudioInVideo: Boolean = true,
    val resolution: VideoResolutionOption = VideoResolutionOption.HD_720,
    val bitRateMbps: Int = 6,
    val fps: Int = 30
) {
    fun parsedTriggerWords(): List<String> {
        return triggerWordsRaw
            .split(",", ";", "\n")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf("запись") }
    }
}

object DashcamStats {
    private val _savedCount = MutableStateFlow(0)
    val savedCount = _savedCount.asStateFlow()

    private val _lastStatus = MutableStateFlow("Ожидание запуска")
    val lastStatus = _lastStatus.asStateFlow()

    private val _config = MutableStateFlow(DashcamConfig())
    val config = _config.asStateFlow()

    private val _resolvedDegrees = MutableStateFlow(90)
    val resolvedDegrees = _resolvedDegrees.asStateFlow()

    fun setCount(count: Int) { _savedCount.value = count }
    fun incrementCount() { _savedCount.value += 1 }
    fun setStatus(status: String) { _lastStatus.value = status }

    fun updateConfig(newConfig: DashcamConfig) {
        _config.value = newConfig
        if (newConfig.mountMode != PhoneMountMode.AUTO) {
            _resolvedDegrees.value = newConfig.mountMode.degrees
        }
    }

    fun setResolvedDegrees(deg: Int) { _resolvedDegrees.value = deg }
}

class RingBufferVideoRecorder(
    private val ctx: Context,
    private val onClipSaved: (totalCount: Int, fileName: String) -> Unit
) {
    private var actualWidth = 0
    private var actualHeight = 0
    private var videoCodec: MediaCodec? = null
    private var videoOutputFormat: MediaFormat? = null

    private var audioCodec: MediaCodec? = null
    private var audioOutputFormat: MediaFormat? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val audioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var reusableNv12: ByteArray? = null

    private class EncodedFrame(
        val data: ByteArray,
        val flags: Int,
        val presentationTimeUs: Long
    )

    private val videoBuffer = ConcurrentLinkedDeque<EncodedFrame>()
    private val audioBuffer = ConcurrentLinkedDeque<EncodedFrame>()

    @Volatile private var isSaving = false
    private var saveTriggerTimeUs = 0L
    @Volatile private var startTimeNs = 0L

    init { DashcamStats.setCount(countExistingVideos()) }

    private fun countExistingVideos(): Int {
        return try {
            val projection = arrayOf(MediaStore.Video.Media._ID)
            val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            } else {
                "${MediaStore.Video.Media.DATA} LIKE ?"
            }
            ctx.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection, selection, arrayOf("%camrecii%"), null
            )?.use { cursor -> cursor.count } ?: 0
        } catch (e: Exception) { 0 }
    }

    fun resolveOrientationBeforeStart(onResolved: (Int) -> Unit) {
        val mode = DashcamStats.config.value.mountMode
        if (mode != PhoneMountMode.AUTO) {
            DashcamStats.setResolvedDegrees(mode.degrees)
            onResolved(mode.degrees)
            return
        }
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || accel == null) {
            DashcamStats.setResolvedDegrees(90)
            onResolved(90)
            return
        }
        var handled = false
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (handled) return
                handled = true
                sm.unregisterListener(this)
                val x = event.values.get(0)
                val y = event.values.get(1)
                val deg = if (abs(x) > abs(y)) {
                    if (x > 0) 0 else 180
                } else {
                    if (y >= 0) 90 else 270
                }
                DashcamStats.setResolvedDegrees(deg)
                onResolved(deg)
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
    }
    @OptIn(ExperimentalCamera2Interop::class)
    fun start(lifecycleOwner: LifecycleOwner) {
        startTimeNs = System.nanoTime()
        if (DashcamStats.config.value.recordAudioInVideo) {
            setupAudioCodec()
        }
        resolveOrientationBeforeStart {
            startCameraInternal(lifecycleOwner)
        }
    }

    private fun setupAudioCodec() {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 16000, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (e: Exception) {
            Log.e("DASHCAM_ERR", "Ошибка запуска AAC аудиокодека: ${e.message}", e)
        }
    }

    fun feedAudio(samples: ShortArray, count: Int) {
        if (!DashcamStats.config.value.recordAudioInVideo) return
        val ac = audioCodec ?: return
        if (startTimeNs == 0L) return
        audioExecutor.execute {
            try {
                val pcmBytes = ByteArray(count * 2)
                ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples, 0, count)

                var offset = 0
                while (offset < pcmBytes.size) {
                    val inputIndex = ac.dequeueInputBuffer(5_000)
                    if (inputIndex >= 0) {
                        val inputBuffer = ac.getInputBuffer(inputIndex) ?: break
                        inputBuffer.clear()
                        val chunkLen = minOf(inputBuffer.remaining(), pcmBytes.size - offset)
                        inputBuffer.put(pcmBytes, offset, chunkLen)
                        val ptsUs = (System.nanoTime() - startTimeNs) / 1000L
                        ac.queueInputBuffer(inputIndex, 0, chunkLen, ptsUs, 0)
                        offset += chunkLen
                    } else {
                        break
                    }
                }

                val cfg = DashcamStats.config.value
                val maxBufferDurationUs = (cfg.secondsBefore + cfg.secondsAfter) * 1_000_000L + 1_500_000L
                val bufferInfo = MediaCodec.BufferInfo()
                var outputIndex = ac.dequeueOutputBuffer(bufferInfo, 0)
                while (outputIndex >= 0) {
                    val encodedData = ac.getOutputBuffer(outputIndex)
                    if (encodedData != null && bufferInfo.size > 0) {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val bytes = ByteArray(bufferInfo.size)
                            encodedData.position(bufferInfo.offset)
                            encodedData.get(bytes)
                            audioBuffer.addLast(EncodedFrame(bytes, bufferInfo.flags, bufferInfo.presentationTimeUs))
                            if (!isSaving) {
                                while (audioBuffer.isNotEmpty() &&
                                    (bufferInfo.presentationTimeUs - audioBuffer.first.presentationTimeUs) > maxBufferDurationUs
                                ) {
                                    audioBuffer.pollFirst()
                                }
                            }
                        }
                    }
                    ac.releaseOutputBuffer(outputIndex, false)
                    outputIndex = ac.dequeueOutputBuffer(bufferInfo, 0)
                }
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    audioOutputFormat = ac.outputFormat
                }
            } catch (e: Exception) {
                Log.e("DASHCAM_ERR", "feedAudio: ${e.message}", e)
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCameraInternal(lifecycleOwner: LifecycleOwner) {
        val cfg = DashcamStats.config.value
        val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(cfg.resolution.width, cfg.resolution.height),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                ).build()

            val builder = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)

            val ext = Camera2Interop.Extender(builder)
            ext.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(cfg.fps, cfg.fps)
            )

            val imageAnalysis = builder.build()

            imageAnalysis.setAnalyzer(executor) { image ->
                if (videoCodec == null) {
                    actualWidth = image.width
                    actualHeight = image.height
                    setupVideoCodec(actualWidth, actualHeight, cfg.fps, cfg.bitRateMbps * 1_000_000)
                }
                encodeVideoFrame(image)
                image.close()
            }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, imageAnalysis)
            } catch (e: Exception) {
                DashcamStats.setStatus("Ошибка камеры: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    private fun setupVideoCodec(w: Int, h: Int, targetFps: Int, targetBitRate: Int) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, targetBitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 0.5f)
        }
        videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun encodeVideoFrame(image: ImageProxy) {
        val mc = videoCodec ?: return
        val cfg = DashcamStats.config.value
        val beforeUs = cfg.secondsBefore * 1_000_000L
        val afterUs = cfg.secondsAfter * 1_000_000L
        val maxBufferDurationUs = beforeUs + afterUs + 1_500_000L

        try {
            val inputIndex = mc.dequeueInputBuffer(5_000)
            if (inputIndex >= 0) {
                val inputBuffer = mc.getInputBuffer(inputIndex) ?: return
                inputBuffer.clear()
                val nv12 = fastYuv420ToNv12(image)
                inputBuffer.put(nv12)
                val ptsUs = (System.nanoTime() - startTimeNs) / 1000L
                mc.queueInputBuffer(inputIndex, 0, nv12.size, ptsUs, 0)
            }
            val bufferInfo = MediaCodec.BufferInfo()
            var outputIndex = mc.dequeueOutputBuffer(bufferInfo, 0)
            while (outputIndex >= 0) {
                val encodedData = mc.getOutputBuffer(outputIndex)
                if (encodedData != null && bufferInfo.size > 0) {
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val bytes = ByteArray(bufferInfo.size)
                        encodedData.position(bufferInfo.offset)
                        encodedData.get(bytes)
                        videoBuffer.addLast(EncodedFrame(bytes, bufferInfo.flags, bufferInfo.presentationTimeUs))
                        if (!isSaving) {
                            while (videoBuffer.isNotEmpty() &&
                                (bufferInfo.presentationTimeUs - videoBuffer.first.presentationTimeUs) > maxBufferDurationUs
                            ) { videoBuffer.pollFirst() }
                        } else if (bufferInfo.presentationTimeUs >= saveTriggerTimeUs + afterUs) {
                            isSaving = false
                            val videoSnapshot = videoBuffer.toList()
                            val audioSnapshot = audioBuffer.toList()
                            val triggerTs = saveTriggerTimeUs
                            executor.execute {
                                writeMp4ToGallery(videoSnapshot, audioSnapshot, triggerTs, beforeUs, afterUs)
                            }
                        }
                    }
                }
                mc.releaseOutputBuffer(outputIndex, false)
                outputIndex = mc.dequeueOutputBuffer(bufferInfo, 0)
            }
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoOutputFormat = mc.outputFormat
            }
        } catch (e: Exception) {
            Log.e("DASHCAM_ERR", "encodeVideoFrame: ${e.message}", e)
        }
    }
    fun triggerSave() {
        if (isSaving || videoBuffer.isEmpty()) return
        saveTriggerTimeUs = videoBuffer.last.presentationTimeUs
        isSaving = true
    }

    private fun writeMp4ToGallery(
        vFrames: List<EncodedFrame>,
        aFrames: List<EncodedFrame>,
        triggerTs: Long,
        beforeUs: Long,
        afterUs: Long
    ) {
        val vFormat = videoOutputFormat ?: return
        val startTargetTs = triggerTs - beforeUs
        val endTargetTs = triggerTs + afterUs

        var startIndex = vFrames.indexOfFirst { frame ->
            frame.presentationTimeUs >= startTargetTs && (frame.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        }
        if (startIndex == -1) {
            startIndex = vFrames.indexOfFirst { frame -> (frame.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 }
        }
        if (startIndex == -1) return

        val tempFile = File(ctx.cacheDir, "clip_${System.currentTimeMillis()}.mp4")
        try {
            val muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(DashcamStats.resolvedDegrees.value)
            val videoTrackIndex = muxer.addTrack(vFormat)

            val aFormat = audioOutputFormat
            val audioTrackIndex = if (DashcamStats.config.value.recordAudioInVideo && aFormat != null && aFrames.isNotEmpty()) {
                muxer.addTrack(aFormat)
            } else {
                -1
            }

            muxer.start()

            val info = MediaCodec.BufferInfo()
            val basePts = vFrames.get(startIndex).presentationTimeUs
            var count = 0

            for (i in startIndex until vFrames.size) {
                val f = vFrames.get(i)
                if (f.presentationTimeUs > endTargetTs) break
                info.offset = 0
                info.size = f.data.size
                info.flags = f.flags
                info.presentationTimeUs = f.presentationTimeUs - basePts
                muxer.writeSampleData(videoTrackIndex, ByteBuffer.wrap(f.data), info)
                count++
            }

            if (audioTrackIndex != -1) {
                var lastAudioPts = -1L
                for (af in aFrames) {
                    if (af.presentationTimeUs < basePts) continue
                    if (af.presentationTimeUs > endTargetTs) break
                    val relPts = af.presentationTimeUs - basePts
                    if (relPts <= lastAudioPts) continue
                    lastAudioPts = relPts

                    info.offset = 0
                    info.size = af.data.size
                    info.flags = af.flags
                    info.presentationTimeUs = relPts
                    muxer.writeSampleData(audioTrackIndex, ByteBuffer.wrap(af.data), info)
                }
            }

            muxer.stop()
            muxer.release()

            val savedName = saveFileToMediaStore(tempFile)
            if (savedName != null) {
                DashcamStats.incrementCount()
                val total = DashcamStats.savedCount.value
                mainHandler.post { onClipSaved(total, "$savedName ($count кадр.)") }
            }
        } catch (e: Exception) {
            DashcamStats.setStatus("ОШИБКА сохранения: ${e.message}")
        } finally {
            tempFile.delete()
        }
    }

    private fun saveFileToMediaStore(file: File): String? {
        val name = "REC_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/camrecii")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        ctx.contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
        }
        return name
    }

    private fun fastYuv420ToNv12(image: ImageProxy): ByteArray {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val totalSize = ySize + ySize / 2
        val nv12 = reusableNv12?.takeIf { it.size == totalSize } ?: ByteArray(totalSize).also { reusableNv12 = it }

        val yPlane = image.planes.get(0)
        val uPlane = image.planes.get(1)
        val vPlane = image.planes.get(2)

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        if (yRowStride == w) {
            yBuffer.position(0)
            yBuffer.get(nv12, 0, ySize)
        } else {
            for (row in 0 until h) {
                yBuffer.position(row * yRowStride)
                yBuffer.get(nv12, row * w, w)
            }
        }

        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride
        val uvHeight = h / 2
        val uvWidth = w / 2
        var pos = ySize

        if (uvPixelStride == 2 && uvRowStride == w) {
            uBuffer.position(0)
            val copyLen = minOf(uBuffer.remaining(), ySize / 2)
            uBuffer.get(nv12, ySize, copyLen)
        } else {
            for (row in 0 until uvHeight) {
                val rowStart = row * uvRowStride
                for (col in 0 until uvWidth) {
                    val offset = rowStart + col * uvPixelStride
                    nv12.set(pos++, uBuffer.get(offset))
                    nv12.set(pos++, vBuffer.get(offset))
                }
            }
        }
        return nv12
    }

    fun release() {
        try { videoCodec?.stop(); videoCodec?.release() } catch (e: Exception) {}
        try { audioCodec?.stop(); audioCodec?.release() } catch (e: Exception) {}
        videoCodec = null
        audioCodec = null
        executor.shutdown()
        audioExecutor.shutdown()
    }
}
