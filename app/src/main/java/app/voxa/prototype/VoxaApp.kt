package app.voxa.prototype

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.util.Calendar

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_VOICE_UTTERANCE = "voice_utterance"
        const val EXTRA_WAKE_LISTENING = "wake_listening"
        private const val STATE_LAST_SPOKEN_REPLY_ID = "last_spoken_reply_id"
    }

    private val overlayAllowed = mutableStateOf(false)
    private val controlOn = mutableStateOf(false)
    private val pendingVoiceUtterance = mutableStateOf<String?>(null)
    private val activityScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate
    )
    private lateinit var engine: MockAssistantEngine
    private lateinit var speechCoordinator: SpeechPlaybackCoordinator

    override fun onCreate(savedInstanceState: Bundle?) {
        // The page is white, so system bar icons are dark.
        enableEdgeToEdge(SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT), SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        val sp = getSharedPreferences("voxa_demo_preferences", Context.MODE_PRIVATE)
        val prefsStore = VoxaPrefsStore(sp)
        val prefs = prefsStore.load()
        val userCtx = VoxaPersonalization.fromDevice(this, ConnectionsStore(sp), prefs, prefsStore.lastKind)
        val lastSpokenId = savedInstanceState?.getLong(STATE_LAST_SPOKEN_REPLY_ID, 0L) ?: 0L
        val speechPlayer = FallbackSpeechPlayer(
            KokoroTtsPlayer(applicationContext) { prefsStore.loadBackend() },
            AndroidTtsPlayer(applicationContext)
        )
        speechCoordinator = SpeechPlaybackCoordinator(speechPlayer, lastSpokenId) { playing ->
            VoxaWakeService.setPlaybackBusy(applicationContext, playing, prefsStore.load().wakeWordEnabled)
        }
        engine = MockAssistantEngine(activityScope, prefs, prefsStore.loadBackend(), userCtx)
        activityScope.launch {
            engine.state.collect { speechCoordinator.onStateChanged(it) }
        }
        pendingVoiceUtterance.value = intent?.getStringExtra(EXTRA_VOICE_UTTERANCE)
        setContent {
            VoxaTheme {
                VoxaApp(
                    engine,
                    overlayAllowed.value,
                    controlOn.value,
                    pendingVoiceUtterance.value,
                    { pendingVoiceUtterance.value = null },
                    { line -> speechCoordinator.onCompletedReply(System.currentTimeMillis(), line) },
                    ::openOverlaySettings,
                    ::openControlSettings,
                    ::launchOverlay,
                    ::launchTask
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::speechCoordinator.isInitialized) {
            outState.putLong(STATE_LAST_SPOKEN_REPLY_ID, speechCoordinator.lastRequestedReplyId)
        }
    }

    override fun onDestroy() {
        if (::speechCoordinator.isInitialized) speechCoordinator.shutdown()
        activityScope.cancel()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_VOICE_UTTERANCE)?.let { pendingVoiceUtterance.value = it }
    }

    override fun onResume() {
        super.onResume()
        overlayAllowed.value = Settings.canDrawOverlays(this)
        controlOn.value = VoxaControlService.isEnabled(this)
    }

    private fun openControlSettings() = startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

    /** Hands a typed command to the overlay, which runs it step by step over the user's apps. */
    private fun launchTask(command: String) {
        if (!Settings.canDrawOverlays(this)) return
        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java).putExtra(OverlayService.EXTRA_COMMAND, command))
        moveTaskToBack(true)
    }

    private fun openOverlaySettings() {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    private fun launchOverlay(kind: ResponseKind) {
        if (!Settings.canDrawOverlays(this)) return
        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java).putExtra(OverlayService.EXTRA_KIND, kind.name))
        startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** Local preference store. Keys predating the redesign are read so returning data is kept. */
class VoxaPrefsStore(private val sp: SharedPreferences) {
    fun load() = VoxaPreferences(
        detailedAnswers = sp.getString("answer_style", "DEFAULT") == "DETAILED",
        focusMinutes = sp.getInt("focus_minutes", 20),
        draftTone = DraftTone.entries.firstOrNull { it.name == sp.getString("draft_tone", null) } ?: DraftTone.WARM,
        personalizeFromApps = sp.getBoolean("personalize_from_apps", true),
        wakeWordEnabled = sp.getBoolean("wake_word_enabled", false)
    )
    fun save(p: VoxaPreferences) = sp.edit()
        .putString("answer_style", if (p.detailedAnswers) "DETAILED" else "CONCISE")
        .putInt("focus_minutes", p.focusMinutes)
        .putString("draft_tone", p.draftTone.name)
        .putBoolean("personalize_from_apps", p.personalizeFromApps)
        .putBoolean("wake_word_enabled", p.wakeWordEnabled).apply()
    val onboarded get() = sp.getBoolean("onboarded", sp.getBoolean("tried_sample", false))
    fun setOnboarded(v: Boolean) = sp.edit().putBoolean("onboarded", v).apply()
    val askedStyle get() = sp.getBoolean("asked_style", sp.contains("answer_style"))
    fun setAskedStyle() = sp.edit().putBoolean("asked_style", true).apply()
    val lastKind: ResponseKind? get() = when (val v = sp.getString("last_sample", null)) {
        null -> null
        "MORNING_PLAN" -> ResponseKind.PLAN
        "SCREEN_CUE" -> ResponseKind.SCREEN_GUIDE
        else -> ResponseKind.entries.firstOrNull { it.name == v }
    }
    val lastRequest get() = sp.getString("last_request", null)
    fun recordAsk(kind: ResponseKind, utterance: String) =
        sp.edit().putBoolean("tried_sample", true).putString("last_sample", kind.name).putString("last_request", utterance).apply()
    fun storedSummary(): List<String> = buildList {
        if (sp.contains("answer_style")) add("Answer length: ${if (sp.getString("answer_style", "") == "DETAILED") "more detail" else "brief"}")
        if (sp.contains("focus_minutes")) add("Default focus length: ${sp.getInt("focus_minutes", 20)} min")
        if (sp.contains("draft_tone")) add("Draft tone: ${load().draftTone.label}")
        lastRequest?.let { add("Last request: “$it”") } ?: lastKind?.let { add("Last sample: ${it.label}") }
    }
    fun loadBackend() = BackendConfig(
        enabled = sp.getBoolean("backend_enabled", true),
        baseUrl = sp.getString("backend_url", "http://10.0.2.2:8000") ?: "http://10.0.2.2:8000",
        model = sp.getString("backend_model", "auto") ?: "auto"
    )
    fun saveBackend(b: BackendConfig) = sp.edit()
        .putBoolean("backend_enabled", b.enabled)
        .putString("backend_url", b.baseUrl)
        .putString("backend_model", b.model).apply()
    /** Removes preferences and history; keeps only the fact that the intro was seen. */
    fun reset() = sp.edit().remove("answer_style").remove("focus_minutes").remove("draft_tone").remove("last_sample")
        .remove("last_request").remove("tried_sample").remove("asked_style").apply()
}

private enum class Screen { Onboarding, Home, Settings, Connections, Trophies }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoxaApp(
    engine: MockAssistantEngine,
    overlayAllowed: Boolean, controlOn: Boolean,
    pendingVoiceUtterance: String?, onConsumeVoiceUtterance: () -> Unit,
    onSpeakIntro: (String) -> Unit,
    openOverlaySettings: () -> Unit, openControlSettings: () -> Unit,
    launchOverlay: (ResponseKind) -> Unit, launchTask: (String) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val sharedPrefs = remember { context.getSharedPreferences("voxa_demo_preferences", Context.MODE_PRIVATE) }
    val store = remember { VoxaPrefsStore(sharedPrefs) }
    val connectionsStore = remember { ConnectionsStore(sharedPrefs) }
    var prefs by remember { mutableStateOf(store.load()) }
    var backend by remember { mutableStateOf(store.loadBackend()) }
    var screen by rememberSaveable { mutableStateOf(if (store.onboarded) Screen.Home else Screen.Onboarding) }
    var stored by remember { mutableStateOf(store.storedSummary()) }
    val personalization = remember(prefs, stored, screen, controlOn) {
        VoxaPersonalization.fromDevice(context, connectionsStore, prefs, store.lastKind)
    }
    LaunchedEffect(personalization) { engine.userContext = personalization }
    val state by engine.state.collectAsState()
    var speakSheet by remember { mutableStateOf(false) }
    var overlaySheet by remember { mutableStateOf(false) }
    var task by rememberSaveable { mutableStateOf<String?>(null) }
    val gameStore = remember { GameStore(context.getSharedPreferences("voxa_demo_preferences", Context.MODE_PRIVATE)) }
    val tracker = remember { GameTracker(gameStore) }
    var game by remember { mutableStateOf(gameStore.load()) }
    var voiceListening by remember { mutableStateOf(false) }
    var voicePartial by remember { mutableStateOf("") }
    var voiceError by remember { mutableStateOf<String?>(null) }
    // The overlay can earn XP too; pick that up whenever Voxa comes back to the front.
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val o = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                game = gameStore.load()
                val latest = store.load()
                val permOk = ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                if (latest.wakeWordEnabled && !permOk && !SystemHotword.status(context).supported) {
                    val disabled = latest.copy(wakeWordEnabled = false)
                    store.save(disabled)
                    VoxaWakeService.stop(context)
                    prefs = disabled
                    engine.preferences = disabled
                } else if (latest != prefs) {
                    prefs = latest
                    engine.preferences = latest
                }
            }
        }
        lifecycle.addObserver(o); onDispose { lifecycle.removeObserver(o) }
    }
    LaunchedEffect(state) {
        tracker.onState(state)
    }
    fun act(a: UserAction) { tracker.onAction(a, state); engine.dispatch(a) }
    var stageOpen by rememberSaveable { mutableStateOf(false) }

    fun updateBackend(b: BackendConfig) { backend = b; engine.backendConfig = b; store.saveBackend(b) }
    fun ask(kind: ResponseKind, utterance: String, minutes: Int? = null, activation: Boolean = true) {
        speakSheet = false; screen = Screen.Home; stageOpen = true
        store.recordAsk(kind, utterance); stored = store.storedSummary()
        act(UserAction.Ask(kind, utterance, minutes ?: IntentRouter.minutesIn(utterance) ?: if (kind == ResponseKind.FOCUS_TIMER) prefs.focusMinutes else null, activation))
    }
    fun askTyped(text: String) {
        if (AgentCommands.parse(text) != null) { task = text.trim(); return }
        val r = IntentRouter.route(text); ask(r.kind, text.trim().ifEmpty { r.kind.sampleUtterance }, r.minutes, activation = false)
    }
    LaunchedEffect(pendingVoiceUtterance) {
        if (!pendingVoiceUtterance.isNullOrBlank()) {
            askTyped(pendingVoiceUtterance)
            onConsumeVoiceUtterance()
        }
    }
    LaunchedEffect(prefs.wakeWordEnabled) {
        if (prefs.wakeWordEnabled && !SystemHotword.status(context).supported) {
            VoxaWakeService.start(context)
        }
    }
    LaunchedEffect(prefs.wakeWordEnabled) {
        if (prefs.wakeWordEnabled) {
            VoxaWakeService.start(context)
        } else {
            VoxaWakeService.stop(context)
        }
    }
    var pendingWakeStart by remember { mutableStateOf(false) }
    fun home() { engine.dispatch(UserAction.DismissOverlay); stageOpen = false; screen = Screen.Home }
    val voiceInput = remember {
        VoxaVoiceInput(
            context = context,
            onPartial = { voicePartial = it },
            onResult = { spoken ->
                voiceListening = false
                voicePartial = ""
                voiceError = null
                VoxaWakeService.setForegroundMicBusy(context, false, prefs.wakeWordEnabled)
                askTyped(spoken)
            },
            onError = { err ->
                voiceListening = false
                voiceError = err
                VoxaWakeService.setForegroundMicBusy(context, false, prefs.wakeWordEnabled)
            },
            onListeningChanged = { listening ->
                voiceListening = listening
            }
        )
    }
    DisposableEffect(Unit) { onDispose { voiceInput.destroy() } }
    val micPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceError = null
            voicePartial = ""
            if (pendingWakeStart) {
                pendingWakeStart = false
                if (!VoxaWakeService.start(context)) {
                    val reverted = prefs.copy(wakeWordEnabled = false)
                    prefs = reverted; engine.preferences = reverted; store.save(reverted)
                }
            } else {
                voiceInput.start()
            }
        } else {
            if (pendingWakeStart) {
                pendingWakeStart = false
                val reverted = prefs.copy(wakeWordEnabled = false)
                prefs = reverted; engine.preferences = reverted; store.save(reverted)
            }
            voiceError = "Microphone permission denied. Wake phrase is inactive; typed input remains available."
        }
    }
    fun updatePrefs(p: VoxaPreferences) {
        val wakeChanged = p.wakeWordEnabled != prefs.wakeWordEnabled
        prefs = p; engine.preferences = p; store.save(p); stored = store.storedSummary()
        if (wakeChanged && p.wakeWordEnabled) {
            if (SystemHotword.status(context).supported) return
            val granted = ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) {
                if (!VoxaWakeService.start(context)) {
                    val reverted = p.copy(wakeWordEnabled = false)
                    prefs = reverted; engine.preferences = reverted; store.save(reverted)
                }
            } else {
                pendingWakeStart = true
                micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            }
        } else if (wakeChanged) {
            VoxaWakeService.stop(context)
        }
    }
    fun startVoice() {
        val granted = ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            voiceError = null
            voicePartial = ""
            VoxaWakeService.setForegroundMicBusy(context, true, prefs.wakeWordEnabled)
            // Brief yield so background SpeechRecognizer finishes unbinding before foreground mic starts.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                voiceInput.start()
            }, 180L)
        } else {
            micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }

    BackHandler(enabled = screen == Screen.Settings || screen == Screen.Connections || screen == Screen.Trophies || stageOpen) {
        when (screen) { Screen.Connections, Screen.Settings, Screen.Trophies -> screen = Screen.Home; else -> home() }
    }

    val view = androidx.compose.ui.platform.LocalView.current
    val darkGround = screen == Screen.Home
    LaunchedEffect(darkGround) {
        (context as? android.app.Activity)?.window?.let { w ->
            androidx.core.view.WindowCompat.getInsetsController(w, view).apply { isAppearanceLightStatusBars = !darkGround; isAppearanceLightNavigationBars = !darkGround }
        }
    }
    Box(Modifier.fillMaxSize().background(if (darkGround) Color(0xFF03040A) else Vx.Abyss)) {
        when {
            screen == Screen.Onboarding -> Onboarding(
                voiceSupported = android.speech.SpeechRecognizer.isRecognitionAvailable(context),
                onSpeakIntro = onSpeakIntro,
                onVoice = { speakSheet = true; startVoice() },
                onSubmitTyped = { text -> store.setOnboarded(true); askTyped(text) },
                onTry = { store.setOnboarded(true); ask(ResponseKind.PLAN, "Help me plan my study session.") },
                onLook = { store.setOnboarded(true); screen = Screen.Home }
            )
            screen == Screen.Settings -> PreferencesScreen(
                prefs, ::updatePrefs, backend, ::updateBackend, stored, overlayAllowed,
                onReset = { store.reset(); gameStore.reset(); game = gameStore.load(); prefs = store.load(); engine.preferences = prefs; stored = store.storedSummary() },
                onOverlay = { overlaySheet = true },
                onPreviewState = { action -> screen = Screen.Home; engine.dispatch(UserAction.Ask(ResponseKind.QUICK_ANSWER, ResponseKind.QUICK_ANSWER.sampleUtterance, withActivation = false)); engine.dispatch(action) },
                onReplayIntro = { store.setOnboarded(false); screen = Screen.Onboarding },
                onBack = { screen = Screen.Home }
            )
            screen == Screen.Trophies -> TrophyRoom(game, onBack = { screen = Screen.Home })
            screen == Screen.Connections -> ConnectionsScreen(controlOn, overlayAllowed, openControlSettings, openOverlaySettings, onBack = { screen = Screen.Home }, onStored = { stored = store.storedSummary() })
            else -> Box(Modifier.fillMaxSize().stageDepth(stageOpen)) {
                FloatingHome(
                    game = game, lastKind = store.lastKind, lastRequest = store.lastRequest, overlayAllowed = overlayAllowed, controlOn = controlOn,
                    personalization = personalization,
                    onAsk = { k, u -> ask(k, u) }, onAskTyped = ::askTyped, onSpeak = { speakSheet = true; startVoice() }, onTask = { task = it },
                    onSettings = { screen = Screen.Settings }, onConnections = { screen = Screen.Connections }, onOverlay = { overlaySheet = true },
                    onTrophies = { screen = Screen.Trophies }
            ) }
        }
        // Voxa itself: a full-screen overlay over whatever is underneath, until empty screen is tapped.
        if (stageOpen && screen == Screen.Home) {
            var showTry by remember { mutableStateOf(false) }
            VoxaStage(
                orbMode = orbModeOf(state), status = stageStatus(state), onDismiss = ::home, dropToken = state.activationReplayToken,
                onOrb = { showTry = !showTry; act(UserAction.ReplayActivation) },
                header = { StageHud(game) { stageOpen = false; screen = Screen.Trophies } },
                footer = {
                    if (showTry) StageTryRow((state.phase as? AssistantPhase.Presenting)?.payload?.kind) { k -> showTry = false; ask(k, k.sampleUtterance) }
                    StageInput(
                        leading = {
                            Icon(
                                Icons.Rounded.Mic,
                                contentDescription = "Speak to Voxa",
                                tint = Text70,
                                modifier = Modifier
                                    .padding(end = 10.dp)
                                    .size(22.dp)
                                    .clickable(role = Role.Button) { speakSheet = true; startVoice() }
                            )
                        },
                        onSend = ::askTyped
                    )
                }
            ) {
                StageQuest(tracker.goal(state))
                StageResponse(state, ::act, compact = false, onTask = { task = it.trim() })
            }
        }
        if (screen != Screen.Onboarding) RewardLayer(tracker.rewards, onReward = { game = gameStore.load() }, Modifier.statusBarsPadding().padding(top = 56.dp)) // below the HUD, never over it
    }

    if (speakSheet) ModalBottomSheet(
        onDismissRequest = {
            voiceInput.stop()
            speakSheet = false
            VoxaWakeService.setForegroundMicBusy(context, false, prefs.wakeWordEnabled)
        },
        containerColor = Vx.FrostSolid
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 28.dp)) {
            Text(if (voiceListening) "Listening…" else "Speak to Voxa", style = MaterialTheme.typography.headlineSmall, color = Vx.Ink, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth().heightIn(min = 44.dp), contentAlignment = Alignment.CenterStart) {
                Text(
                    when {
                        voicePartial.isNotBlank() -> "“$voicePartial”"
                        voiceListening -> "Speak naturally — ask a question, plan your day, or give a command."
                        voiceError != null -> voiceError!!
                        else -> "Tap the button below to speak, or pick a quick starter."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (voiceError != null && !voiceListening) Color(0xFFB3261E) else Vx.InkSoft
                )
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { if (voiceListening) voiceInput.stop() else startVoice() },
                shape = Vx.Pill,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB), contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Icon(if (voiceListening) Icons.Rounded.Stop else Icons.Rounded.Mic, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (voiceListening) "Stop listening" else "Tap to speak")
            }
            Spacer(Modifier.height(14.dp))
            ResponseKind.entries.forEach { k ->
                StarterRow(k.label, "“${k.sampleUtterance}”", onDark = false) { voiceInput.stop(); ask(k, k.sampleUtterance) }
            }
        }
    }
    task?.let { command ->
        ModalBottomSheet(onDismissRequest = { task = null }, containerColor = Vx.FrostSolid) {
            TaskSheet(command, controlOn, overlayAllowed, openControlSettings, openOverlaySettings,
                onConnections = { task = null; screen = Screen.Connections },
                onStart = { task = null; engine.dispatch(UserAction.DismissOverlay); launchTask(command) })
        }
    }
    if (overlaySheet) ModalBottomSheet(onDismissRequest = { overlaySheet = false }, containerColor = Vx.FrostSolid) {
        OverlaySetup(overlayAllowed, openOverlaySettings) { k -> overlaySheet = false; engine.dispatch(UserAction.DismissOverlay); launchOverlay(k) }
    }
}

private data class OnboardingSlide(
    val badge: String,
    val title: String,
    val spokenIntro: String,
    val bullets: List<Pair<String, String>>
)

private val ONBOARDING_SLIDES = listOf(
    OnboardingSlide(
        badge = "1 of 4 · Meet Voxa",
        title = "Hi, I’m Voxa.",
        spokenIntro = "Hi, I'm Voxa, your voice-first Android assistant. Instead of plain chat bubbles, I shape every reply into the exact tool you need.",
        bullets = listOf(
            "Voice-first & calm" to "Say “Hey Voxa” anywhere or type — I wait 5s for you to start and 6s if you pause mid-sentence.",
            "Spoken & visual replies" to "I speak the short summary aloud while showing the full interactive view on screen."
        )
    ),
    OnboardingSlide(
        badge = "2 of 4 · Smart Views",
        title = "Every answer fits the job.",
        spokenIntro = "Plans arrive as checkable lists, replies as editable drafts, and decisions side by side.",
        bullets = listOf(
            "Plans & Focus Timers" to "Check off steps, add your own, or launch a distraction-free countdown.",
            "Drafts & Comparisons" to "Switch message tones (Warm, Brief, Formal) or rank options by Fastest, Cheapest, or Least Effort."
        )
    ),
    OnboardingSlide(
        badge = "3 of 4 · Real Actions & Privacy",
        title = "Your apps, your permission.",
        spokenIntro = "Connect only the apps you want. I personalize suggestions for you and ask before every on-screen tap.",
        bullets = listOf(
            "On-device app control" to "Open apps, search Google, text, email, or set alarms — one Allow tap per step.",
            "Strict privacy guardrails" to "I never read password fields or unconnected apps, and Preferences lets you reset anytime."
        )
    ),
    OnboardingSlide(
        badge = "4 of 4 · Progress",
        title = "Dive from Droplet to Abyss.",
        spokenIntro = "Every completed plan, focus block, and task earns XP, streaks, and badges. Ready for your first quest?",
        bullets = listOf(
            "9 Water Levels & 13 Badges" to "Earn XP for real tasks you finish, build daily streaks, and clear rotating quests.",
            "You’re ready" to "Start your first quest below, or explore the Home stage at your own pace."
        )
    )
)

// ---------------- Onboarding: 4-step self-introduction & capabilities ----------------
@Composable
private fun Onboarding(
    voiceSupported: Boolean,
    onSpeakIntro: (String) -> Unit,
    onVoice: () -> Unit,
    onSubmitTyped: (String) -> Unit,
    onTry: () -> Unit,
    onLook: () -> Unit
) {
    val motion = remember { motionEnabled() }
    var revealed by remember { mutableStateOf(!motion) }
    LaunchedEffect(Unit) { if (motion) { delay(900); revealed = true } }
    val a by animateFloatAsState(if (revealed) 1f else 0f, tween(if (motion) 450 else 0), label = "reveal")
    var replay by remember { mutableIntStateOf(0) }
    var step by rememberSaveable { mutableIntStateOf(0) }
    val slide = ONBOARDING_SLIDES[step]

    LaunchedEffect(step) {
        onSpeakIntro(slide.spokenIntro)
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(8.dp))
        MediaTile(Modifier.height(250.dp)) {
            key(replay) { AndroidView(factory = { ActivationVisual(it).apply { replay() } }, modifier = Modifier.fillMaxSize()) }
            Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) { GlassButton(Icons.Rounded.Replay, "Replay the drop") { replay++ } }
        }
        Spacer(Modifier.height(16.dp))
        Column(Modifier.alpha(0.25f + 0.75f * a)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                VoxaWordmark(42.dp)
                Spacer(Modifier.weight(1f))
                Text(slide.badge, style = MaterialTheme.typography.labelMedium, color = Vx.GemInk)
            }
            Spacer(Modifier.height(14.dp))
            Text(slide.title, style = MaterialTheme.typography.displaySmall, color = Vx.Foam, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(8.dp))
            Text(slide.spokenIntro, style = MaterialTheme.typography.bodyLarge, color = Vx.Mist)
            Spacer(Modifier.height(12.dp))
            slide.bullets.forEach { (heading, body) ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 5.dp)
                        .clip(Vx.Block)
                        .background(Color(0x14FFFFFF))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(heading, style = MaterialTheme.typography.labelLarge, color = Vx.Foam)
                    Spacer(Modifier.height(2.dp))
                    Text(body, style = MaterialTheme.typography.bodyMedium, color = Vx.Mist)
                }
            }
            Spacer(Modifier.height(14.dp))
            StageInput(
                placeholder = "Type anything, or try the study plan…",
                leading = {
                    if (voiceSupported) {
                        Icon(
                            Icons.Rounded.Mic,
                            contentDescription = "Speak to Voxa",
                            tint = Text70,
                            modifier = Modifier
                                .padding(end = 10.dp)
                                .size(22.dp)
                                .clickable(role = Role.Button, onClick = onVoice)
                        )
                    }
                },
                onSend = onSubmitTyped
            )
            Spacer(Modifier.height(14.dp))
            if (step < ONBOARDING_SLIDES.lastIndex) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (step > 0) {
                        OutlinedButton(
                            onClick = { step-- },
                            shape = Vx.Pill,
                            border = BorderStroke(1.dp, Color(0x33FFFFFF)),
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp)
                        ) { Text("Back", color = Vx.Foam) }
                    } else {
                        OutlinedButton(
                            onClick = onLook,
                            shape = Vx.Pill,
                            border = BorderStroke(1.dp, Color(0x33FFFFFF)),
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp)
                        ) { Text("Skip", color = Vx.Mist) }
                    }
                    Button(
                        onClick = { step++ },
                        shape = Vx.Pill,
                        modifier = Modifier.weight(1.4f).heightIn(min = 52.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Vx.Ink, contentColor = Vx.OnInk)
                    ) {
                        Text("Next", style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.width(8.dp))
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(18.dp))
                    }
                }
            } else {
                Button(
                    onClick = onTry,
                    shape = Vx.Pill,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Vx.Ink, contentColor = Vx.OnInk)
                ) {
                    Text("Help me plan my study session.", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.width(8.dp))
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(18.dp))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    QuietAction("Back", color = Vx.Mist) { step-- }
                    QuietAction("Skip", color = Vx.Mist, onClick = onLook)
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "Local open-source AI & on-device voice · Screen control stays off until you allow it.",
                style = MaterialTheme.typography.labelSmall,
                color = Vx.Mist,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(20.dp))
        }
    }
}

internal fun xpFor(k: ResponseKind) = "+" + (GameEvent.ASK.xp + when (k) {
    ResponseKind.PLAN -> GameEvent.PLAN_DONE.xp; ResponseKind.FOCUS_TIMER -> GameEvent.TIMER_DONE.xp; ResponseKind.DRAFT -> GameEvent.DRAFT_COPIED.xp
    ResponseKind.COMPARISON -> GameEvent.COMPARE_PICK.xp; ResponseKind.SCREEN_GUIDE -> GameEvent.GUIDE_DONE.xp; ResponseKind.QUICK_ANSWER -> GameEvent.DEEPER.xp; ResponseKind.CLARIFY -> 0
})

@Composable
private fun StarterRow(kind: String, utterance: String, onDark: Boolean, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, xp: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(Vx.Block)
            .background(if (onDark) Vx.Frost else Vx.Well).border(1.dp, Vx.Hairline, Vx.Block)
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp).padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(kind, style = MaterialTheme.typography.labelSmall, color = Vx.InkSoft, modifier = Modifier.width(64.dp))
        Text(utterance, style = MaterialTheme.typography.bodyMedium, color = Vx.Ink, modifier = Modifier.weight(1f))
        if (xp != null) { Spacer(Modifier.width(8.dp)); XpChip(xp) }
        Box(Modifier.padding(start = 8.dp)) { GlassButton(icon ?: Icons.AutoMirrored.Rounded.ArrowForward, null) }
    }
}

/** Depth behind the stage: the page blurs and recedes (blur needs Android 12+; scale and dim always apply). */
@Composable
private fun Modifier.stageDepth(open: Boolean): Modifier {
    val t by animateFloatAsState(if (open) 1f else 0f, tween(if (motionEnabled()) 380 else 0), label = "depth")
    return this.graphicsLayer { scaleX = 1f - 0.06f * t; scaleY = scaleX }.blur((28 * t).dp)
}

// ---------------- Preferences ----------------
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreferencesScreen(
    prefs: VoxaPreferences, onPrefs: (VoxaPreferences) -> Unit,
    backend: BackendConfig, onBackend: (BackendConfig) -> Unit,
    stored: List<String>, overlayAllowed: Boolean,
    onReset: () -> Unit, onOverlay: () -> Unit, onPreviewState: (UserAction) -> Unit, onReplayIntro: () -> Unit, onBack: () -> Unit
) {
    var confirmReset by remember { mutableStateOf(false) }
    var backendStatus by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Vx.Foam) }
            Text("Preferences", style = MaterialTheme.typography.headlineSmall, color = Vx.Foam, modifier = Modifier.semantics { heading() })
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Everything here is optional, chosen by you, and stored only on this phone.", style = MaterialTheme.typography.bodyMedium, color = Vx.Mist, modifier = Modifier.padding(horizontal = 8.dp))
            FrostPanel {
                PrefGroup("Answer length", "Shapes the Answer view’s first version.") {
                    ChoicePill("Brief", !prefs.detailedAnswers) { onPrefs(prefs.copy(detailedAnswers = false)) }
                    ChoicePill("More detail", prefs.detailedAnswers) { onPrefs(prefs.copy(detailedAnswers = true)) }
                }
                HorizontalDivider(color = Vx.Hairline, modifier = Modifier.padding(vertical = 14.dp))
                PrefGroup("Default focus length", "Used when you don’t say a duration.") {
                    listOf(10, 15, 20, 25, 45).forEach { m -> ChoicePill("${m}m", prefs.focusMinutes == m) { onPrefs(prefs.copy(focusMinutes = m)) } }
                }
                HorizontalDivider(color = Vx.Hairline, modifier = Modifier.padding(vertical = 14.dp))
                PrefGroup("Draft tone", "The first tone a reply draft uses.") {
                    DraftTone.entries.forEach { t -> ChoicePill(t.label, prefs.draftTone == t) { onPrefs(prefs.copy(draftTone = t)) } }
                }
                HorizontalDivider(color = Vx.Hairline, modifier = Modifier.padding(vertical = 14.dp))
                PrefGroup("Connected-app personalization", "Varies recommendations using only apps you connect.") {
                    ChoicePill("On", prefs.personalizeFromApps) { onPrefs(prefs.copy(personalizeFromApps = true)) }
                    ChoicePill("Off", !prefs.personalizeFromApps) { onPrefs(prefs.copy(personalizeFromApps = false)) }
                }
                HorizontalDivider(color = Vx.Hairline, modifier = Modifier.padding(vertical = 14.dp))
                val prefContext = androidx.compose.ui.platform.LocalContext.current
                val hotwordStatus = remember { SystemHotword.status(prefContext) }
                var confirmFallbackWake by remember { mutableStateOf(false) }
                if (hotwordStatus.supported) {
                    PrefGroup(
                        "System-managed “Hey Voxa”",
                        "Uses Android's system assistant hotword path with zero idle app mic."
                    ) {
                        ChoicePill("On", prefs.wakeWordEnabled) { onPrefs(prefs.copy(wakeWordEnabled = true)) }
                        ChoicePill("Off", !prefs.wakeWordEnabled) { onPrefs(prefs.copy(wakeWordEnabled = false)) }
                    }
                } else {
                    val note = when {
                        prefs.wakeWordEnabled -> "Active · ongoing notification has Stop. Idle audio stays in memory only."
                        VoxaWakeService.lastBlockedReason != null -> "Wake phrase is inactive · ${VoxaWakeService.lastBlockedReason}"
                        else -> "Off by default (system hotword unavailable on this device). Typed input always works."
                    }
                    PrefGroup("Always listen for “Hey Voxa”", note) {
                        ChoicePill("Off", !prefs.wakeWordEnabled) { onPrefs(prefs.copy(wakeWordEnabled = false)) }
                        ChoicePill("On", prefs.wakeWordEnabled) {
                            if (!prefs.wakeWordEnabled) confirmFallbackWake = true
                        }
                    }
                }
                if (confirmFallbackWake) AlertDialog(
                    onDismissRequest = { confirmFallbackWake = false },
                    containerColor = Vx.FrostSolid,
                    title = { Text("Always listen for “Hey Voxa”?", color = Vx.Ink) },
                    text = {
                        Text(
                            "System-managed hotword isn't available on this device. Turning this on lets Voxa use the microphone while idle for local in-memory keyword detection only — audio is never saved, uploaded, or transcribed before detection. An ongoing notification with a Stop button stays visible, and Android may limit background or lock-screen access.",
                            color = Vx.InkSoft
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmFallbackWake = false
                            onPrefs(prefs.copy(wakeWordEnabled = true))
                        }) { Text("Enable & allow mic", color = Vx.Tide) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmFallbackWake = false }) { Text("Keep off", color = Vx.InkSoft) }
                    }
                )
            }
            FrostPanel {
                Text("What Voxa has stored", style = MaterialTheme.typography.titleMedium, color = Vx.Ink)
                Spacer(Modifier.height(6.dp))
                if (stored.isEmpty()) Text("Nothing yet.", style = MaterialTheme.typography.bodyMedium, color = Vx.InkSoft)
                stored.forEach { Text("· $it", style = MaterialTheme.typography.bodyMedium, color = Vx.Ink) }
                Spacer(Modifier.height(4.dp))
                Text("No account, no chat history, no contacts or screen content.", style = MaterialTheme.typography.labelSmall, color = Vx.InkSoft)
                QuietAction("Reset preferences and history", color = Vx.Coral) { confirmReset = true }
            }
            FrostPanel {
                Text("Over other apps", style = MaterialTheme.typography.titleMedium, color = Vx.Ink)
                Text(if (overlayAllowed) "Allowed in Android settings." else "Not allowed yet.", style = MaterialTheme.typography.bodyMedium, color = Vx.InkSoft)
                QuietAction(if (overlayAllowed) "Try the overlay" else "Set up", color = Vx.Tide, onClick = onOverlay)
            }
            FrostPanel {
                Text("Preview states", style = MaterialTheme.typography.titleMedium, color = Vx.Ink)
                Text("See how Voxa handles things going wrong.", style = MaterialTheme.typography.bodyMedium, color = Vx.InkSoft)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuietAction("Connection error", color = Vx.Tide) { onPreviewState(UserAction.TriggerSimulatedError) }
                    QuietAction("Text-only fallback", color = Vx.Tide) { onPreviewState(UserAction.TriggerSimulatedFallback) }
                }
                QuietAction("Replay introduction", color = Vx.Tide, onClick = onReplayIntro)
            }
            FrostPanel {
                PrefGroup("Open-source backend", "Connects to local FastAPI (Ollama / vLLM / llama.cpp); falls back to local mock if offline.") {
                    ChoicePill("On", backend.enabled) { onBackend(backend.copy(enabled = true)) }
                    ChoicePill("Off (mock)", !backend.enabled) { onBackend(backend.copy(enabled = false)) }
                }
                if (backend.enabled) {
                    Spacer(Modifier.height(10.dp))
                    Text("Server URL (emulator: 10.0.2.2:8000)", style = MaterialTheme.typography.labelMedium, color = Vx.InkSoft)
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = backend.baseUrl,
                        onValueChange = { onBackend(backend.copy(baseUrl = it)) },
                        placeholder = { Text("http://10.0.2.2:8000") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    PrefGroup("Model / mode", "Choose auto, ensemble, or a specific open-source model tag.") {
                        VoxaBackendClient.MODEL_MODES.forEach { mode ->
                            ChoicePill(mode, backend.model == mode) { onBackend(backend.copy(model = mode)) }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    QuietAction("Test connection", color = Vx.Tide) {
                        backendStatus = "Checking…"
                        scope.launch {
                            backendStatus = VoxaBackendClient.checkHealth(backend.baseUrl).summary
                        }
                    }
                    backendStatus?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.labelSmall, color = Vx.InkSoft)
                    }
                }
            }
            FrostPanel {
                Text("About this preview", style = MaterialTheme.typography.titleMedium, color = Vx.Ink)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Answers are written samples chosen by your request; there’s no wake word, microphone or live model. Tasks are real: Voxa can text, call, email, set alarms and tap through apps you connect — each step only after you approve it.",
                    style = MaterialTheme.typography.bodyMedium, color = Vx.InkSoft
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text("Reset Voxa preferences?") },
        text = { Text("This removes your answer length, focus length, draft tone, last request, and your XP, streak and badges from this phone. It can’t be undone.") },
        confirmButton = { TextButton(onClick = { confirmReset = false; onReset() }) { Text("Reset", color = Vx.Coral) } },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrefGroup(title: String, detail: String, content: @Composable FlowRowScope.() -> Unit) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = Vx.Ink)
    Text(detail, style = MaterialTheme.typography.labelMedium, color = Vx.InkSoft)
    Spacer(Modifier.height(10.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

// ---------------- Overlay setup: explain, then ask in context ----------------
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OverlaySetup(allowed: Boolean, openSettings: () -> Unit, launch: (ResponseKind) -> Unit) {
    var kind by remember { mutableStateOf(ResponseKind.PLAN) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 28.dp)) {
        Text("Voxa over any app", style = MaterialTheme.typography.headlineSmall, color = Vx.Ink, modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(6.dp))
        Text("Voxa answers in a panel docked to the bottom of your screen, so the app you’re using stays visible.", style = MaterialTheme.typography.bodyMedium, color = Vx.InkSoft)
        Spacer(Modifier.height(12.dp))
        WellBlock {
            Text("Android calls this “Display over other apps”.", style = MaterialTheme.typography.labelLarge, color = Vx.Ink)
            Text("It lets Voxa draw the panel. It does not give Voxa your microphone, your screen’s contents, or control of other apps.", style = MaterialTheme.typography.bodyMedium, color = Vx.InkSoft)
        }
        Spacer(Modifier.height(16.dp))
        if (!allowed) {
            PrimaryAction("Open Android settings", Modifier.fillMaxWidth(), onClick = openSettings)
            Text("Find Voxa, switch it on, then come back.", style = MaterialTheme.typography.labelSmall, color = Vx.InkSoft, modifier = Modifier.padding(top = 8.dp))
        } else {
            Eyebrow("Start with")
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ResponseKind.entries.filter { it != ResponseKind.CLARIFY }.forEach { k -> ChoicePill(k.label, k == kind) { kind = k } }
            }
            Spacer(Modifier.height(16.dp))
            PrimaryAction("Show over home screen", Modifier.fillMaxWidth(), Icons.Rounded.Layers) { launch(kind) }
            Text("Then open any app — the panel stays until you close it. Notification shows while it’s active.", style = MaterialTheme.typography.labelSmall, color = Vx.InkSoft, modifier = Modifier.padding(top = 8.dp))
        }
    }
}
