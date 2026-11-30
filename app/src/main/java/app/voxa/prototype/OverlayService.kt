package app.voxa.prototype

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * User-started mock overlay service; it does not capture audio, read screen pixels,
 * or start a real alarm.
 */
class OverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    companion object {
        const val EXTRA_KIND = "kind"
        /** A typed or spoken command to carry out on screen, step by step, instead of a sample response. */
        const val EXTRA_COMMAND = "command"
        /** A spoken question/request captured hands-free while over another app. */
        const val EXTRA_UTTERANCE = "utterance"
        /** Opens the overlay immediately in listening state when a wake event fires. */
        const val EXTRA_WAKE_LISTENING = "wake_listening"
        const val EXTRA_WAKE_ID = "wake_id"
    }

    private val agent = androidx.compose.runtime.mutableStateOf<AgentRunner?>(null)

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val stateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = stateController.savedStateRegistry
    override val viewModelStore: ViewModelStore = ViewModelStore()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var engine: MockAssistantEngine
    private lateinit var tracker: GameTracker
    private lateinit var speechCoordinator: SpeechPlaybackCoordinator
    private fun act(a: UserAction) { tracker.onAction(a, engine.state.value); engine.dispatch(a) }

    private var view: ComposeView? = null
    private var activationVisual: ActivationVisual? = null
    private var screenCue: ScreenCueView? = null
    private var lastReplayToken = -1
    private var lastWakeListeningId = -1L

    override fun onCreate() {
        super.onCreate()
        stateController.performAttach()
        stateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        tracker = GameTracker(GameStore(getSharedPreferences("voxa_demo_preferences", MODE_PRIVATE)))
        val sp = getSharedPreferences("voxa_demo_preferences", MODE_PRIVATE)
        val prefsStore = VoxaPrefsStore(sp)
        val prefs = prefsStore.load()
        val userCtx = VoxaPersonalization.fromDevice(this, ConnectionsStore(sp), prefs, prefsStore.lastKind)
        val speechPlayer = FallbackSpeechPlayer(
            KokoroTtsPlayer(applicationContext) { prefsStore.loadBackend() },
            AndroidTtsPlayer(applicationContext)
        )
        speechCoordinator = SpeechPlaybackCoordinator(speechPlayer) { playing ->
            VoxaWakeService.setPlaybackBusy(applicationContext, playing, prefsStore.load().wakeWordEnabled)
        }
        engine = MockAssistantEngine(serviceScope, prefs, prefsStore.loadBackend(), userCtx, onDismissRequested = {
            speechCoordinator.onOverlayClosed()
            stopSelf()
        })
        serviceScope.launch {
            engine.state.collect { speechCoordinator.onStateChanged(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                "voxa_overlay_demo",
                "Voxa overlay preview",
                NotificationManager.IMPORTANCE_LOW
            )
        )
        val notif = Notification.Builder(this, "voxa_overlay_demo")
            .setSmallIcon(R.drawable.ic_voxa_mark_v_mono)
            .setContentTitle("Voxa is open over your apps")
            .setContentText(if (intent?.hasExtra(EXTRA_COMMAND) == true) "Doing a task · each step waits for your OK" else "Preview · no microphone or screen access")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(17, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(17, notif)
        }

        val command = intent?.getStringExtra(EXTRA_COMMAND)
        val utterance = intent?.getStringExtra(EXTRA_UTTERANCE)
        val wakeListening = intent?.getBooleanExtra(EXTRA_WAKE_LISTENING, false) == true
        val wakeId = intent?.getLongExtra(EXTRA_WAKE_ID, -1L) ?: -1L
        val steps = command?.let(AgentCommands::parse)
        if (wakeListening) {
            if (wakeId > 0L && wakeId == lastWakeListeningId) return START_STICKY
            lastWakeListeningId = wakeId
            if (view != null) return START_STICKY
            agent.value?.stop(); agent.value = null
            engine.showWakeListening()
        } else if (command != null && steps != null) {
            agent.value?.stop()
            agent.value = AgentRunner(this, serviceScope, command, steps)
        } else if (!utterance.isNullOrBlank()) {
            agent.value?.stop(); agent.value = null
            val route = IntentRouter.route(utterance)
            act(UserAction.Ask(route.kind, utterance.trim(), route.minutes))
        } else {
            agent.value?.stop(); agent.value = null
            val kind = ResponseKind.entries.firstOrNull { it.name == intent?.getStringExtra(EXTRA_KIND) } ?: ResponseKind.PLAN
            act(UserAction.Ask(kind, kind.sampleUtterance, IntentRouter.minutesIn(kind.sampleUtterance)))
        }

        if (view == null) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

            val wm = getSystemService(WindowManager::class.java)

            val compose = ComposeView(this).apply {
                setViewTreeLifecycleOwner(this@OverlayService)
                setViewTreeSavedStateRegistryOwner(this@OverlayService)
                setViewTreeViewModelStoreOwner(this@OverlayService)
                setContent {
                    val uiState by engine.state.collectAsState()

                    LaunchedEffect(uiState.orbVisualActive, uiState.activationReplayToken) {
                        if (uiState.orbVisualActive && uiState.activationReplayToken != lastReplayToken) {
                            lastReplayToken = uiState.activationReplayToken
                            showActivation()
                        }
                    }

                    LaunchedEffect(uiState.phase, uiState.orbVisualActive) {
                        val visual = activationVisual
                        when (uiState.phase) {
                            is AssistantPhase.Listening -> visual?.setMode(OrbMotionMode.Listening)
                            is AssistantPhase.Thinking -> visual?.setMode(OrbMotionMode.Thinking)
                            is AssistantPhase.Speaking -> visual?.setMode(OrbMotionMode.Speaking)
                            is AssistantPhase.Presenting,
                            is AssistantPhase.Error,
                            is AssistantPhase.Fallback,
                            AssistantPhase.Idle -> {
                                if (visual != null) {
                                    visual.setMode(OrbMotionMode.HandOff) {
                                        removeActivation()
                                    }
                                }
                            }
                        }
                    }

                    LaunchedEffect(uiState.phase, uiState.cardExpanded) {
                        val payload = (uiState.phase as? AssistantPhase.Presenting)?.payload as? ScreenGuidePayload
                        val target = payload?.selected
                        if (agent.value != null) return@LaunchedEffect
                        if (target != null && payload.stage == GuideStage.PREVIEW && uiState.cardExpanded) showCue(target) else removeCue()
                    }

                    LaunchedEffect(uiState) { tracker.onState(uiState) }
                    val runner = agent.value
                    val agentState = runner?.state?.collectAsState()?.value
                    // Highlight the real element Voxa is about to touch, while it waits for approval.
                    LaunchedEffect(agentState?.target) { if (runner == null) return@LaunchedEffect; agentState?.target?.let(::showTargetCue) ?: removeCue() }

                    VoxaTheme {
                        Box(Modifier.fillMaxSize()) {
                            VoxaStage(
                                orbMode = if (runner != null) (if (agentState?.stage == AgentStage.RUNNING || agentState?.stage == AgentStage.CHECKING) OrbMotionMode.Thinking else OrbMotionMode.Listening) else orbModeOf(uiState),
                                status = if (runner == null) stageStatus(uiState) else null,
                                onDismiss = { runner?.stop(); engine.dispatch(UserAction.DismissOverlay); stopSelf() },
                                onOrb = { if (runner == null) act(UserAction.ReplayActivation) },
                                footer = {
                                    if (runner == null) StageTryRow((uiState.phase as? AssistantPhase.Presenting)?.payload?.kind) { k ->
                                        act(UserAction.Ask(k, k.sampleUtterance, IntentRouter.minutesIn(k.sampleUtterance), withActivation = false))
                                    }
                                }
                            ) {
                                if (runner != null && agentState != null) StageMission(agentState, runner, onClose = { stopSelf() })
                                else { StageQuest(tracker.goal(uiState)); StageResponse(uiState, ::act, compact = true) }
                            }
                            RewardLayer(tracker.rewards, onReward = {}, Modifier.statusBarsPadding().padding(top = 64.dp), celebrate = false)
                        }
                    }
                }
            }

            // Full-screen stage: touchable everywhere so tapping empty screen closes Voxa.
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                title = "Voxa stage"
                // Edge to edge: the scrim runs under the status and navigation bars; content pads itself.
                if (Build.VERSION.SDK_INT >= 30) {
                    fitInsetsTypes = 0
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
                // Real depth where the device supports it: the app underneath blurs behind the scrim.
                if (Build.VERSION.SDK_INT >= 31 && wm.isCrossWindowBlurEnabled) {
                    this.flags = this.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                    blurBehindRadius = (24 * resources.displayMetrics.density).toInt()
                }
            }

            try {
                wm.addView(compose, params)
                view = compose
                val wakeEnabled = VoxaPrefsStore(getSharedPreferences("voxa_demo_preferences", MODE_PRIVATE)).load().wakeWordEnabled
                VoxaWakeService.setForegroundMicBusy(applicationContext, true, wakeEnabled)
            } catch (_: RuntimeException) {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun showCue(payload: GuideTarget) {
        val wm = getSystemService(WindowManager::class.java)
        val metrics = resources.displayMetrics
        val size = (96 * metrics.density).toInt()
        val bounds = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds else null
        val width = bounds?.width() ?: metrics.widthPixels
        val height = bounds?.height() ?: metrics.heightPixels
        val params = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (width * payload.anchorX - size / 2).toInt().coerceIn(0, (width - size).coerceAtLeast(0))
            y = (height * payload.anchorY - size / 2).toInt().coerceIn(0, (height - size).coerceAtLeast(0))
            alpha = 0.75f
            title = "Voxa example screen cue"
        }
        val current = screenCue
        try {
            if (current == null) {
                ScreenCueView(this).also { wm.addView(it, params); screenCue = it }
            } else wm.updateViewLayout(current, params)
        } catch (_: RuntimeException) { removeCue() }
    }

    private fun showTargetCue(r: android.graphics.Rect) {
        val wm = getSystemService(WindowManager::class.java)
        val bounds = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds else null
        val w = bounds?.width() ?: resources.displayMetrics.widthPixels
        val h = bounds?.height() ?: resources.displayMetrics.heightPixels
        showCue(GuideTarget("target", "Target", "", r.exactCenterX() / w, r.exactCenterY() / h))
    }

    private fun removeCue() {
        screenCue?.let { try { getSystemService(WindowManager::class.java).removeViewImmediate(it) } catch (_: RuntimeException) {} }
        screenCue = null
    }

    private fun showActivation() {
        val visual = activationVisual ?: ActivationVisual(this).also { newVisual ->
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                // Android 12+ can pass touches through a non-touchable application overlay
                // only when its window opacity is within the system's safe threshold.
                alpha = 0.75f
                title = "Voxa activation visual"
            }
            try {
                getSystemService(WindowManager::class.java).addView(newVisual, params)
                activationVisual = newVisual
            } catch (_: RuntimeException) {
                return
            }
        }
        visual.replay()
    }

    private fun removeActivation() {
        activationVisual?.let { visual ->
            visual.stop()
            try {
                getSystemService(WindowManager::class.java).removeViewImmediate(visual)
            } catch (_: RuntimeException) {
            }
        }
        activationVisual = null
    }

    override fun onDestroy() {
        serviceScope.cancel()
        lastWakeListeningId = -1L
        if (::speechCoordinator.isInitialized) speechCoordinator.shutdown()
        val wakeEnabled = VoxaPrefsStore(getSharedPreferences("voxa_demo_preferences", MODE_PRIVATE)).load().wakeWordEnabled
        VoxaWakeService.setForegroundMicBusy(applicationContext, false, wakeEnabled)
        removeActivation()
        removeCue()
        view?.let {
            try {
                getSystemService(WindowManager::class.java).removeViewImmediate(it)
            } catch (_: RuntimeException) {
            }
        }
        view = null
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        }
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        viewModelStore.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
