package app.voxa.prototype

/**
 * One on-device action Voxa can take for the user. Every step is shown and approved one at a
 * time before it runs (see [AgentRunner]).
 */
sealed interface AgentStep {
    val describe: String
    data class OpenApp(val name: String) : AgentStep { override val describe get() = "Open $name" }
    data class OpenUrl(val url: String) : AgentStep { override val describe get() = "Open $url in your browser" }
    data class WebSearch(val query: String) : AgentStep { override val describe get() = "Search the web for “$query”" }
    data class Tap(val label: String) : AgentStep { override val describe get() = "Tap “$label”" }
    data class Type(val text: String) : AgentStep { override val describe get() = "Type “$text” into the focused field" }
    data class Scroll(val down: Boolean) : AgentStep { override val describe get() = if (down) "Scroll down" else "Scroll up" }
    data object Back : AgentStep { override val describe get() = "Go back" }
    data object Home : AgentStep { override val describe get() = "Go to the home screen" }
    data class SendSms(val to: String, val body: String) : AgentStep { override val describe get() = "Text $to: “$body”" }
    data class ComposeEmail(val to: String, val subject: String, val body: String) : AgentStep { override val describe get() = "Write an email to $to${if (subject.isNotBlank()) " about “$subject”" else ""}" }
    data class OpenWhatsApp(val to: String, val body: String) : AgentStep { override val describe get() = "Open WhatsApp to $to with “$body”" }
    data class Call(val to: String) : AgentStep { override val describe get() = "Call $to" }
    data class SetAlarm(val hour: Int, val minute: Int) : AgentStep { override val describe get() = "Set an alarm for %d:%02d".format(hour, minute) }
    data class SetTimer(val seconds: Int) : AgentStep { override val describe get() = "Set a ${seconds / 60} min timer in Clock" }
}

/** Steps that read or touch another app's screen, so need Voxa screen control. */
val AgentStep.needsControl get() = this is AgentStep.Tap || this is AgentStep.Type || this is AgentStep.Scroll || this is AgentStep.Back || this is AgentStep.Home

/** Android runtime permissions a step needs (contacts only when the recipient is a name). */
fun AgentStep.permissions(): List<String> {
    fun byName(to: String) = !to.any { it.isDigit() } && !to.contains('@')
    return when (this) {
        is AgentStep.SendSms -> listOf(android.Manifest.permission.SEND_SMS) + if (byName(to)) listOf(android.Manifest.permission.READ_CONTACTS) else emptyList()
        is AgentStep.Call -> listOf(android.Manifest.permission.CALL_PHONE) + if (byName(to)) listOf(android.Manifest.permission.READ_CONTACTS) else emptyList()
        is AgentStep.ComposeEmail, is AgentStep.OpenWhatsApp -> if (byName((this as? AgentStep.ComposeEmail)?.to ?: (this as AgentStep.OpenWhatsApp).to)) listOf(android.Manifest.permission.READ_CONTACTS) else emptyList()
        else -> emptyList()
    }
}

/**
 * Turns a typed command into steps. Returns null unless *every* clause is understood, so
 * ordinary requests keep going to [IntentRouter].
 * shortcut: fixed English verbs, and "and" always splits clauses (so "type Tom and Jerry" is rejected); replace with a planner model that emits the same [AgentStep]s.
 */
object AgentCommands {
    private val splitter = Regex("\\s*(?:,\\s*)?(?:\\band then\\b|\\bthen\\b|\\band\\b|;)\\s*", RegexOption.IGNORE_CASE)
    private val urlLike = Regex("^(https?://)?[\\w-]+(\\.[\\w-]+)+(/\\S*)?$", RegexOption.IGNORE_CASE)
    private val quotes = "\"'“”‘’"

    /** Words that can send, buy, remove or publish something; such taps get a stronger warning. */
    private val sensitiveWords = listOf("pay", "buy", "purchase", "order", "checkout", "send", "delete", "remove", "transfer", "post", "publish", "submit", "confirm", "uninstall", "sign out", "log out", "erase", "reset", "format", "allow", "grant", "authorize")
    fun isSensitive(label: String) = label.lowercase().let { l -> sensitiveWords.any { Regex("\\b$it\\b").containsMatchIn(l) } }

    /** Rejects USSD/MMI codes (*, #) and non-dialable characters before ACTION_CALL. */
    fun sanitizeDialNumber(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.contains('*') || trimmed.contains('#')) return null
        val cleaned = buildString {
            trimmed.forEachIndexed { idx, ch ->
                if (ch.isDigit() || (ch == '+' && idx == 0)) append(ch)
            }
        }
        return cleaned.takeIf { it.count(Char::isDigit) in 3..15 }
    }

    private val body = "(?:saying|that says|that|:)\\s+(.+)"
    private val sms = Regex("^(?:text|sms|message|send a text to|send a message to|send an sms to)\\s+(.+?)\\s+$body$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val email = Regex("^(?:email|mail|send an email to|send email to)\\s+(.+?)(?:\\s+about\\s+(.+?))?\\s+$body$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val whatsapp = Regex("^(?:whatsapp|send a whatsapp to|whatsapp message)\\s+(.+?)\\s+$body$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val call = Regex("^(?:call|phone|ring|dial)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val alarm = Regex("^(?:set an alarm|set alarm|wake me up|alarm)\\s+(?:for|at)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?$", RegexOption.IGNORE_CASE)
    private val timer = Regex("^(?:set a|set|start a)\\s+(?:timer\\s+for\\s+)?(\\d{1,3})\\s*(?:-\\s*)?(?:m|min|mins|minute|minutes)(?:\\s+timer)?$", RegexOption.IGNORE_CASE)

    /** Sending takes the whole rest of the command as the message, so "and" inside it is kept. */
    private fun send(t: String): List<AgentStep>? {
        sms.find(t)?.let { return listOf(AgentStep.SendSms(arg(it.groupValues[1]), arg(it.groupValues[2]).take(500))) }
        email.find(t)?.let { return listOf(AgentStep.ComposeEmail(arg(it.groupValues[1]), arg(it.groupValues[2]).take(120), arg(it.groupValues[3]).take(500)), AgentStep.Tap("Send")) }
        whatsapp.find(t)?.let { return listOf(AgentStep.OpenWhatsApp(arg(it.groupValues[1]), arg(it.groupValues[2]).take(500)), AgentStep.Tap("Send")) }
        return null
    }

    fun parse(raw: String): List<AgentStep>? {
        send(raw.trim().trimEnd('.'))?.let { return it }
        val clauses = raw.trim().trimEnd('.', '!').split(splitter).map { it.trim() }.filter { it.isNotEmpty() }
        if (clauses.isEmpty()) return null
        val steps = clauses.map { clause(it) ?: return null }
        return steps.takeIf { it.size <= 8 }
    }

    private fun arg(s: String) = s.trim().trim { it in quotes }.trim()

    private val conversationalPrefix = Regex("^(?:please|can you|could you|would you|hey voxa|ok voxa|voxa)\\s+", RegexOption.IGNORE_CASE)
    private val googleSearchNatural = Regex("""(?:^|\b)(?:google\s+search|search\s+(?:on\s+)?google|search\s+the\s+web|look\s+up|google)(?:\s+for\s+me)?(?:\s+to\s+find|\s+for|\s+about)?\s+(.+)$""", RegexOption.IGNORE_CASE)

    private fun clause(c: String): AgentStep? {
        val trimmed = c.trim().replace(conversationalPrefix, "").trim()
        val l = trimmed.lowercase()
        fun after(vararg verbs: String): String? = verbs.firstNotNullOfOrNull { v -> if (l.startsWith("$v ")) arg(trimmed.substring(v.length)) else null }?.takeIf { it.isNotEmpty() }
        alarm.find(trimmed)?.let { m ->
            var h = m.groupValues[1].toInt(); val min = m.groupValues[2].toIntOrNull() ?: 0
            when (m.groupValues[3].lowercase()) { "pm" -> if (h < 12) h += 12; "am" -> if (h == 12) h = 0 }
            return if (h in 0..23 && min in 0..59) AgentStep.SetAlarm(h, min) else null
        }
        timer.find(trimmed)?.let { m -> return m.groupValues[1].toInt().takeIf { it in 1..600 }?.let { AgentStep.SetTimer(it * 60) } }
        call.find(trimmed)?.let { m -> return AgentStep.Call(arg(m.groupValues[1])) }
        googleSearchNatural.find(trimmed)?.let { m ->
            val query = arg(m.groupValues[1])
            if (query.isNotEmpty()) return AgentStep.WebSearch(query)
        }
        return when {
            l in setOf("back", "go back", "press back") -> AgentStep.Back
            l in setOf("go home", "home", "go to home screen", "go to the home screen") -> AgentStep.Home
            l in setOf("scroll down", "scroll", "page down", "swipe down") -> AgentStep.Scroll(down = true)
            l in setOf("scroll up", "page up", "swipe up") -> AgentStep.Scroll(down = false)
            after("search the web for", "search for", "search", "google", "look up") != null ->
                AgentStep.WebSearch(after("search the web for", "search for", "search", "google", "look up")!!)
            after("tap on", "tap", "click on", "click", "press", "select", "switch to", "choose", "hit") != null -> {
                val rawTarget = after("tap on", "tap", "click on", "click", "press", "select", "switch to", "choose", "hit")!!
                val clean = rawTarget.removePrefix("the ").removeSuffix(" tab").removeSuffix(" button").trim()
                AgentStep.Tap(clean)
            }
            after("type", "enter", "write in") != null -> AgentStep.Type(after("type", "enter", "write in")!!.take(500))
            after("open", "launch", "go to", "visit") != null -> {
                val target = after("open", "launch", "go to", "visit")!!.removeSuffix(" app").removePrefix("the ").trim()
                val hasScheme = target.contains("://") || Regex("^(javascript|data|file|intent|content|vbscript):", RegexOption.IGNORE_CASE).containsMatchIn(target)
                when {
                    urlLike.matches(target) -> AgentStep.OpenUrl(if (target.startsWith("http", true)) target else "https://$target")
                    hasScheme -> null
                    else -> AgentStep.OpenApp(target)
                }
            }
            else -> null
        }
    }
}
