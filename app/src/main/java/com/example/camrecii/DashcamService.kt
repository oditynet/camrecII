package com.example.camrecii

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class DashcamService : LifecycleService() {
    companion object {
        const val CHANNEL_ID = "dashcam_bg_channel"
        const val ACTION_STOP = "ACTION_STOP_DASHCAM"
    }

    private var videoRecorder: RingBufferVideoRecorder? = null
    private var voiceListener: VoiceTriggerListener? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val notification = buildNotification("Загрузка голосовой модели...")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1001, notification)
        }

        videoRecorder = RingBufferVideoRecorder(this) { totalCount, fileInfo ->
            if (DashcamStats.config.value.soundEnabled) {
                beepSaved()
            }
            val statusText = "Сохранено: $totalCount шт. ($fileInfo)"
            DashcamStats.setStatus(statusText)
            updateNotification(statusText)
        }
        voiceListener = VoiceTriggerListener(this)
        voiceListener?.onAudioSamples = { samples, count ->
            videoRecorder?.feedAudio(samples, count)
        }

        lifecycleScope.launch {
            val loadedModel = voiceListener?.loadModel() ?: return@launch
            videoRecorder?.start(this@DashcamService)

            val cfg = DashcamStats.config.value
            val initialCount = DashcamStats.savedCount.value
            val deg = DashcamStats.resolvedDegrees.value
            val readyText = "Слушаю (${cfg.secondsBefore}с+${cfg.secondsAfter}с, $deg°) | Видео: $initialCount"
            DashcamStats.setStatus(readyText)
            updateNotification(readyText)

            voiceListener?.startListening(this) { matchedWord ->
                if (DashcamStats.config.value.soundEnabled) {
                    beepHeard()
                }
                vibrateShort()
                val secAfter = DashcamStats.config.value.secondsAfter
                val recordingText = "Команда «$matchedWord»! Дописываю +$secAfter сек..."
                DashcamStats.setStatus(recordingText)
                updateNotification(recordingText)
                videoRecorder?.triggerSave()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            DashcamStats.setStatus("Остановлено")
            stopSelf()
        }
        return START_STICKY
    }

    private fun beepHeard() {
        try { ToneGenerator(AudioManager.STREAM_ALARM, 100).startTone(ToneGenerator.TONE_PROP_BEEP, 200) } catch (e: Exception) {}
    }

    private fun beepSaved() {
        try { ToneGenerator(AudioManager.STREAM_ALARM, 100).startTone(ToneGenerator.TONE_PROP_ACK, 300) } catch (e: Exception) {}
    }

    private fun vibrateShort() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(250)
                }
            }
        } catch (e: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Фоновый видеорегистратор", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, DashcamService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(this, 1, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Голосовой регистратор")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_media_pause, "Остановить", stopPi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(1001, buildNotification(text))
    }

    override fun onDestroy() {
        voiceListener?.stopListening()
        videoRecorder?.release()
        super.onDestroy()
    }
}
