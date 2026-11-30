package app.voxa.prototype

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class BackendConfig(
    val enabled: Boolean = true,
    val baseUrl: String = "http://10.0.2.2:8000",
    val model: String = "auto",
    val apiToken: String = ""
)

data class BackendHealth(
    val ok: Boolean,
    val models: List<String>,
    val summary: String
)

data class BackendAskResult(
    val provider: String,
    val modelUsed: String,
    val payload: ResponsePayload
)

/**
 * Lightweight HTTP client connecting Voxa to the FastAPI open-source model backend
 * (Ollama / vLLM / llama.cpp / ensemble / rule fallback). Zero external network libraries.
 */
object VoxaBackendClient {
    val MODEL_MODES = listOf("auto", "ensemble", "qwen2.5:7b-instruct", "llama3.1:8b", "mistral:7b-instruct", "gemma2:9b")
    private val LOCAL_HTTP_HOSTS = setOf("10.0.2.2", "127.0.0.1", "localhost")
    private const val MAX_RESPONSE_CHARS = 256 * 1024

    /**
     * Enforces HTTPS for remote backends; cleartext HTTP is permitted only for loopback/emulator hosts
     * matching network_security_config.xml. Rejects embedded userinfo credentials and non-HTTP schemes.
     */
    internal fun validateBackendUrl(raw: String): String? {
        val clean = raw.trim().trimEnd('/')
        if (clean.isEmpty()) return null
        val parsed = runCatching { java.net.URI(clean) }.getOrNull() ?: return null
        if (!parsed.userInfo.isNullOrEmpty()) return null
        val scheme = parsed.scheme?.lowercase() ?: return null
        val host = parsed.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return when (scheme) {
            "https" -> clean
            "http" -> if (host in LOCAL_HTTP_HOSTS) clean else null
            else -> null
        }
    }

    private fun readBounded(conn: HttpURLConnection, ok: Boolean): String {
        val stream = (if (ok) conn.inputStream else conn.errorStream) ?: return ""
        return stream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(4096)
            val sb = StringBuilder()
            while (sb.length < MAX_RESPONSE_CHARS) {
                val n = reader.read(buf, 0, minOf(buf.size, MAX_RESPONSE_CHARS - sb.length))
                if (n <= 0) break
                sb.append(buf, 0, n)
            }
            sb.toString()
        }
    }

    suspend fun checkHealth(baseUrl: String): BackendHealth = withContext(Dispatchers.IO) {
        if (baseUrl.trim().isEmpty()) return@withContext BackendHealth(false, emptyList(), "Enter a backend URL")
        val cleanUrl = validateBackendUrl(baseUrl)
            ?: return@withContext BackendHealth(false, emptyList(), "Blocked insecure URL (use https:// or local 10.0.2.2/localhost)")
        try {
            val conn = (URL("$cleanUrl/v1/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 1800
                readTimeout = 2000
            }
            val code = conn.responseCode
            val text = readBounded(conn, code in 200..299)
            conn.disconnect()
            if (code !in 200..299) {
                return@withContext BackendHealth(false, emptyList(), "HTTP $code from backend")
            }
            val json = JSONObject(text)
            val modelsObj = json.optJSONObject("models")
            val discovered = buildList {
                modelsObj?.optJSONArray("ollama")?.let { arr ->
                    for (i in 0 until arr.length()) add(arr.getString(i))
                }
                modelsObj?.optJSONArray("openai_compat")?.let { arr ->
                    for (i in 0 until arr.length()) add(arr.getString(i))
                }
            }
            val summary = if (discovered.isEmpty()) {
                "Connected · rule fallback active (no local Ollama/vLLM models detected)"
            } else {
                "Connected · ${discovered.size} open-source model(s): ${discovered.take(3).joinToString(", ")}"
            }
            BackendHealth(true, discovered, summary)
        } catch (e: Exception) {
            BackendHealth(false, emptyList(), "Offline (${e.javaClass.simpleName}) · using local mock fallback")
        }
    }

    suspend fun ask(
        config: BackendConfig,
        utterance: String,
        preferredKind: ResponseKind?,
        minutes: Int?,
        preferences: VoxaPreferences,
        userContext: PersonalizationContext? = null
    ): BackendAskResult? = withContext(Dispatchers.IO) {
        if (!config.enabled) return@withContext null
        val cleanUrl = validateBackendUrl(config.baseUrl) ?: return@withContext null
        try {
            val body = JSONObject().apply {
                put("utterance", utterance.take(1000))
                if (preferredKind != null) put("preferredKind", preferredKind.name)
                if (minutes != null) put("minutes", minutes)
                put("model", config.model)
                put("preferences", JSONObject().apply {
                    put("detailedAnswers", preferences.detailedAnswers)
                    put("focusMinutes", preferences.focusMinutes)
                    put("draftTone", preferences.draftTone.name)
                    put("personalizeFromApps", preferences.personalizeFromApps)
                })
                if (preferences.personalizeFromApps && userContext != null && userContext.isActive) {
                    put("userContext", JSONObject().apply {
                        put("connectedApps", JSONArray(userContext.connectedApps))
                        put("appCategories", JSONArray(userContext.appCategories))
                        userContext.preferredBrowser?.let { put("preferredBrowser", it) }
                        put("timeOfDay", userContext.timeOfDay)
                        put("recentKinds", JSONArray(userContext.recentKinds))
                    })
                }
            }
            val conn = (URL("$cleanUrl/v1/ask").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                if (config.apiToken.isNotBlank()) setRequestProperty("X-Voxa-Token", config.apiToken.trim())
                instanceFollowRedirects = false
                doOutput = true
                connectTimeout = 3000
                readTimeout = 25000
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = readBounded(conn, code in 200..299)
            conn.disconnect()
            if (code !in 200..299) return@withContext null

            val root = JSONObject(text)
            val provider = root.optString("provider", "backend")
            val modelUsed = root.optString("modelUsed", config.model)
            val payloadJson = root.getJSONObject("payload")
            val payload = parsePayload(payloadJson) ?: return@withContext null
            BackendAskResult(provider, modelUsed, payload)
        } catch (_: Exception) {
            null
        }
    }

    internal fun parsePayload(obj: JSONObject): ResponsePayload? {
        val kind = ResponseKind.entries.firstOrNull { it.name == obj.optString("kind") } ?: return null
        val title = obj.optString("title", kind.label)
        val spoken = obj.optString("spokenSummary", "")
        val metaJson = obj.optJSONObject("meta")
        val meta = ResponseMeta(
            confidence = Confidence.entries.firstOrNull { it.name == metaJson?.optString("confidence") } ?: Confidence.MEDIUM,
            risk = ActionRisk.entries.firstOrNull { it.name == metaJson?.optString("risk") } ?: ActionRisk.NONE,
            basis = metaJson?.optString("basis", "Open-source backend") ?: "Open-source backend"
        )

        return when (kind) {
            ResponseKind.QUICK_ANSWER -> QuickAnswerPayload(
                title = title,
                spokenSummary = spoken,
                meta = meta,
                answer = obj.optString("answer", spoken),
                detail = obj.optJSONArray("detail").toStringList(),
                example = obj.optString("example", ""),
                detailed = obj.optBoolean("detailed", false),
                showExample = obj.optBoolean("showExample", false)
            )
            ResponseKind.PLAN -> {
                val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
                val steps = buildList {
                    for (i in 0 until stepsArr.length()) {
                        val s = stepsArr.getJSONObject(i)
                        add(PlanStep(
                            id = s.optString("id", "step_$i"),
                            label = s.optString("label", ""),
                            checked = s.optBoolean("checked", false),
                            hint = if (s.isNull("hint")) null else s.optString("hint")
                        ))
                    }
                }
                PlanPayload(title, spoken, meta, steps, obj.optBoolean("shortened", false))
            }
            ResponseKind.COMPARISON -> {
                val optsArr = obj.optJSONArray("options") ?: JSONArray()
                val options = buildList {
                    for (i in 0 until optsArr.length()) {
                        val o = optsArr.getJSONObject(i)
                        val scoreObj = o.optJSONObject("score")
                        val scores = Priority.entries.associateWith { p -> scoreObj?.optInt(p.name, 5) ?: 5 }
                        add(CompareOption(
                            id = o.optString("id", "opt_$i"),
                            name = o.optString("name", "Option ${i + 1}"),
                            minutes = o.optInt("minutes", 15),
                            minutesNote = o.optString("minutesNote", ""),
                            cost = o.optString("cost", ""),
                            effort = o.optString("effort", ""),
                            score = scores
                        ))
                    }
                }
                val prio = Priority.entries.firstOrNull { it.name == obj.optString("priority") } ?: Priority.FASTEST
                ComparisonPayload(
                    title = title,
                    spokenSummary = spoken,
                    meta = meta,
                    options = options,
                    priority = prio,
                    recommendedId = obj.optString("recommendedId", options.firstOrNull()?.id.orEmpty()),
                    reason = obj.optString("reason", ""),
                    unknowns = obj.optString("unknowns", "")
                )
            }
            ResponseKind.DRAFT -> DraftPayload(
                title = title,
                spokenSummary = spoken,
                meta = meta,
                recipient = obj.optString("recipient", "Recipient"),
                channelNote = obj.optString("channelNote", "Unsent draft"),
                text = obj.optString("text", ""),
                tone = DraftTone.entries.firstOrNull { it.name == obj.optString("tone") } ?: DraftTone.WARM,
                edited = false,
                stage = DraftStage.EDITING
            )
            ResponseKind.FOCUS_TIMER -> {
                val mins = obj.optInt("totalMinutes", 20).coerceIn(1, 90)
                FocusTimerPayload(
                    title = title,
                    spokenSummary = spoken,
                    meta = meta,
                    totalSeconds = mins * 60,
                    remainingSeconds = mins * 60,
                    stage = FocusTimerStage.Ready,
                    endedEarly = false,
                    isBreak = false
                )
            }
            ResponseKind.SCREEN_GUIDE -> {
                val candArr = obj.optJSONArray("candidates") ?: JSONArray()
                val cands = buildList {
                    for (i in 0 until candArr.length()) {
                        val c = candArr.getJSONObject(i)
                        add(GuideTarget(
                            id = c.optString("id", "t_$i"),
                            label = c.optString("label", "Target"),
                            path = c.optString("path", ""),
                            anchorX = c.optDouble("anchorX", 0.5).toFloat().coerceIn(0f, 1f),
                            anchorY = c.optDouble("anchorY", 0.5).toFloat().coerceIn(0f, 1f)
                        ))
                    }
                }
                ScreenGuidePayload(
                    title = title,
                    spokenSummary = spoken,
                    meta = meta,
                    stage = GuideStage.NEEDS_CONTEXT,
                    requiredAccess = obj.optString("requiredAccess", "No screen access active"),
                    candidates = cands,
                    selected = null
                )
            }
            ResponseKind.CLARIFY -> {
                val optArr = obj.optJSONArray("options") ?: JSONArray()
                val opts = buildList {
                    for (i in 0 until optArr.length()) {
                        val o = optArr.getJSONObject(i)
                        val resolves = ResponseKind.entries.firstOrNull { it.name == o.optString("resolvesTo") } ?: ResponseKind.QUICK_ANSWER
                        add(ClarifyOption(
                            label = o.optString("label", "Option"),
                            detail = o.optString("detail", ""),
                            resolvesTo = resolves,
                            utterance = o.optString("utterance", resolves.sampleUtterance)
                        ))
                    }
                }
                ClarifyPayload(
                    title = title,
                    spokenSummary = spoken,
                    meta = meta,
                    originalRequest = obj.optString("originalRequest", ""),
                    question = obj.optString("question", "What would help most?"),
                    options = opts
                )
            }
        }
    }

    private fun JSONArray?.toStringList(): List<String> = buildList {
        if (this@toStringList != null) {
            for (i in 0 until length()) add(optString(i))
        }
    }
}
