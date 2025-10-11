package ru.adigital.funnydog

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.random.Random

class AudioMonitorService : Service() {

    companion object {
        const val ACTION_START = "ru.adigital.funnydog.action.START"
        const val ACTION_STOP = "ru.adigital.funnydog.action.STOP"
        const val ACTION_UPDATE_THRESHOLD = "ru.adigital.funnydog.action.UPDATE_THRESHOLD"
        const val ACTION_QUERY_STATE = "ru.adigital.funnydog.action.QUERY_STATE"
        const val ACTION_LEVEL_BROADCAST = "ru.adigital.funnydog.action.LEVEL"
        const val EXTRA_DBFS = "dbfs"
        const val EXTRA_ACTIVE = "active"
        const val EXTRA_THRESHOLD_DBFS = "threshold_dbfs"

        private const val NOTIFICATION_CHANNEL_ID = "audio_monitor_channel"
        private const val NOTIFICATION_ID = 101
        private const val TAG = "AudioMonitorSvc"
    }

    @Volatile
    private var monitoringThread: Thread? = null

    @Volatile
    private var shouldRun: Boolean = false

    // Front-edge control
    @Volatile
    private var isPlaying: Boolean = false
    private var lastTriggerCompletedAtMs: Long = 0L
    private val cooldownAfterPlaybackMs: Long = 1000
    private var lastTriggerStartedAtMs: Long = 0L
    private val playbackWatchdogMs: Long = 10_000

    // Hysteresis: trigger at thresholdDbfs, reset at thresholdDbfs - hysteresisDb
    private var thresholdDbfs: Float = -30f
    private val hysteresisDb: Float = 3f

    // EMA smoothing
    private val emaAlpha: Float = 0.2f
    private var emaDbfs: Float? = null

    // Logging control (disable verbose logs in release)
    private var isDebugLogsEnabled: Boolean = false

    // Cached MediaPlayer
    private var cachedPlayer: MediaPlayer? = null

    // Bluetooth keep-alive functionality
    private var lastSoundPlayedAtMs: Long = 0L
    private var bluetoothKeepAliveTimer: Thread? = null
    private val bluetoothKeepAliveIntervalMs: Long = 60_000L // 1 minute
    private val bluetoothKeepAliveThresholdMs: Long = 60_000L // 1 minute of silence

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (isDebugLogsEnabled) Log.d(TAG, "onStartCommand: ACTION_START")
                startMonitoring()
            }

            ACTION_STOP -> {
                if (isDebugLogsEnabled) Log.d(TAG, "onStartCommand: ACTION_STOP")
                stopMonitoring()
            }

            ACTION_UPDATE_THRESHOLD -> {
                val newT = intent.getFloatExtra(EXTRA_THRESHOLD_DBFS, thresholdDbfs)
                if (isDebugLogsEnabled) Log.d(
                    TAG,
                    "onStartCommand: ACTION_UPDATE_THRESHOLD -> $newT dBFS"
                )
                thresholdDbfs = newT
                // Persist
                getSharedPreferences("settings", MODE_PRIVATE)
                    .edit { putFloat("threshold_dbfs", thresholdDbfs) }
            }

            ACTION_QUERY_STATE -> {
                if (isDebugLogsEnabled) Log.d(TAG, "onStartCommand: ACTION_QUERY_STATE")
                broadcastLevel(
                    emaDbfs ?: Float.NEGATIVE_INFINITY,
                    active = monitoringThread != null
                )
            }
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        isDebugLogsEnabled =
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        createNotificationChannel()
        val notification = buildNotification(active = false)
        startForeground(NOTIFICATION_ID, notification)
        if (isDebugLogsEnabled) Log.d(TAG, "Service created, foreground started")
    }

    override fun onDestroy() {
        stopMonitoring()
        super.onDestroy()
    }

    @SuppressLint("MissingPermission")
    private fun startMonitoring() {
        if (monitoringThread != null) {
            if (isDebugLogsEnabled) Log.d(TAG, "startMonitoring: already running")
            return
        }
        // Load saved threshold
        thresholdDbfs = getSharedPreferences("settings", MODE_PRIVATE)
            .getFloat("threshold_dbfs", -30f)
        if (isDebugLogsEnabled) Log.d(TAG, "startMonitoring with threshold $thresholdDbfs dBFS")
        shouldRun = true
        emaDbfs = -120f
        lastSoundPlayedAtMs = System.currentTimeMillis()
        val thread = Thread({ monitorLoop() }, "AudioMonitorThread")
        monitoringThread = thread
        thread.start()
        startBluetoothKeepAliveTimer()
        updateNotification(active = true)
        broadcastLevel(Float.NEGATIVE_INFINITY, active = true)
    }

    private fun stopMonitoring() {
        shouldRun = false
        monitoringThread?.interrupt()
        monitoringThread = null
        stopBluetoothKeepAliveTimer()
        updateNotification(active = false)
        broadcastLevel(Float.NEGATIVE_INFINITY, active = false)
        if (isDebugLogsEnabled) Log.d(TAG, "stopMonitoring: stopped")
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun monitorLoop() {
        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        val bufferSize = (minBuffer * 2).coerceAtLeast(2048)
        var audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            channelConfig,
            audioFormat,
            bufferSize
        )

        // Try to enable AEC to reduce self-trigger from own playback
        try {
            val sessionId = audioRecord.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                val aec = AcousticEchoCanceler.create(sessionId)
                aec?.enabled = true
                if (isDebugLogsEnabled) Log.d(TAG, "AEC enabled=${aec?.enabled == true}")
            } else {
                if (isDebugLogsEnabled) Log.d(TAG, "AEC not available")
            }
        } catch (t: Throwable) {
            if (isDebugLogsEnabled) Log.w(TAG, "AEC init failed", t)
        }

        val buffer = ShortArray(bufferSize / 2)
        var consecutiveReadErrors = 0

        try {
            audioRecord.startRecording()
        } catch (t: Throwable) {
            if (isDebugLogsEnabled) Log.e(TAG, "startRecording failed", t)
            stopMonitoring()
            return
        }

        var armed = true // front-edge arm

        val frameMs = 150 // ~6.7 fps
        val frameSamples = (sampleRate * frameMs) / 1000

        while (shouldRun) {
            try {
                val read = audioRecord.read(buffer, 0, frameSamples.coerceAtMost(buffer.size))
                if (read > 0) {
                    consecutiveReadErrors = 0
                    val db = computeDbfs(buffer, read)
                    val smoothed = smoothEma(db)
                    broadcastLevel(smoothed, active = true)
                    if (isDebugLogsEnabled) {
                        Log.d(
                            TAG,
                            "level dBFS raw=${String.format("%.1f", db)} ema=${
                                String.format(
                                    "%.1f",
                                    smoothed
                                )
                            } thr=${String.format("%.1f", thresholdDbfs)} playing=$isPlaying"
                        )
                    }

                    val now = System.currentTimeMillis()
                    val inCooldown = (now - lastTriggerCompletedAtMs) < cooldownAfterPlaybackMs
                    if (isPlaying && (now - lastTriggerStartedAtMs) > playbackWatchdogMs) {
                        if (isDebugLogsEnabled) Log.w(
                            TAG,
                            "watchdog: playback exceeded ${playbackWatchdogMs}ms, resetting isPlaying"
                        )
                        isPlaying = false
                        lastTriggerCompletedAtMs = now
                    }
                    if (armed && smoothed >= thresholdDbfs && !isPlaying && !inCooldown) {
                        armed = false
                        if (isDebugLogsEnabled) Log.d(
                            TAG,
                            "TRIGGER: smoothed=$smoothed >= threshold=$thresholdDbfs"
                        )
                        triggerPlayback()
                    }
                    if (!armed && smoothed <= (thresholdDbfs - hysteresisDb)) {
                        armed = true
                        if (isDebugLogsEnabled) {
                            Log.d(
                                TAG,
                                "Re-armed: smoothed=$smoothed <= ${thresholdDbfs - hysteresisDb}"
                            )
                        }
                    }
                } else if (read < 0) {
                    consecutiveReadErrors++
                    if (isDebugLogsEnabled) Log.w(
                        TAG,
                        "AudioRecord.read error=$read (count=$consecutiveReadErrors)"
                    )
                    if (consecutiveReadErrors >= 5) {
                        if (isDebugLogsEnabled) Log.w(
                            TAG,
                            "Recreating AudioRecord due to repeated read errors"
                        )
                        try {
                            audioRecord.stop()
                        } catch (_: Throwable) {
                        }
                        try {
                            audioRecord.release()
                        } catch (_: Throwable) {
                        }
                        // recreate and continue
                        audioRecord = AudioRecord(
                            MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            sampleRate,
                            channelConfig,
                            audioFormat,
                            bufferSize
                        )
                        try {
                            audioRecord.startRecording()
                            consecutiveReadErrors = 0
                            if (isDebugLogsEnabled) Log.w(
                                TAG,
                                "AudioRecord reinitialized successfully"
                            )
                        } catch (t: Throwable) {
                            if (isDebugLogsEnabled) Log.e(TAG, "AudioRecord reinit failed", t)
                            break
                        }
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                if (isDebugLogsEnabled) Log.w(TAG, "monitorLoop error", t)
            }
        }

        try {
            audioRecord.stop()
        } catch (_: Throwable) {
        }
        try {
            audioRecord.release()
        } catch (_: Throwable) {
        }
    }

    private fun smoothEma(value: Float): Float {
        val current = emaDbfs
        return if (current == null || current.isInfinite()) {
            (value).also { emaDbfs = it }
        } else {
            val next = (emaAlpha * value) + (1 - emaAlpha) * current
            emaDbfs = next
            next
        }
    }

    private fun computeDbfs(samples: ShortArray, length: Int): Float {
        var sumSquares = 0.0
        for (i in 0 until length) {
            val v = samples[i].toDouble() / Short.MAX_VALUE.toDouble()
            sumSquares += v * v
        }
        val rms = sqrt(sumSquares / length.coerceAtLeast(1))
        if (rms <= 1e-9) return -120f
        val db = 20.0 * log10(rms)
        return db.toFloat()
    }

    private fun triggerPlayback() {
        isPlaying = true
        lastSoundPlayedAtMs = System.currentTimeMillis()
        // Try MediaPlayer with bundled raw resource; fall back to Tone if missing
        this
        val soundOptions = intArrayOf(
            R.raw.small1,
            R.raw.small2,
            R.raw.small3,
            R.raw.small4,
            R.raw.small5,
            R.raw.small6,
            R.raw.small7,
            R.raw.small8
        )
        val chosen = try {
            soundOptions[Random.nextInt(soundOptions.size)]
        } catch (_: Throwable) {
            R.raw.small1
        }
        if (isDebugLogsEnabled) Log.d(TAG, "Chosen sound resId=$chosen")
        val player = ensurePlayer()
        if (player != null) {
            try {
                val afd = resources.openRawResourceFd(chosen)
                player.reset()
                player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                player.setOnCompletionListener {
                    isPlaying = false
                    lastTriggerCompletedAtMs = System.currentTimeMillis()
                    if (isDebugLogsEnabled) Log.d(TAG, "MediaPlayer completed")
                }
                if (isDebugLogsEnabled) Log.d(TAG, "MediaPlayer start")
                lastTriggerStartedAtMs = System.currentTimeMillis()
                player.prepare()
                player.start()
            } catch (t: Throwable) {
                if (isDebugLogsEnabled) Log.e(TAG, "MediaPlayer play failed, recreating", t)
                releasePlayer()
            }
        } else {
            // Fallback simple beep, duration ~500ms
            Thread {
                try {
                    val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
                    if (isDebugLogsEnabled) Log.d(TAG, "ToneGenerator start")
                    lastTriggerStartedAtMs = System.currentTimeMillis()
                    tg.startTone(ToneGenerator.TONE_PROP_BEEP, 500)
                    Thread.sleep(520)
                    tg.release()
                } catch (_: Throwable) {
                }
                isPlaying = false
                lastTriggerCompletedAtMs = System.currentTimeMillis()
                if (isDebugLogsEnabled) Log.d(TAG, "ToneGenerator completed")
            }.start()
        }
    }

    private fun broadcastLevel(dbfs: Float, active: Boolean) {
        val intent = Intent(ACTION_LEVEL_BROADCAST)
            .setPackage(packageName)
            .putExtra(EXTRA_DBFS, dbfs)
            .putExtra(EXTRA_ACTIVE, active)
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.app_name),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = getString(R.string.app_name)
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(active: Boolean): Notification {
        val pendingFlags = PendingIntent.FLAG_IMMUTABLE
        val launchIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, launchIntent, pendingFlags)

        val actionIntent = Intent(this, AudioMonitorService::class.java)
        actionIntent.action = if (active) ACTION_STOP else ACTION_START
        val actionPi = PendingIntent.getService(this, 1, actionIntent, pendingFlags)

        val actionText = if (active) getString(R.string.stop) else getString(R.string.start)

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(if (active) getString(R.string.monitoring_active) else getString(R.string.monitoring_inactive))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pi)
            .setOngoing(true)
            .addAction(0, actionText, actionPi)
            .build()
    }

    private fun updateNotification(active: Boolean) {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIFICATION_ID, buildNotification(active))
    }

    private fun ensurePlayer(): MediaPlayer? {
        if (cachedPlayer == null) {
            try {
                cachedPlayer = MediaPlayer()
            } catch (t: Throwable) {
                if (isDebugLogsEnabled) Log.e(TAG, "Failed to create MediaPlayer", t)
                cachedPlayer = null
            }
        }
        return cachedPlayer
    }

    private fun releasePlayer() {
        try {
            cachedPlayer?.reset()
            cachedPlayer?.release()
        } catch (_: Throwable) {
        }
        cachedPlayer = null
    }

    private fun startBluetoothKeepAliveTimer() {
        stopBluetoothKeepAliveTimer() // Stop any existing timer
        bluetoothKeepAliveTimer = Thread({
            while (shouldRun) {
                try {
                    Thread.sleep(bluetoothKeepAliveIntervalMs)
                    if (shouldRun) {
                        val now = System.currentTimeMillis()
                        val timeSinceLastSound = now - lastSoundPlayedAtMs

                        if (timeSinceLastSound >= bluetoothKeepAliveThresholdMs) {
                            if (isDebugLogsEnabled) {
                                Log.d(
                                    TAG,
                                    "Bluetooth keep-alive: playing sample.wav after ${timeSinceLastSound}ms of silence"
                                )
                            }
                            playBluetoothKeepAliveSound()
                        }
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    if (isDebugLogsEnabled) Log.w(TAG, "Bluetooth keep-alive timer error", t)
                }
            }
        }, "BluetoothKeepAliveThread")
        bluetoothKeepAliveTimer?.start()
    }

    private fun stopBluetoothKeepAliveTimer() {
        bluetoothKeepAliveTimer?.interrupt()
        bluetoothKeepAliveTimer = null
    }

    private fun playBluetoothKeepAliveSound() {
        // Play sample.wav in a separate thread to avoid blocking
        Thread {
            try {
                val player = MediaPlayer()
                val afd = resources.openRawResourceFd(R.raw.sample)
                player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                player.setOnCompletionListener {
                    player.release()
                    if (isDebugLogsEnabled) Log.d(TAG, "Bluetooth keep-alive sound completed")
                }
                player.setOnErrorListener { _, _, _ ->
                    player.release()
                    if (isDebugLogsEnabled) Log.w(TAG, "Bluetooth keep-alive sound error")
                    true
                }
                player.prepare()
                player.start()
                if (isDebugLogsEnabled) Log.d(TAG, "Bluetooth keep-alive sound started")
            } catch (t: Throwable) {
                if (isDebugLogsEnabled) Log.e(TAG, "Failed to play Bluetooth keep-alive sound", t)
            }
        }.start()
    }
}