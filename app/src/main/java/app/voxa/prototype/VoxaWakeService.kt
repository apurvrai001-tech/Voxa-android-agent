package app.voxa.prototype

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.sqrt

/**
 * Background foreground service that stays idle on a silent AudioRecord VAD gate
 * (no constant SpeechRecognizer on/off lag), opening SpeechRecognizer only when speech
 * is detected to match "Hey Voxa", then handing off to [VoxaVoiceInput] (5s gap / 6s pause).
 */
class VoxaWakeService : Service() {
    companion object {
        private const val TAG = "VoxaWake"
        const val CHANNEL_ID = "voxa_wake_channel"
        const val NOTIF_ID = 18
        private const val SAMPLE_RATE = 16_000
        private const val VAD_RMS_THRESHOLD = 250.0
        private const val VAD_CONSECUTIVE_FRAMES = 2

        @Volatile
        private var instance: VoxaWakeService? = null

        @Volatile
        private var foregroundBusy: Boolean = false

        fun setForegroundMicBusy(context: Context, busy: Boolean, wakeEnabled: Boolean) {
            foregroundBusy = busy
            val svc = instance
            if (busy) {
                svc?.pausePassiveWake()
            } else if (wakeEnabled) {
                if (svc != null) svc.resumePassiveWake() else start(context)
            }
        }

        fun start(context: Context) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            if (!SpeechRecognizer.isRecognitionAvailable(context)) return
            ContextCompat.startForegroundService(context, Intent(context, VoxaWakeService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VoxaWakeService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeRecognizer: SpeechRecognizer? = null
    private var commandCapture: VoxaVoiceInput? = null
    @Volatile private var running = false
    @Volatile private var capturingCommand = false
    @Volatile private var vadRunning = false
    private var vadThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundWakeNotification("Ready · say “Hey Voxa”")
        if (!running) {
            running = true
            Log.i(TAG, "Wake service started")
            if (!foregroundBusy) runSingleWakeRecognitionPass()
        }
        return START_STICKY
    }

    internal fun pausePassiveWake() {
        stopVadMonitor()
        handler.removeCallbacksAndMessages(null)
        runCatching { wakeRecognizer?.destroy() }
        wakeRecognizer = null
    }

    internal fun resumePassiveWake() {
        if (running && !capturingCommand && !foregroundBusy) {
            handler.postDelayed({ runSingleWakeRecognitionPass() }, 300)
        }
    }

    private fun startForegroundWakeNotification(statusText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Voxa hands-free wake", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_voxa_mark_v_mono)
            .setContentTitle("Voxa hands-free is ready")
            .setContentText(statusText)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startSilentVadMonitor() {
        if (!running || capturingCommand || foregroundBusy || vadRunning) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return

        vadRunning = true
        vadThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(SAMPLE_RATE / 5 * 2)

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
                vadRunning = false
                return@Thread
            }

            val frame = ShortArray(SAMPLE_RATE / 10) // 100ms frames
            var hotFrames = 0
            try {
                recorder.startRecording()
                while (vadRunning && running && !capturingCommand && !foregroundBusy) {
                    val read = recorder.read(frame, 0, frame.size)
                    if (read <= 0) continue
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = frame[i].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read)
                    if (rms >= VAD_RMS_THRESHOLD) {
                        hotFrames++
                        if (hotFrames >= VAD_CONSECUTIVE_FRAMES) {
                            vadRunning = false
                            Log.i(TAG, "VAD speech detected (rms=${rms.toInt()}); checking wake word")
                            handler.post { runSingleWakeRecognitionPass() }
                            break
                        }
                    } else {
                        hotFrames = 0
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                vadRunning = false
            }
        }, "VoxaVadMonitor").apply { start() }
    }

    private fun stopVadMonitor() {
        vadRunning = false
        vadThread = null
    }

    private fun runSingleWakeRecognitionPass() {
        if (!running || capturingCommand || foregroundBusy) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            stopSelf()
            return
        }
        runCatching { wakeRecognizer?.destroy() }
        val sr = SpeechRecognizer.createSpeechRecognizer(this)
        wakeRecognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                val hit = WakeWordMatcher.detect(text)
                if (hit.matched && hit.inlineCommand.isEmpty()) {
                    onWakeTriggered("")
                }
            }

            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                val hit = WakeWordMatcher.detect(text)
                if (hit.matched) {
                    onWakeTriggered(hit.inlineCommand)
                } else {
                    returnToVad()
                }
            }

            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    stopSelf()
                    return
                }
                returnToVad()
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        sr.startListening(intent)
    }

    private fun returnToVad() {
        runCatching { wakeRecognizer?.destroy() }
        wakeRecognizer = null
        if (running && !capturingCommand && !foregroundBusy) {
            // Calm 1.2s cooldown avoids rapid mic-on/off thrashing while keeping "Hey Voxa" responsive.
            handler.postDelayed({ runSingleWakeRecognitionPass() }, 1200)
        }
    }

    private fun onWakeTriggered(inlineCommand: String) {
        if (capturingCommand) return
        capturingCommand = true
        Log.i(TAG, "Wake word matched (inline=${inlineCommand.isNotBlank()})")
        stopVadMonitor()
        runCatching { wakeRecognizer?.destroy() }
        wakeRecognizer = null

        if (inlineCommand.isNotBlank()) {
            dispatchCommand(inlineCommand)
            capturingCommand = false
            handler.postDelayed({ runSingleWakeRecognitionPass() }, 1200)
            return
        }

        startForegroundWakeNotification("Ready — speak now (5s gap · 6s pause)")
        commandCapture?.destroy()
        commandCapture = VoxaVoiceInput(
            context = this,
            onPartial = { partial -> startForegroundWakeNotification("Heard: “$partial”") },
            onResult = { spoken ->
                capturingCommand = false
                startForegroundWakeNotification("Ready · say “Hey Voxa”")
                dispatchCommand(spoken)
                handler.postDelayed({ runSingleWakeRecognitionPass() }, 1200)
            },
            onError = {
                capturingCommand = false
                startForegroundWakeNotification("Ready · say “Hey Voxa”")
                handler.postDelayed({ runSingleWakeRecognitionPass() }, 1200)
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
        stopVadMonitor()
        handler.removeCallbacksAndMessages(null)
        runCatching { wakeRecognizer?.destroy() }
        wakeRecognizer = null
        commandCapture?.destroy()
        commandCapture = null
        super.onDestroy()
    }
}
