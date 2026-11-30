package app.voxa.prototype

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Explicit opt-in fallback foreground service for devices without system-managed "Hey Voxa".
 * - Never runs if [SystemHotword.status] is supported (system-managed path takes precedence).
 * - Uses idle audio strictly in memory via [LocalWakeDetector] (never saved, uploaded, or transcribed).
 * - Pauses during command capture and spoken playback; stops immediately on opt-out,
 *   notification Stop action, or permission revocation.
 */
class VoxaWakeService : Service() {
    companion object {
        private const val TAG = "VoxaWake"
        const val CHANNEL_ID = "voxa_wake_channel"
        const val NOTIF_ID = 18
        const val ACTION_STOP_WAKE = "app.voxa.prototype.ACTION_STOP_WAKE"
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_SAMPLES = 320 // 20ms

        @Volatile private var instance: VoxaWakeService? = null
        private val wakeSeq = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile private var foregroundMicBusy = false
        @Volatile private var playbackBusy = false
        @Volatile var lastBlockedReason: String? = null
            private set

        fun setForegroundMicBusy(context: Context, busy: Boolean, wakeEnabled: Boolean) {
            foregroundMicBusy = busy
            syncBusyState(context, wakeEnabled)
        }

        fun setPlaybackBusy(context: Context, busy: Boolean, wakeEnabled: Boolean) {
            playbackBusy = busy
            syncBusyState(context, wakeEnabled)
        }

        private fun syncBusyState(context: Context, wakeEnabled: Boolean) {
            val svc = instance
            if (foregroundMicBusy || playbackBusy) {
                svc?.pauseIdleListening()
            } else if (wakeEnabled && !SystemHotword.status(context).supported) {
                if (svc != null) svc.resumeIdleListening() else start(context)
            }
        }

        fun start(context: Context): Boolean {
            if (SystemHotword.status(context).supported) return false
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                lastBlockedReason = "Microphone permission not granted."
                return false
            }
            return runCatching {
                ContextCompat.startForegroundService(context, Intent(context, VoxaWakeService::class.java))
                lastBlockedReason = null
                true
            }.getOrElse { e ->
                lastBlockedReason = "Android blocked background microphone service (${e.javaClass.simpleName})."
                Log.w(TAG, "Failed to start wake service: ${e.javaClass.simpleName}")
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VoxaWakeService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val detector = LocalWakeDetector(SAMPLE_RATE, FRAME_SAMPLES)
    private var commandCapture: VoxaVoiceInput? = null
    @Volatile private var running = false
    @Volatile private var capturingCommand = false
    @Volatile private var listeningThreadActive = false
    private var audioThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        if (intent?.action == ACTION_STOP_WAKE) {
            optOutAndStop("Stopped from notification.")
            return START_NOT_STICKY
        }
        if (SystemHotword.status(this).supported) {
            // Never run app-side detector alongside system-managed detection.
            stopSelf()
            return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lastBlockedReason = "Microphone permission revoked."
            optOutAndStop(null)
            return START_NOT_STICKY
        }
        if (!startForegroundWakeNotification("Listening locally for “Hey Voxa”")) {
            optOutAndStop("Foreground microphone blocked by Android.")
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            Log.i(TAG, "Fallback local wake service started")
            if (!foregroundMicBusy && !playbackBusy) startLocalDetector()
        }
        return START_STICKY
    }

    private fun optOutAndStop(reason: String?) {
        if (reason != null) lastBlockedReason = reason
        getSharedPreferences("voxa_demo_preferences", MODE_PRIVATE)
            .edit()
            .putBoolean("wake_word_enabled", false)
            .apply()
        stopSelf()
    }

    internal fun pauseIdleListening() {
        listeningThreadActive = false
        audioThread = null
        detector.reset()
    }

    internal fun resumeIdleListening() {
        val sp = getSharedPreferences("voxa_demo_preferences", MODE_PRIVATE)
        val stillEnabled = sp.getBoolean("wake_word_enabled", false)
        val permOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!stillEnabled || !permOk) {
            optOutAndStop(if (!permOk) "Microphone permission revoked." else null)
            return
        }
        if (running && !capturingCommand && !foregroundMicBusy && !playbackBusy) {
            handler.postDelayed({ startLocalDetector() }, 250)
        }
    }

    private fun startForegroundWakeNotification(statusText: String): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Always listen for Hey Voxa", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = Intent(this, VoxaWakeService::class.java).apply { action = ACTION_STOP_WAKE }
        val stopPending = PendingIntent.getService(
            this,
            18,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_voxa_mark_v_mono)
            .setContentTitle("Voxa microphone active (fallback)")
            .setContentText(statusText)
            .addAction(Notification.Action.Builder(null, "Stop", stopPending).build())
            .setOngoing(true)
            .build()
        return runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        }.getOrElse { e ->
            Log.w(TAG, "startForeground failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun startLocalDetector() {
        if (!running || capturingCommand || foregroundMicBusy || playbackBusy || listeningThreadActive) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            optOutAndStop("Microphone permission revoked.")
            return
        }
        listeningThreadActive = true
        detector.reset()
        audioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_SAMPLES * 4)

            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            }.getOrNull()

            if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder?.release() }
                listeningThreadActive = false
                handler.post { optOutAndStop("Microphone unavailable or blocked by Android.") }
                return@Thread
            }

            val frame = ShortArray(FRAME_SAMPLES)
            var wakeHit = false
            try {
                recorder.startRecording()
                while (listeningThreadActive && running && !capturingCommand && !foregroundMicBusy && !playbackBusy) {
                    val read = recorder.read(frame, 0, frame.size)
                    if (read <= 0) continue
                    val hit = detector.processFrame(frame, read)
                    if (detector.frameCount % 50L == 0L) {
                        Log.i(TAG, "mic frames=${detector.frameCount} rms=${detector.lastRms.toInt()} peak=${detector.lastPeak} floor=${detector.noiseFloor.toInt()}")
                    }
                    if (hit) {
                        listeningThreadActive = false
                        wakeHit = true
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                listeningThreadActive = false
                if (wakeHit && running && !capturingCommand && !foregroundMicBusy && !playbackBusy) {
                    handler.postDelayed({ onLocalWakeDetected() }, 180)
                }
            }
        }, "VoxaLocalKws").apply { start() }
    }

    private fun onLocalWakeDetected() {
        if (capturingCommand || foregroundMicBusy || playbackBusy) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            resumeIdleListening()
            return
        }
        capturingCommand = true
        pauseIdleListening()
        val wakeId = wakeSeq.incrementAndGet()
        Log.i(TAG, "Wake event id=$wakeId rms=${detector.lastRms.toInt()} floor=${detector.noiseFloor.toInt()}; opening overlay")
        startForegroundWakeNotification("Ready — speak now")
        if (Settings.canDrawOverlays(this)) {
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, OverlayService::class.java)
                        .putExtra(OverlayService.EXTRA_WAKE_LISTENING, true)
                        .putExtra(OverlayService.EXTRA_WAKE_ID, wakeId)
                )
            }.onFailure { e ->
                Log.w(TAG, "OverlayService launch failed for wakeId=$wakeId: ${e.javaClass.simpleName}")
            }
        }
        commandCapture?.destroy()
        commandCapture = VoxaVoiceInput(
            context = this,
            onPartial = { },
            onResult = { spoken ->
                capturingCommand = false
                Log.i(TAG, "Wake command captured len=${spoken.length}")
                startForegroundWakeNotification("Listening locally for “Hey Voxa”")
                dispatchCommand(spoken)
                resumeIdleListening()
            },
            onError = { err ->
                capturingCommand = false
                Log.w(TAG, "Wake command failed: $err")
                startForegroundWakeNotification("Listening locally for “Hey Voxa”")
                if (Settings.canDrawOverlays(this)) {
                    stopService(Intent(this, OverlayService::class.java))
                }
                resumeIdleListening()
            },
            onListeningChanged = {},
            initialGapMs = WakeWordMatcher.INITIAL_START_GAP_MS,
            midPauseMs = WakeWordMatcher.MID_SENTENCE_PAUSE_MS
        ).also { it.start() }
    }

    private fun dispatchCommand(spoken: String) {
        val cmd = spoken.trim()
        if (cmd.isEmpty()) return
        if (Settings.canDrawOverlays(this)) {
            val intent = Intent(this, OverlayService::class.java).apply {
                if (AgentCommands.parse(cmd) != null) {
                    putExtra(OverlayService.EXTRA_COMMAND, cmd)
                } else {
                    putExtra(OverlayService.EXTRA_UTTERANCE, cmd)
                }
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_VOICE_UTTERANCE, cmd)
            }
            startActivity(intent)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        running = false
        capturingCommand = false
        pauseIdleListening()
        handler.removeCallbacksAndMessages(null)
        commandCapture?.destroy()
        commandCapture = null
        super.onDestroy()
    }
}
