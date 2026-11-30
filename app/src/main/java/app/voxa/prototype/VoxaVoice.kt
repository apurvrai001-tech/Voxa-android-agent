package app.voxa.prototype

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale

data class WakeDetection(
    val matched: Boolean,
    val inlineCommand: String = ""
)

/**
 * Pure wake-word matcher for "Hey Voxa" (and common ASR phonetic variants).
 */
object WakeWordMatcher {
    const val INITIAL_START_GAP_MS = 5_000L
    const val MID_SENTENCE_PAUSE_MS = 6_000L

    private val wakeRegex = Regex(
        """\b(?:hey|ok|okay|hi|a)\s+(?:voxa|boxa|voksa|vox\s*a)\b[,\s:;-]*(.*)$""",
        RegexOption.IGNORE_CASE
    )

    fun detect(transcript: String): WakeDetection {
        val clean = transcript.trim()
        if (clean.isEmpty()) return WakeDetection(false)
        val m = wakeRegex.find(clean) ?: return WakeDetection(false)
        val rest = m.groupValues[1].trim()
        return WakeDetection(matched = true, inlineCommand = rest)
    }
}

/**
 * On-device Android SpeechRecognizer wrapper with:
 * - 5-second initial response gap waiting for the user to start speaking
 * - 6-second mid-sentence pause tolerance (re-arms SpeechRecognizer if the OS cuts off early)
 */
class VoxaVoiceInput(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onResult: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onRms: (Float) -> Unit = {},
    private val initialGapMs: Long = WakeWordMatcher.INITIAL_START_GAP_MS,
    private val midPauseMs: Long = WakeWordMatcher.MID_SENTENCE_PAUSE_MS
) {
    private var recognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val accumulated = StringBuilder()
    private var activeSession = false
    private var hasSpoken = false
    private var latestPartial = ""

    private val timeoutRunnable = Runnable {
        if (!activeSession) return@Runnable
        val combined = listOf(accumulated.toString().trim(), latestPartial.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .trim()
        stopInternal()
        if (combined.isNotEmpty()) {
            onResult(combined)
        } else {
            onError("No speech heard within ${initialGapMs / 1000}s.")
        }
    }

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun start() {
        if (!isAvailable()) {
            onError("No speech recognition service is available on this device.")
            return
        }
        stopInternal()
        accumulated.clear()
        latestPartial = ""
        hasSpoken = false
        activeSession = true
        onListeningChanged(true)
        // Give recognizer up to 8s to become ready; full 5s start-gap timer begins in onReadyForSpeech.
        scheduleSilenceTimeout(initialGapMs + 3_000L)
        startRecognizerPass()
    }

    private fun scheduleSilenceTimeout(delayMs: Long) {
        mainHandler.removeCallbacks(timeoutRunnable)
        mainHandler.postDelayed(timeoutRunnable, delayMs)
    }

    private fun startRecognizerPass() {
        if (!activeSession) return
        runCatching { recognizer?.destroy() }
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!activeSession) return
                onListeningChanged(true)
                if (!hasSpoken) scheduleSilenceTimeout(initialGapMs)
            }

            override fun onBeginningOfSpeech() {
                hasSpoken = true
                scheduleSilenceTimeout(midPauseMs)
            }

            override fun onRmsChanged(rmsdB: Float) = onRms(rmsdB)
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (!activeSession) return
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    hasSpoken = true
                    latestPartial = text
                    scheduleSilenceTimeout(midPauseMs)
                    val combined = listOf(accumulated.toString().trim(), latestPartial)
                        .filter { it.isNotEmpty() }
                        .joinToString(" ")
                    onPartial(combined)
                }
            }

            override fun onResults(results: Bundle?) {
                if (!activeSession) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    hasSpoken = true
                    if (accumulated.isNotEmpty()) accumulated.append(' ')
                    accumulated.append(text)
                    latestPartial = ""
                    onPartial(accumulated.toString())
                    // Wait 6 seconds of mid-sentence silence before finalizing.
                    scheduleSilenceTimeout(midPauseMs)
                    startRecognizerPass()
                } else if (hasSpoken && accumulated.isNotEmpty()) {
                    scheduleSilenceTimeout(midPauseMs)
                    startRecognizerPass()
                } else {
                    // Still within initial 5s window; keep listening.
                    startRecognizerPass()
                }
            }

            override fun onError(error: Int) {
                if (!activeSession) return
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                    error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_NETWORK ||
                    error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                ) {
                    stopInternal()
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
                        SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error."
                        else -> "Speech service network error."
                    }
                    onError(msg)
                    return
                }
                // For NO_MATCH / SPEECH_TIMEOUT / CLIENT, keep honoring the 5s start or 6s mid-sentence window.
                if (hasSpoken && latestPartial.isNotEmpty()) {
                    if (accumulated.isNotEmpty()) accumulated.append(' ')
                    accumulated.append(latestPartial)
                    latestPartial = ""
                }
                mainHandler.postDelayed({ if (activeSession) startRecognizerPass() }, 120)
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, initialGapMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, midPauseMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, midPauseMs)
        }
        sr.startListening(intent)
    }

    fun stop() {
        val combined = listOf(accumulated.toString().trim(), latestPartial.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .trim()
        stopInternal()
        if (combined.isNotEmpty()) onResult(combined)
    }

    private fun stopInternal() {
        activeSession = false
        mainHandler.removeCallbacks(timeoutRunnable)
        runCatching { recognizer?.stopListening() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        onListeningChanged(false)
    }

    fun destroy() = stopInternal()
}

/**
 * Lightweight TextToSpeech helper for reading Voxa's spokenSummary aloud after voice queries.
 */
class VoxaSpeaker(context: Context) : TextToSpeech.OnInitListener {
    private var ready = false
    private val tts = TextToSpeech(context.applicationContext, this)

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.getDefault()
            ready = true
        }
    }

    fun speak(text: String) {
        if (!ready || text.isBlank()) return
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "voxa_reply")
    }

    fun stop() {
        runCatching { tts.stop() }
    }

    fun shutdown() {
        runCatching {
            tts.stop()
            tts.shutdown()
        }
        ready = false
    }
}
