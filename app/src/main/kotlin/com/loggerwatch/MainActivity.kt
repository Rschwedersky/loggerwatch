package com.loggerwatch

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.wear.compose.material.*
import java.io.File
import java.time.Instant
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { PassiveLoggerScreen() } }
    }
}

@Composable
fun PassiveLoggerScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val passiveClient = remember { HealthServices.getClient(context).passiveMonitoringClient }

    var statusText by remember { mutableStateOf("Idle") }
    var fileSizeKb by remember { mutableStateOf(0L) }

    fun refreshFileSize() {
        val file = File(context.getExternalFilesDir(null), "passive_sleep_log.csv")
        fileSizeKb = if (file.exists()) file.length() / 1024 else 0L
    }

    LaunchedEffect(Unit) { refreshFileSize() }

    val bgPermissionLauncher =
            rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted
                ->
                if (granted) {
                    scope.launch {
                        val config =
                                PassiveListenerConfig.builder()
                                        .setShouldUserActivityInfoBeRequested(true)
                                        .build()

                        passiveClient
                                .setPassiveListenerServiceAsync(
                                        PassiveSleepService::class.java,
                                        config
                                )
                                .await()

                        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                        val mode = if (pm.isPowerSaveMode) "ECONOMY" else "NORMAL"
                        val now = Instant.now()
                        PassiveSleepService.appendCsv(
                                context,
                                listOf("$now,${now.toEpochMilli()},$mode,UNKNOWN,REGISTERED,0")
                        )

                        statusText = "Registered (Sleep-Only)"
                        refreshFileSize()
                    }
                } else {
                    statusText = "Allow 'All the time' sensor access"
                }
            }

    val fgPermissionsLauncher =
            rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
            ) { perms ->
                val allGranted = perms.values.all { it }
                if (allGranted) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        bgPermissionLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
                    } else {
                        bgPermissionLauncher.launch(Manifest.permission.BODY_SENSORS)
                    }
                } else {
                    statusText = "Permissions denied"
                }
            }

    Scaffold(timeText = { TimeText() }) {
        Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                    text = statusText,
                    style = MaterialTheme.typography.caption1,
                    textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = "CSV: ${fileSizeKb} KB", style = MaterialTheme.typography.caption2)
            Spacer(modifier = Modifier.height(8.dp))

            Button(
                    onClick = {
                        val needed =
                                buildList {
                                            add(Manifest.permission.BODY_SENSORS)
                                            add(Manifest.permission.ACTIVITY_RECOGNITION)
                                            if (Build.VERSION.SDK_INT >= 34) {
                                                add("android.permission.health.READ_HEART_RATE")
                                            }
                                        }
                                        .toTypedArray()
                        val hasAll =
                                needed.all {
                                    ContextCompat.checkSelfPermission(context, it) ==
                                            PackageManager.PERMISSION_GRANTED
                                }
                        if (hasAll && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            bgPermissionLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
                        } else {
                            fgPermissionsLauncher.launch(needed)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
            ) { Text("Start Passive Log") }

            Spacer(modifier = Modifier.height(6.dp))

            CompactButton(
                    onClick = {
                        scope.launch {
                            SleepHrReceiver.cancel(context)
                            passiveClient.clearPassiveListenerServiceAsync().await()
                            statusText = "Stopped"
                            refreshFileSize()
                        }
                    }
            ) { Text("Stop") }

            Spacer(modifier = Modifier.height(6.dp))

            CompactButton(
                    onClick = {
                        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                        if (!pm.isPowerSaveMode) {
                            context.startForegroundService(
                                    Intent(context, ActiveSleepService::class.java)
                            )
                            statusText = "Active Test Running"
                        } else {
                            context.getSharedPreferences(
                                            "passive_sleep_prefs",
                                            Context.MODE_PRIVATE
                                    )
                                    .edit()
                                    .putString("last_sleep_state", "ASLEEP")
                                    .apply()
                            SleepHrReceiver.scheduleNext(context, delayMs = 2_000L)
                            statusText = "Economy Test in 2s"
                        }
                    }
            ) { Text("Test Now") }
        }
    }
}
