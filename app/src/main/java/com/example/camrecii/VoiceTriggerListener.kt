package com.example.camrecii

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

object ModelDiagnostics {
    private val _modelState = MutableStateFlow("Модель: не загружена")
    val modelState = _modelState.asStateFlow()

    private val _micState = MutableStateFlow("Микрофон: выключен")
    val micState = _micState.asStateFlow()

    fun setModelState(state: String) { _modelState.value = state }
    fun setMicState(state: String) { _micState.value = state }
}

class VoiceTriggerListener(private val ctx: Context) {
    private var model: Model? = null
    private var job: Job? = null
    private val running = AtomicBoolean(false)

    // Коллбэк для передачи сырого PCM-звука в AAC-энкодер видеорегистратора
    var onAudioSamples: ((ShortArray, Int) -> Unit)? = null

    suspend fun loadModel(): Model? = withContext(Dispatchers.IO) {
        if (model != null) {
            ModelDiagnostics.setModelState("Модель: ПОДКЛЮЧЕНА")
            return@withContext model
        }
        try {
            ModelDiagnostics.setModelState("Модель: загрузка...")
            val assetList = ctx.assets.list("vosk-model-small-ru-0.22")
            if (assetList.isNullOrEmpty()) {
                val err = "ОШИБКА: папка vosk-model-small-ru-0.22 не найдена в assets!"
                ModelDiagnostics.setModelState(err)
                DashcamStats.setStatus(err)
                return@withContext null
            }
            val dir = File(ctx.filesDir, "model-ru")
            if (!dir.exists() || (dir.listFiles()?.isEmpty() == true)) {
                dir.deleteRecursively()
                copyAssetDir("vosk-model-small-ru-0.22", dir)
            }
            val m = Model(dir.absolutePath)
            model = m
            ModelDiagnostics.setModelState("Модель: ПОДКЛЮЧЕНА И ГОТОВА")
            m
        } catch (e: Exception) {
            val err = "ОШИБКА Vosk: ${e.message}"
            ModelDiagnostics.setModelState(err)
            DashcamStats.setStatus(err)
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun startListening(scope: CoroutineScope, onTriggerWordDetected: (String) -> Unit) {
        val m = model ?: return
        if (running.getAndSet(true)) return

        job = scope.launch(Dispatchers.IO.limitedParallelism(1)) {
            val sr = 16000
            val bufSize = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2
            val rec = AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                ModelDiagnostics.setMicState("ОШИБКА: AudioRecord не инициализирован")
                running.set(false)
                return@launch
            }

            val recognizer = Recognizer(m, sr.toFloat())
            rec.startRecording()

            val wordsPreview = DashcamStats.config.value.parsedTriggerWords().joinToString(" / ")
            ModelDiagnostics.setMicState("Микрофон: СЛУШАЕТ ($wordsPreview)")

            val buffer = ShortArray(bufSize / 2)
            var lastTriggerMs = 0L
            var uiUpdateCounter = 0

            try {
                while (running.get() && isActive) {
                    val read = rec.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        // Отправляем копию сэмплов в аудио-буфер видеозаписи
                        onAudioSamples?.invoke(buffer.copyOf(read), read)

                        uiUpdateCounter++
                        if (uiUpdateCounter >= 15) {
                            uiUpdateCounter = 0
                            var maxAmp = 0
                            for (i in 0 until read) {
                                val amp = abs(buffer[i].toInt())
                                if (amp > maxAmp) maxAmp = amp
                            }
                            ModelDiagnostics.setMicState("Микрофон: СЛУШАЕТ (громкость: $maxAmp)")
                        }
                        val isFinal = recognizer.acceptWaveForm(buffer, read)
                        val json = if (isFinal) recognizer.result else recognizer.partialResult
                        val recognizedText = extractText(json)

                        if (recognizedText.isNotBlank()) {
                            DashcamStats.setStatus("Слышу: «$recognizedText»")
                        }

                        val activeWords = DashcamStats.config.value.parsedTriggerWords()
                        val matchedWord = activeWords.firstOrNull { recognizedText.contains(it) }

                        if (matchedWord != null) {
                            val now = System.currentTimeMillis()
                            val cooldownMs = (DashcamStats.config.value.secondsBefore + DashcamStats.config.value.secondsAfter) * 1000L + 500L
                            if (now - lastTriggerMs > cooldownMs) {
                                lastTriggerMs = now
                                recognizer.reset()
                                withContext(Dispatchers.Main) { onTriggerWordDetected(matchedWord) }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                ModelDiagnostics.setMicState("Ошибка микрофона: ${e.message}")
            } finally {
                try { rec.stop(); rec.release() } catch (e: Exception) {}
                recognizer.close()
                ModelDiagnostics.setMicState("Микрофон: остановлен")
            }
        }
    }

    private fun extractText(json: String): String {
        return try {
            val obj = JSONObject(json)
            if (obj.has("partial")) obj.optString("partial", "").lowercase()
            else obj.optString("text", "").lowercase()
        } catch (e: Exception) {
            ""
        }
    }

    fun stopListening() {
        running.set(false)
        job?.cancel()
        job = null
    }

    private fun copyAssetDir(assetPath: String, destDir: File) {
        val children = ctx.assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            destDir.parentFile?.mkdirs()
            ctx.assets.open(assetPath).use { input ->
                destDir.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            destDir.mkdirs()
            for (child in children) copyAssetDir("$assetPath/$child", File(destDir, child))
        }
    }
}
