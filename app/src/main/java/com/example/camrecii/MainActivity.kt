package com.example.camrecii

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.camrecii.ui.theme.CamreciiTheme
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CamreciiTheme {
                DashcamControlScreen()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashcamControlScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("camrecii_prefs", Context.MODE_PRIVATE) }

    LaunchedEffect(Unit) {
        val savedSecBefore = prefs.getInt("sec_before", 5)
        val savedSecAfter = prefs.getInt("sec_after", 4)
        val savedWords = prefs.getString("trigger_words", "запись, записать, сохранить, сохрани") ?: "запись, записать, сохранить, сохрани"
        val savedModeName = prefs.getString("mount_mode", PhoneMountMode.AUTO.name)
        val savedSound = prefs.getBoolean("sound_enabled", true)
        val savedRecordAudio = prefs.getBoolean("record_audio_in_video", true)
        val savedResName = prefs.getString("resolution", VideoResolutionOption.HD_720.name)
        val savedBitrate = prefs.getInt("bitrate_mbps", 6)
        val savedFps = prefs.getInt("fps", 30)

        val restoredMode = PhoneMountMode.entries.firstOrNull { it.name == savedModeName } ?: PhoneMountMode.AUTO
        val restoredRes = VideoResolutionOption.entries.firstOrNull { it.name == savedResName } ?: VideoResolutionOption.HD_720

        DashcamStats.updateConfig(
            DashcamConfig(
                secondsBefore = savedSecBefore,
                secondsAfter = savedSecAfter,
                triggerWordsRaw = savedWords,
                mountMode = restoredMode,
                soundEnabled = savedSound,
                recordAudioInVideo = savedRecordAudio,
                resolution = restoredRes,
                bitRateMbps = savedBitrate,
                fps = savedFps
            )
        )
    }

    var isRunning by remember { mutableStateOf(false) }

    val savedCount by DashcamStats.savedCount.collectAsState()
    val lastStatus by DashcamStats.lastStatus.collectAsState()
    val modelState by ModelDiagnostics.modelState.collectAsState()
    val micState by ModelDiagnostics.micState.collectAsState()
    val cfg by DashcamStats.config.collectAsState()

    fun saveAndApply(newCfg: DashcamConfig) {
        DashcamStats.updateConfig(newCfg)
        prefs.edit()
            .putInt("sec_before", newCfg.secondsBefore)
            .putInt("sec_after", newCfg.secondsAfter)
            .putString("trigger_words", newCfg.triggerWordsRaw)
            .putString("mount_mode", newCfg.mountMode.name)
            .putBoolean("sound_enabled", newCfg.soundEnabled)
            .putBoolean("record_audio_in_video", newCfg.recordAudioInVideo)
            .putString("resolution", newCfg.resolution.name)
            .putInt("bitrate_mbps", newCfg.bitRateMbps)
            .putInt("fps", newCfg.fps)
            .apply()
    }
    val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    val allPermissionsToAsk = buildList {
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    val startServiceAction = {
        val intent = Intent(context, DashcamService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        isRunning = true
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val camOk = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micOk = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        if (camOk && micOk) {
            startServiceAction()
        } else {
            DashcamStats.setStatus("НЕТ ПРАВ: Камера=$camOk, Микрофон=$micOk")
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(text = "Сохранено видео: $savedCount", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Spacer(modifier = Modifier.height(10.dp))

            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(text = "Длительность клипа (итого: ${cfg.secondsBefore + cfg.secondsAfter} сек)", fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(text = "Секунд ДО команды: ${cfg.secondsBefore} с")
                    Slider(
                        value = cfg.secondsBefore.toFloat(),
                        onValueChange = { saveAndApply(cfg.copy(secondsBefore = it.roundToInt())) },
                        valueRange = 1f..15f,
                        steps = 13,
                        enabled = !isRunning
                    )
                    Text(text = "Секунд ПОСЛЕ команды: ${cfg.secondsAfter} с")
                    Slider(
                        value = cfg.secondsAfter.toFloat(),
                        onValueChange = { saveAndApply(cfg.copy(secondsAfter = it.roundToInt())) },
                        valueRange = 1f..15f,
                        steps = 13,
                        enabled = !isRunning
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(text = "Слова-команды (через запятую):", fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedTextField(
                        value = cfg.triggerWordsRaw,
                        onValueChange = { saveAndApply(cfg.copy(triggerWordsRaw = it)) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isRunning,
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Звуковой сигнал при записи", fontWeight = FontWeight.Medium)
                        Switch(
                            checked = cfg.soundEnabled,
                            onCheckedChange = { saveAndApply(cfg.copy(soundEnabled = it)) }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = "Записывать звук в видео", fontWeight = FontWeight.Medium)
                        Switch(
                            checked = cfg.recordAudioInVideo,
                            enabled = !isRunning,
                            onCheckedChange = { saveAndApply(cfg.copy(recordAudioInVideo = it)) }
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))

            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(text = "Разрешение видео:", fontWeight = FontWeight.Bold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        VideoResolutionOption.entries.forEach { res ->
                            FilterChip(
                                selected = (cfg.resolution == res),
                                onClick = { saveAndApply(cfg.copy(resolution = res)) },
                                label = { Text(res.label) },
                                enabled = !isRunning
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(text = "Частота кадров (FPS):", fontWeight = FontWeight.Bold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(15, 24, 30, 60).forEach { f ->
                            FilterChip(
                                selected = (cfg.fps == f),
                                onClick = { saveAndApply(cfg.copy(fps = f)) },
                                label = { Text("$f fps") },
                                enabled = !isRunning
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(text = "Битрейт (качество сжатия):", fontWeight = FontWeight.Bold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(2, 4, 6, 10).forEach { mbps ->
                            FilterChip(
                                selected = (cfg.bitRateMbps == mbps),
                                onClick = { saveAndApply(cfg.copy(bitRateMbps = mbps)) },
                                label = { Text("$mbps Мбит/с") },
                                enabled = !isRunning
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(text = "Ориентация камеры:", fontWeight = FontWeight.Bold)
                    PhoneMountMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = (mode == cfg.mountMode),
                                    enabled = !isRunning,
                                    onClick = { saveAndApply(cfg.copy(mountMode = mode)) }
                                )
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = (mode == cfg.mountMode), enabled = !isRunning, onClick = null)
                            Text(
                                text = mode.title,
                                modifier = Modifier.padding(start = 6.dp),
                                color = if (isRunning) Color.Gray else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = modelState,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            modelState.contains("ПОДКЛЮЧЕНА") -> Color(0xFF1B5E20)
                            modelState.contains("ОШИБКА") -> Color(0xFFB71C1C)
                            else -> MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(text = micState, style = MaterialTheme.typography.bodySmall)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(text = lastStatus, fontWeight = FontWeight.Medium, textAlign = TextAlign.Start, style = MaterialTheme.typography.bodyMedium)
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Button(
                onClick = {
                    if (!isRunning) {
                        val coreGranted = requiredPermissions.all {
                            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
                        }
                        if (coreGranted) {
                            startServiceAction()
                        } else {
                            launcher.launch(allPermissionsToAsk)
                        }
                    } else {
                        context.stopService(Intent(context, DashcamService::class.java))
                        DashcamStats.setStatus("Остановлено пользователем")
                        isRunning = false
                    }
                },
                modifier = Modifier.fillMaxWidth().height(56.dp)
            ) {
                Text(
                    text = if (isRunning) "Остановить регистратор" else "Запустить (${cfg.secondsBefore}с ДО + ${cfg.secondsAfter}с ПОСЛЕ)",
                    fontSize = 16.sp
                )
            }
        }
    }
}
