package app.voxa.prototype

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Provider-agnostic speech playback contract (backed by Android TextToSpeech today,
 * ready for a future Kokoro or local neural TTS provider).
 */
interface SpeechPlayer {
    val isReady: Boolean
    fun setListener(listener: Listener?)
    fun speak(utteranceId: String, text: String): Boolean
    fun stop()
    fun shutdown()

    interface Listener {
        fun onReady()
        fun onStart(utteranceId: String)
        fun onDone(utteranceId: String)
        fun onError(utteranceId: String?, reason: String)
    }
}

/**
 * Extracts user-facing speakable text from a completed [ResponsePayload],
 * skipping partial chunks, raw JSON, and card metadata.
 */
object SpeechText {
    fun fromPayload(payload: ResponsePayload): String? {
        val summary = payload.spokenSummary.trim()
        if (summary.isNotEmpty() && !looksLikeRawJson(summary)) {
            return summary
        }
        val fallbackBody = when (payload) {
            is QuickAnswerPayload -> payload.answer
            is PlanPayload -> payload.steps.firstOrNull()?.label.orEmpty()
            is ComparisonPayload -> payload.reason
            is DraftPayload -> payload.text
            is FocusTimerPayload -> payload.title
            is ScreenGuidePayload -> payload.requiredAccess
            is ClarifyPayload -> payload.question
            is FallbackTextPayload -> payload.body
        }.trim()
        if (fallbackBody.isEmpty() || looksLikeRawJson(fallbackBody)) return null
        return firstCompleteSentence(fallbackBody)
    }

    internal fun firstCompleteSentence(text: String): String {
        val clean = text.trim()
        val match = Regex("""^(.+?[.!?])(?:\s|$)""").find(clean)
        return match?.groupValues?.get(1)?.trim() ?: clean
    }

    private fun looksLikeRawJson(text: String): Boolean {
        val t = text.trim()
        return t.startsWith("{") || t.startsWith("[")
    }
}

/**
 * Android built-in [TextToSpeech] implementation initialized once with applicationContext.
 * Logs lifecycle and failure codes without ever logging reply content.
 */
class AndroidTtsPlayer(appContext: Context) : SpeechPlayer, TextToSpeech.OnInitListener {
    companion object {
        private const val TAG = "VoxaTTS"
    }

    @Volatile
    override var isReady: Boolean = false
        private set

    @Volatile
    private var listener: SpeechPlayer.Listener? = null

    private val tts: TextToSpeech = TextToSpeech(appContext.applicationContext, this)

    override fun setListener(listener: SpeechPlayer.Listener?) {
        this.listener = listener
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            isReady = false
            Log.w(TAG, "TTS initialization failed: status=$status")
            listener?.onError(null, "init_failed:$status")
            return
        }
        val deviceLocale = Locale.getDefault()
        val chosen = when {
            isSupported(deviceLocale) -> deviceLocale
            isSupported(Locale.US) -> Locale.US
            isSupported(Locale.ENGLISH) -> Locale.ENGLISH
            else -> null
        }
        if (chosen == null) {
            isReady = false
            Log.w(TAG, "TTS has no supported locale for device or English")
            listener?.onError(null, "locale_unsupported")
            return
        }
        val langResult = tts.setLanguage(chosen)
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            isReady = false
            Log.w(TAG, "TTS setLanguage rejected locale: result=$langResult")
            listener?.onError(null, "language_rejected:$langResult")
            return
        }
        // Warm, natural conversational American cadence.
        tts.setPitch(0.98f)
        tts.setSpeechRate(0.95f)
        runCatching {
            val warmFemaleVoice = tts.voices?.firstOrNull { v ->
                v.locale.language == "en" && v.locale.country.equals("US", ignoreCase = true) &&
                    !v.isNetworkConnectionRequired &&
                    (v.name.contains("female", ignoreCase = true) ||
                        v.name.contains("sfg", ignoreCase = true) ||
                        v.name.contains("tpf", ignoreCase = true) ||
                        v.name.contains("iob", ignoreCase = true))
            }
            if (warmFemaleVoice != null) tts.voice = warmFemaleVoice
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId != null) listener?.onStart(utteranceId)
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null) listener?.onDone(utteranceId)
            }

            @Deprecated("Deprecated in API 21")
            override fun onError(utteranceId: String?) {
                listener?.onError(utteranceId, "tts_error")
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                listener?.onError(utteranceId, "tts_error:$errorCode")
            }
        })
        isReady = true
        Log.i(TAG, "TTS initialized successfully: locale=${chosen.toLanguageTag()}")
        listener?.onReady()
    }

    private fun isSupported(locale: Locale): Boolean =
        runCatching { tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE }.getOrDefault(false)

    override fun speak(utteranceId: String, text: String): Boolean {
        if (!isReady || text.isBlank()) return false
        val code = runCatching {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrElse {
            Log.w(TAG, "TTS speak threw exception for utteranceId=$utteranceId: ${it.javaClass.simpleName}")
            return false
        }
        if (code != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS speak failed: utteranceId=$utteranceId code=$code")
            return false
        }
        return true
    }

    override fun stop() {
        runCatching { tts.stop() }
    }

    override fun shutdown() {
        isReady = false
        listener = null
        runCatching {
            tts.stop()
            tts.shutdown()
        }
    }
}

/**
 * Local-backend WAV speech player calling POST /v1/tts (used automatically if device TTS fails,
 * e.g. when GoogleTTS native synthesis crashes on an emulator image).
 */
class BackendTtsPlayer(
    private val appContext: Context,
    private val configProvider: () -> BackendConfig
) : SpeechPlayer {
    companion object {
        private const val TAG = "VoxaBackendTTS"
        private const val MAX_WAV_BYTES = 2 * 1024 * 1024
    }

    override val isReady: Boolean get() = configProvider().enabled

    @Volatile
    private var listener: SpeechPlayer.Listener? = null

    @Volatile
    private var activeId: String? = null

    @Volatile
    private var mediaPlayer: MediaPlayer? = null

    private val executor = Executors.newSingleThreadExecutor()

    override fun setListener(listener: SpeechPlayer.Listener?) {
        this.listener = listener
    }

    override fun speak(utteranceId: String, text: String): Boolean {
        val cfg = configProvider()
        if (!cfg.enabled || text.isBlank()) return false
        val cleanUrl = VoxaBackendClient.validateBackendUrl(cfg.baseUrl) ?: return false
        activeId = utteranceId
        executor.execute {
            if (activeId != utteranceId) return@execute
            try {
                val body = JSONObject().put("text", text.take(500)).toString()
                val conn = (URL("$cleanUrl/v1/tts").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    if (cfg.apiToken.isNotBlank()) setRequestProperty("X-Voxa-Token", cfg.apiToken.trim())
                    instanceFollowRedirects = false
                    doOutput = true
                    connectTimeout = 2500
                    readTimeout = 8000
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    Log.w(TAG, "Backend TTS HTTP $code for utteranceId=$utteranceId")
                    if (activeId == utteranceId) listener?.onError(utteranceId, "backend_http_$code")
                    return@execute
                }
                val wav = conn.inputStream.use { input ->
                    val buf = ByteArray(8192)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (total < MAX_WAV_BYTES) {
                        val n = input.read(buf, 0, minOf(buf.size, MAX_WAV_BYTES - total))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    out.toByteArray()
                }
                conn.disconnect()
                if (activeId != utteranceId || wav.isEmpty()) return@execute

                val outFile = File(appContext.cacheDir, "voxa_tts_reply.wav")
                outFile.writeBytes(wav)
                if (activeId != utteranceId) return@execute

                stopPlayerOnly()
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(outFile.absolutePath)
                    setOnCompletionListener {
                        if (activeId == utteranceId) {
                            activeId = null
                            listener?.onDone(utteranceId)
                        }
                    }
                    setOnErrorListener { _, what, extra ->
                        if (activeId == utteranceId) {
                            activeId = null
                            listener?.onError(utteranceId, "mediaplayer_${what}_$extra")
                        }
                        true
                    }
                    prepare()
                    start()
                }
                mediaPlayer = mp
                Log.i(TAG, "Backend TTS playing: utteranceId=$utteranceId bytes=${wav.size}")
                listener?.onStart(utteranceId)
            } catch (e: Exception) {
                Log.w(TAG, "Backend TTS failed for utteranceId=$utteranceId: ${e.javaClass.simpleName}")
                if (activeId == utteranceId) listener?.onError(utteranceId, "backend_exception")
            }
        }
        return true
    }

    private fun stopPlayerOnly() {
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    override fun stop() {
        activeId = null
        stopPlayerOnly()
    }

    override fun shutdown() {
        stop()
        listener = null
        executor.shutdownNow()
    }
}

/**
 * Tries [primary] (on-device Android TextToSpeech) first; if it fails to start or errors
 * mid-utterance (e.g. GoogleTTS crash on emulator), seamlessly retries on [fallback].
 */
class FallbackSpeechPlayer(
    private val primary: SpeechPlayer,
    private val fallback: SpeechPlayer
) : SpeechPlayer {
    override val isReady: Boolean get() = primary.isReady || fallback.isReady

    @Volatile
    private var listener: SpeechPlayer.Listener? = null

    @Volatile
    private var lastAttempt: Pair<String, String>? = null

    @Volatile
    private var primaryFailedForCurrent = false

    init {
        primary.setListener(object : SpeechPlayer.Listener {
            override fun onReady() { listener?.onReady() }
            override fun onStart(utteranceId: String) { listener?.onStart(utteranceId) }
            override fun onDone(utteranceId: String) { listener?.onDone(utteranceId) }
            override fun onError(utteranceId: String?, reason: String) {
                val pending = lastAttempt
                if (utteranceId != null && pending != null && pending.first == utteranceId && !primaryFailedForCurrent && fallback.isReady) {
                    primaryFailedForCurrent = true
                    if (!fallback.speak(pending.first, pending.second)) {
                        listener?.onError(utteranceId, reason)
                    }
                } else {
                    listener?.onError(utteranceId, reason)
                }
            }
        })
        fallback.setListener(object : SpeechPlayer.Listener {
            override fun onReady() { listener?.onReady() }
            override fun onStart(utteranceId: String) { listener?.onStart(utteranceId) }
            override fun onDone(utteranceId: String) { listener?.onDone(utteranceId) }
            override fun onError(utteranceId: String?, reason: String) { listener?.onError(utteranceId, reason) }
        })
    }

    override fun setListener(listener: SpeechPlayer.Listener?) {
        this.listener = listener
    }

    override fun speak(utteranceId: String, text: String): Boolean {
        lastAttempt = utteranceId to text
        primaryFailedForCurrent = false
        fallback.stop()
        if (primary.isReady && primary.speak(utteranceId, text)) {
            return true
        }
        primaryFailedForCurrent = true
        return fallback.isReady && fallback.speak(utteranceId, text)
    }

    override fun stop() {
        lastAttempt = null
        primary.stop()
        fallback.stop()
    }

    override fun shutdown() {
        lastAttempt = null
        listener = null
        primary.shutdown()
        fallback.shutdown()
    }
}

/**
 * Coordinates spoken replies outside Compose rendering:
 * - Speaks once per stable replyId
 * - Uses unique utterance IDs + QUEUE_FLUSH so newer replies interrupt older ones
 * - Retains only the latest eligible reply while the engine initializes
 * - Clears pending audio and stops playback when the overlay closes
 * - Ignores stale utterance callbacks
 */
class SpeechPlaybackCoordinator(
    private val player: SpeechPlayer,
    initialSpokenReplyId: Long = 0L
) : SpeechPlayer.Listener {
    companion object {
        private const val TAG = "VoxaSpeechCoord"
        private fun logI(msg: String) { runCatching { Log.i(TAG, msg) } }
        private fun logW(msg: String) { runCatching { Log.w(TAG, msg) } }
    }

    private val seq = AtomicLong(0L)
    var lastRequestedReplyId: Long = initialSpokenReplyId
        private set
    private var activeUtteranceId: String? = null
    private var pendingReply: Pair<Long, String>? = null
    private var overlayOpen: Boolean = false

    init {
        player.setListener(this)
    }

    fun onStateChanged(state: AssistantUiState) {
        when (val phase = state.phase) {
            is AssistantPhase.Presenting -> {
                overlayOpen = true
                onCompletedReply(state.replyId, SpeechText.fromPayload(phase.payload))
            }
            is AssistantPhase.Fallback -> {
                overlayOpen = true
                onCompletedReply(state.replyId, SpeechText.fromPayload(phase.payload))
            }
            is AssistantPhase.Listening,
            is AssistantPhase.Thinking,
            is AssistantPhase.Speaking -> {
                overlayOpen = true
            }
            is AssistantPhase.Error -> {
                overlayOpen = true
                pendingReply = null
            }
            AssistantPhase.Idle -> {
                if (overlayOpen) onOverlayClosed()
            }
        }
    }

    fun onCompletedReply(replyId: Long, text: String?) {
        if (replyId <= 0L || replyId == lastRequestedReplyId) return
        val speakable = text?.trim()?.takeIf { it.isNotEmpty() } ?: return
        lastRequestedReplyId = replyId
        if (!player.isReady) {
            pendingReply = replyId to speakable
            return
        }
        dispatchSpeak(replyId, speakable)
    }

    fun onOverlayClosed() {
        overlayOpen = false
        pendingReply = null
        activeUtteranceId = null
        player.stop()
    }

    private fun dispatchSpeak(replyId: Long, text: String) {
        val utteranceId = "voxa_${replyId}_${seq.incrementAndGet()}"
        activeUtteranceId = utteranceId
        val started = player.speak(utteranceId, text)
        if (!started) {
            activeUtteranceId = null
            logW("Speech playback rejected: utteranceId=$utteranceId")
        } else {
            logI("Speech queued: replyId=$replyId utteranceId=$utteranceId")
        }
    }

    override fun onReady() {
        val pending = pendingReply ?: return
        pendingReply = null
        if (overlayOpen) {
            dispatchSpeak(pending.first, pending.second)
        }
    }

    override fun onStart(utteranceId: String) {
        if (utteranceId != activeUtteranceId) return
        logI("Speech started: utteranceId=$utteranceId")
    }

    override fun onDone(utteranceId: String) {
        if (utteranceId != activeUtteranceId) return
        activeUtteranceId = null
        logI("Speech completed: utteranceId=$utteranceId")
    }

    override fun onError(utteranceId: String?, reason: String) {
        if (utteranceId != null && utteranceId != activeUtteranceId) return
        activeUtteranceId = null
        logW("Speech error: utteranceId=$utteranceId reason=$reason")
    }

    fun shutdown() {
        pendingReply = null
        activeUtteranceId = null
        player.setListener(null)
        player.shutdown()
    }
}
