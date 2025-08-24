package ru.adigital.funnydog

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.launch
import ru.adigital.funnydog.ui.theme.FunnyDogTheme
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            FunnyDogTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainScreen(innerPadding)
                }
            }
        }
    }
}

@SuppressLint("UnspecifiedRegisterReceiverFlag")
@Composable
private fun MainScreen(innerPadding: PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var hasMicPermission by remember { mutableStateOf(checkMicPermission(context)) }
    var hasNotifPermission by remember { mutableStateOf(checkNotifPermission(context)) }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
    }
    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPermission = granted
    }

    // Load/Save threshold
    val prefs = remember { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var thresholdDb by remember { mutableFloatStateOf(prefs.getFloat("threshold_dbfs", -30f)) }

    // UI state
    var isActive by remember { mutableStateOf(false) }
    var currentDbfs by remember { mutableFloatStateOf(Float.NEGATIVE_INFINITY) }
    var buttonEnabled by remember { mutableStateOf(true) }
    // removed pending/expected to always trust service broadcasts

    // Listen to broadcasts (throttle UI updates to ~10 Hz)
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            private var lastUpdateMs = 0L
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioMonitorService.ACTION_LEVEL_BROADCAST) {
                    val db = intent.getFloatExtra(
                        AudioMonitorService.EXTRA_DBFS,
                        Float.NEGATIVE_INFINITY
                    )
                    val active = intent.getBooleanExtra(AudioMonitorService.EXTRA_ACTIVE, false)
                    val now = System.currentTimeMillis()
                    if (!active) {
                        // Immediately show -∞ when monitoring is inactive
                        currentDbfs = Float.NEGATIVE_INFINITY
                        lastUpdateMs = now
                    } else if (now - lastUpdateMs >= 100) { // 10 Hz when active
                        currentDbfs = db
                        lastUpdateMs = now
                    }
                    // Always trust the service broadcast for active state
                    isActive = active
                }
            }
        }
        val filter = IntentFilter(AudioMonitorService.ACTION_LEVEL_BROADCAST)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        // query current state to sync UI whenever screen appears
        val q = Intent(context, AudioMonitorService::class.java).apply {
            action = AudioMonitorService.ACTION_QUERY_STATE
        }
        ContextCompat.startForegroundService(context, q)
        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Throwable) {
            }
        }
    }

    // periodic query in case a broadcast was missed (lifecycle-aware)
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(1000)
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AudioMonitorService::class.java).apply {
                        action = AudioMonitorService.ACTION_QUERY_STATE
                    }
                )
            } catch (_: Throwable) {
            }
        }
    }

    Column(
        modifier = Modifier
            .padding(innerPadding)
            .padding(16.dp)
            .fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = if (isActive) context.getString(R.string.monitoring_active) else context.getString(
                R.string.monitoring_inactive
            ),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center
        )

        val normalizedLevel = ((currentDbfs + 80f) / 80f).coerceIn(0f, 1f)
        LinearProgressIndicator(
            progress = { normalizedLevel },
            modifier = Modifier.fillMaxWidth()
        )
        Text(text = "${context.getString(R.string.level_label)}: ${formatDb(currentDbfs)} dBFS")

        Text(text = context.getString(R.string.threshold_label))
        Slider(
            value = thresholdDb,
            onValueChange = {
                thresholdDb = it
                prefs.edit { putFloat("threshold_dbfs", thresholdDb) }
                // push live threshold update to service
                val intent = Intent(context, AudioMonitorService::class.java).apply {
                    action = AudioMonitorService.ACTION_UPDATE_THRESHOLD
                    putExtra(AudioMonitorService.EXTRA_THRESHOLD_DBFS, thresholdDb)
                }
                ContextCompat.startForegroundService(context, intent)
            },
            valueRange = -80f..0f,
            modifier = Modifier.fillMaxWidth()
        )
        Text(text = "${formatDb(thresholdDb)} dBFS")

        Button(
            enabled = buttonEnabled,
            onClick = {
                scope.launch {
                    if (!buttonEnabled) return@launch
                    buttonEnabled = false
                    // Permissions
                    if (!hasMicPermission) {
                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        // Re-enable after a short delay to avoid rapid taps during system dialog
                        kotlinx.coroutines.delay(500)
                        buttonEnabled = true
                        return@launch
                    }
                    if (Build.VERSION.SDK_INT >= 33 && !hasNotifPermission) {
                        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        // continue regardless, as notifications are optional to request
                    }

                    if (!isActive) {
                        startMonitor(context)
                        isActive = true // optimistic UI
                        // ask service to broadcast current state immediately
                        val q = Intent(context, AudioMonitorService::class.java).apply {
                            action = AudioMonitorService.ACTION_QUERY_STATE
                        }
                        ContextCompat.startForegroundService(context, q)
                    } else {
                        stopMonitor(context)
                        isActive = false
                        currentDbfs = Float.NEGATIVE_INFINITY
                        // also query state to sync after stop
                        val q = Intent(context, AudioMonitorService::class.java).apply {
                            action = AudioMonitorService.ACTION_QUERY_STATE
                        }
                        ContextCompat.startForegroundService(context, q)
                    }
                    // Debounce button for a short period to prevent rapid toggles
                    kotlinx.coroutines.delay(500)
                    buttonEnabled = true
                }
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isActive) Color.Green else MaterialTheme.colorScheme.primary,
                contentColor = if (isActive) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary
            )
        ) {
            Text(if (isActive) context.getString(R.string.stop) else context.getString(R.string.start))
        }
    }
}

private fun startMonitor(context: Context) {
    val intent = Intent(context, AudioMonitorService::class.java).apply {
        action = AudioMonitorService.ACTION_START
    }
    ContextCompat.startForegroundService(context, intent)
}

private fun stopMonitor(context: Context) {
    val intent = Intent(context, AudioMonitorService::class.java).apply {
        action = AudioMonitorService.ACTION_STOP
    }
    ContextCompat.startForegroundService(context, intent)
}

private fun checkMicPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

private fun checkNotifPermission(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= 33)
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    else true

private fun formatDb(value: Float): String {
    if (value.isInfinite() || value.isNaN()) return "-∞"
    return String.format(Locale.getDefault(), "%.1f", value)
}

@Preview(showBackground = true)
@Composable
fun PreviewMainScreen() {
    FunnyDogTheme {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("Preview")
        }
    }
}