package app.voxa.prototype

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Local mock event source: simulated listening → thinking → speaking → typed response, plus in-place
 * refinements. No microphone, network, screen reading, sending, alarms or device control.
 * Backend attachment point: replace this class, keep [AssistantUiState] / [UserAction].
 */
class MockAssistantEngine(
    private val scope: CoroutineScope,
    var preferences: VoxaPreferences = VoxaPreferences(),
    var backendConfig: BackendConfig = BackendConfig(),
    var userContext: PersonalizationContext = PersonalizationContext(),
    private val onDismissRequested: () -> Unit = {}
) {
    private val _state = MutableStateFlow(AssistantUiState())
    val state: StateFlow<AssistantUiState> = _state.asStateFlow()

    private var transitionJob: Job? = null
    private var timerJob: Job? = null
    private var livePayload: ResponsePayload? = null
    private val replySeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val askSeq = java.util.concurrent.atomic.AtomicLong(0L)

    // Per-kind session state. Reset when that kind is asked for again.
    private var answerDetailed = false
    private var answerExample = false
    private var planSteps = defaultPlan()
    private var planShortened = false
    private var addedCount = 0
    private var comparePriority = Priority.FASTEST
    private var draftTone = DraftTone.WARM
    private var draftOverride: String? = null
    private var draftStage = DraftStage.EDITING
    private var guideStage = GuideStage.NEEDS_CONTEXT
    private var guideSelected: GuideTarget? = null
    private var clarifyRequest = ResponseKind.CLARIFY.sampleUtterance
    private var timerTotal = 20 * 60
    private var timerRemaining = 20 * 60
    private var timerStage = FocusTimerStage.Ready
    private var timerEndedEarly = false
    private var timerIsBreak = false

    fun dispatch(action: UserAction) {
        when (action) {
            is UserAction.Ask -> ask(action)
            UserAction.Cancel -> {
                askSeq.incrementAndGet()
                transitionJob?.cancel()
                _state.update { it.copy(phase = AssistantPhase.Idle, orbVisualActive = false, notice = "Stopped · nothing changed") }
            }
            UserAction.ReplayActivation -> _state.update { it.copy(orbVisualActive = true, activationReplayToken = it.activationReplayToken + 1) }
            UserAction.ExpandCard -> _state.update { it.copy(cardExpanded = true) }
            UserAction.CollapseCard -> _state.update { it.copy(cardExpanded = false) }
            UserAction.DismissOverlay -> {
                askSeq.incrementAndGet()
                transitionJob?.cancel(); stopTimer()
                _state.update { it.copy(phase = AssistantPhase.Idle, orbVisualActive = false, notice = null) }
                onDismissRequested()
            }

            is UserAction.SetAnswerDetail -> { answerDetailed = action.detailed; refresh(if (action.detailed) "Added more detail" else "Kept it brief") }
            UserAction.ToggleAnswerExample -> { answerExample = !answerExample; refresh(null) }

            is UserAction.TogglePlanStep -> {
                planSteps = planSteps.map { if (it.id == action.stepId) it.copy(checked = !it.checked) else it }
                refresh(null)
            }
            is UserAction.AddPlanStep -> {
                val label = action.label.trim().take(80)
                if (label.isNotEmpty()) { planSteps = planSteps + PlanStep("added_${addedCount++}", label, false); refresh("Added “$label”") }
            }
            is UserAction.RemovePlanStep -> {
                val removed = planSteps.firstOrNull { it.id == action.stepId } ?: return
                planSteps = planSteps - removed; refresh("Removed “${removed.label}”")
            }
            is UserAction.ShortenPlan -> {
                planShortened = action.shortened
                refresh(if (action.shortened) "Trimmed to the essentials" else "Restored the full plan")
            }

            is UserAction.SetComparePriority -> { comparePriority = action.priority; refresh("Re-ranked for ${action.priority.label.lowercase()}") }

            is UserAction.SetDraftTone -> { draftTone = action.tone; draftOverride = null; draftStage = DraftStage.EDITING; refresh("Rewrote in a ${action.tone.label.lowercase()} tone") }
            is UserAction.EditDraft -> { draftOverride = action.text.take(600); draftStage = DraftStage.EDITING; refresh(null) }
            UserAction.DraftCopied -> { draftStage = DraftStage.COPIED; refresh(null) }

            is UserAction.SetFocusDuration -> { setTimer(action.minutes); refresh(null) }
            UserAction.ToggleTimerRunning -> toggleTimer()
            UserAction.AddFiveMinutes -> {
                timerRemaining = (timerRemaining + 300).coerceAtMost(99 * 60)
                timerTotal = maxOf(timerTotal, timerRemaining)
                refresh("Added 5 minutes")
            }
            UserAction.EndTimerEarly -> { stopTimer(); timerStage = FocusTimerStage.Completed; timerEndedEarly = true; refresh(null) }
            UserAction.StartShortBreak -> { setTimer(5); timerIsBreak = true; toggleTimer() }
            UserAction.ResetTimer -> { setTimer(if (timerIsBreak) preferences.focusMinutes else timerTotal / 60); refresh(null) }

            UserAction.GuideUseSampleScreen -> { guideStage = GuideStage.AMBIGUOUS; guideSelected = null; refresh(null) }
            is UserAction.GuidePick -> {
                guideSelected = guideTargets.firstOrNull { it.id == action.targetId }
                guideStage = GuideStage.PREVIEW; refresh(null)
            }
            UserAction.GuideConfirm -> if (guideSelected != null) { guideStage = GuideStage.CONFIRMED; refresh(null) }
            UserAction.GuideCancel -> { guideStage = GuideStage.CANCELLED; refresh(null) }

            UserAction.TriggerSimulatedError -> {
                transitionJob?.cancel()
                _state.update {
                    it.copy(phase = AssistantPhase.Error(AssistantError(
                        "Voxa couldn’t finish that",
                        "This is a simulated connection failure. Nothing was saved, sent or changed.",
                        "Try again"
                    )), orbVisualActive = false)
                }
            }
            UserAction.TriggerSimulatedFallback -> {
                transitionJob?.cancel()
                val nextReplyId = replySeq.incrementAndGet()
                _state.update {
                    it.copy(phase = AssistantPhase.Fallback(FallbackTextPayload(
                        title = "Plain answer",
                        spokenSummary = "Here’s the short version.",
                        meta = ResponseMeta(Confidence.MEDIUM, ActionRisk.NONE, "Text only · the interactive view isn’t available"),
                        body = "Pick the one task that matters most, silence notifications, and give it 20 minutes before checking anything else.",
                        recoveryLabel = "Show interactive view"
                    )), replyId = nextReplyId, orbVisualActive = false)
                }
            }
            UserAction.Recover -> { val s = _state.value; ask(UserAction.Ask(s.kind, s.request.ifBlank { s.kind.sampleUtterance }, withActivation = false)) }
        }
    }

    fun showWakeListening() {
        askSeq.incrementAndGet()
        transitionJob?.cancel()
        _state.update {
            it.copy(
                phase = AssistantPhase.Listening("Listening…"),
                cardExpanded = true,
                orbVisualActive = true,
                activationReplayToken = it.activationReplayToken + 1,
                notice = null
            )
        }
    }

    private fun ask(action: UserAction.Ask) {
        val mySeq = askSeq.incrementAndGet()
        transitionJob?.cancel()
        resetSession(action.kind, action)
        val transcript = "“${action.utterance.trim()}”"
        _state.update {
            it.copy(
                phase = AssistantPhase.Listening(transcript),
                kind = action.kind,
                request = action.utterance.trim(),
                cardExpanded = true,
                orbVisualActive = true,
                activationReplayToken = if (action.withActivation) it.activationReplayToken + 1 else it.activationReplayToken,
                notice = null
            )
        }
        transitionJob = scope.launch {
            delay(if (action.withActivation) 1500 else 500)
            if (askSeq.get() != mySeq) return@launch
            _state.update { it.copy(phase = AssistantPhase.Thinking(thinkingLabel(action.kind), transcript)) }
            val live = if (backendConfig.enabled) {
                VoxaBackendClient.ask(backendConfig, action.utterance, action.kind, action.minutes, preferences, userContext)
            } else null
            if (askSeq.get() != mySeq) return@launch
            if (live != null) {
                applyLivePayload(live.payload)
            } else {
                livePayload = null
                delay(700)
            }
            if (askSeq.get() != mySeq) return@launch
            val payload = build(action.kind)
            _state.update { it.copy(kind = payload.kind, phase = AssistantPhase.Speaking(payload.spokenSummary, payload)) }
            delay(500)
            if (askSeq.get() != mySeq) return@launch
            val nextReplyId = replySeq.incrementAndGet()
            _state.update {
                it.copy(
                    kind = payload.kind,
                    phase = AssistantPhase.Presenting(build(payload.kind)),
                    replyId = nextReplyId,
                    orbVisualActive = false,
                    notice = if (backendConfig.enabled && live == null) "Offline or backend unavailable · using local response" else null
                )
            }
        }
    }

    private fun applyLivePayload(p: ResponsePayload) {
        livePayload = p
        when (p) {
            is QuickAnswerPayload -> { answerDetailed = p.detailed; answerExample = p.showExample }
            is PlanPayload -> { planSteps = p.steps; planShortened = p.shortened }
            is ComparisonPayload -> { comparePriority = p.priority }
            is DraftPayload -> { draftTone = p.tone; draftOverride = p.text; draftStage = p.stage }
            is FocusTimerPayload -> { setTimer((p.totalSeconds / 60).coerceAtLeast(1)) }
            is ScreenGuidePayload -> { guideStage = p.stage; guideSelected = p.selected }
            is ClarifyPayload -> { clarifyRequest = p.originalRequest }
            is FallbackTextPayload -> Unit
        }
    }

    private fun resetSession(kind: ResponseKind, action: UserAction.Ask) {
        when (kind) {
            ResponseKind.QUICK_ANSWER -> { answerDetailed = preferences.detailedAnswers; answerExample = false }
            ResponseKind.PLAN -> { planSteps = defaultPlan(); planShortened = false }
            ResponseKind.COMPARISON -> comparePriority = Priority.FASTEST
            ResponseKind.DRAFT -> { draftTone = preferences.draftTone; draftOverride = null; draftStage = DraftStage.EDITING }
            ResponseKind.FOCUS_TIMER -> setTimer(action.minutes ?: preferences.focusMinutes)
            ResponseKind.SCREEN_GUIDE -> { guideStage = GuideStage.NEEDS_CONTEXT; guideSelected = null }
            ResponseKind.CLARIFY -> clarifyRequest = action.utterance.trim().ifBlank { ResponseKind.CLARIFY.sampleUtterance }
        }
    }

    private fun thinkingLabel(kind: ResponseKind) = when (kind) {
        ResponseKind.QUICK_ANSWER -> "Finding a short answer"
        ResponseKind.PLAN -> "Ordering your morning"
        ResponseKind.COMPARISON -> "Weighing both options"
        ResponseKind.DRAFT -> "Drafting · nothing will be sent"
        ResponseKind.FOCUS_TIMER -> "Setting up the timer"
        ResponseKind.SCREEN_GUIDE -> "Checking what I’d need to see"
        ResponseKind.CLARIFY -> "Working out what you mean"
    }

    private fun refresh(notice: String?) {
        val s = _state.value
        val phase = s.phase
        if (phase is AssistantPhase.Presenting || phase is AssistantPhase.Speaking) {
            _state.update { it.copy(phase = AssistantPhase.Presenting(build(s.kind)), notice = notice) }
        }
    }

    // ---- Timer ----
    private fun setTimer(minutes: Int) {
        stopTimer()
        timerTotal = minutes.coerceIn(1, 99) * 60
        timerRemaining = timerTotal
        timerStage = FocusTimerStage.Ready
        timerEndedEarly = false
        timerIsBreak = false
    }

    private fun stopTimer() { timerJob?.cancel(); timerJob = null; if (timerStage == FocusTimerStage.Running) timerStage = FocusTimerStage.Paused }

    private fun toggleTimer() {
        if (timerStage == FocusTimerStage.Running) { stopTimer(); refresh(null); return }
        if (timerStage == FocusTimerStage.Completed) { timerRemaining = timerTotal; timerEndedEarly = false }
        timerStage = FocusTimerStage.Running
        timerJob?.cancel()
        timerJob = scope.launch {
            while (timerRemaining > 0) {
                delay(1000)
                timerRemaining--
                if (timerRemaining == 0) timerStage = FocusTimerStage.Completed
                if (_state.value.kind == ResponseKind.FOCUS_TIMER) refresh(null)
            }
        }
        refresh(null)
    }

    // ---- Payload builders: the designer-authored mapping from intent to component ----
    private fun build(kind: ResponseKind): ResponsePayload = when (kind) {
        ResponseKind.QUICK_ANSWER -> (livePayload as? QuickAnswerPayload)?.copy(
            detailed = answerDetailed,
            showExample = answerExample
        ) ?: QuickAnswerPayload(
            title = "Getting back into focus",
            spokenSummary = "Start small: one task, one short block.",
            meta = ResponseMeta(Confidence.HIGH, ActionRisk.NONE,
                if (preferences.detailedAnswers) "General advice · longer because you chose more detail" else "General advice · not based on your data"),
            answer = "Pick one small task and give it a short, protected block — momentum comes back faster than motivation does.",
            detail = listOf(
                "Write the very next physical step, not the whole task.",
                "Close what you won’t need for the next 15–20 minutes.",
                "When the block ends, stop on purpose and note where to resume."
            ),
            example = "After lunch: “Reply to the two client emails” beats “do email”. Open only those threads, set 15 minutes, stop when it ends.",
            detailed = answerDetailed,
            showExample = answerExample
        )
        ResponseKind.PLAN -> {
            val visible = if (planShortened) planSteps.filter { it.hint == null || it.checked } else planSteps // trims template extras, never what the user added
            val livePlan = livePayload as? PlanPayload
            PlanPayload(
                title = if (planShortened) "The short version" else (livePlan?.title ?: "Your morning, in order"),
                spokenSummary = livePlan?.spokenSummary ?: "${visible.size} steps. Start with the one that needs a clear head.",
                meta = livePlan?.meta ?: ResponseMeta(Confidence.MEDIUM, ActionRisk.LOW, "A starting template · edit anything, nothing is scheduled"),
                steps = visible,
                shortened = planShortened
            )
        }
        ResponseKind.COMPARISON -> {
            val liveComp = livePayload as? ComparisonPayload
            if (liveComp != null && liveComp.options.isNotEmpty()) {
                val best = liveComp.options.maxBy { it.score[comparePriority] ?: 0 }
                liveComp.copy(priority = comparePriority, recommendedId = best.id)
            } else {
                val options = listOf(
                    CompareOption("bus", "Bus", 18, "12 min ride + 6 min wait", "Fare", "Low", mapOf(Priority.FASTEST to 2, Priority.CHEAPEST to 1, Priority.LEAST_EFFORT to 2)),
                    CompareOption("walk", "Walk", 25, "Steady, no waiting", "Free", "Moderate", mapOf(Priority.FASTEST to 1, Priority.CHEAPEST to 2, Priority.LEAST_EFFORT to 1))
                )
                val best = options.maxBy { it.score.getValue(comparePriority) }
                buildComparison(options, best)
            }
        }
        ResponseKind.DRAFT -> DraftPayload(
            title = "Reply to Sam",
            spokenSummary = "Here’s a draft. Change anything before you send it yourself.",
            meta = ResponseMeta(Confidence.HIGH, ActionRisk.NEEDS_CONFIRMATION, "Written from your request · not sent anywhere"),
            recipient = "Sam",
            channelNote = "Not sent · send it as a text, email or WhatsApp; Voxa asks before it sends",
            text = draftOverride ?: when (draftTone) {
                DraftTone.WARM -> "Hey Sam — running about 10 minutes late, sorry! Go ahead and start without me, I’ll catch up."
                DraftTone.BRIEF -> "Running 10 min late. Start without me."
                DraftTone.FORMAL -> "Hi Sam, apologies — I’m running about ten minutes behind. Please feel free to begin, and I’ll join shortly."
            },
            tone = draftTone,
            edited = draftOverride != null,
            stage = draftStage
        )
        ResponseKind.FOCUS_TIMER -> {
            val mins = (timerTotal / 60).coerceAtLeast(1)
            FocusTimerPayload(
                title = if (timerIsBreak) "Short break" else "$mins-minute focus",
                spokenSummary = when (timerStage) {
                    FocusTimerStage.Ready -> "Ready when you are."
                    FocusTimerStage.Running -> "Timer running."
                    FocusTimerStage.Paused -> "Paused."
                    FocusTimerStage.Completed -> if (timerEndedEarly) "Ended early." else "Done. Nice work."
                },
                meta = ResponseMeta(Confidence.HIGH, ActionRisk.LOW, "Runs while Voxa is open · no alarm will sound"),
                totalSeconds = timerTotal,
                remainingSeconds = timerRemaining,
                stage = timerStage,
                endedEarly = timerEndedEarly,
                isBreak = timerIsBreak
            )
        }
        ResponseKind.SCREEN_GUIDE -> ScreenGuidePayload(
            title = "Turn on dark theme",
            spokenSummary = when (guideStage) {
                GuideStage.NEEDS_CONTEXT -> "I’d need to see your screen to point at the right control."
                GuideStage.AMBIGUOUS -> "Two controls could do this. Which one?"
                GuideStage.PREVIEW -> "Here’s where you’d tap. Confirm to continue."
                GuideStage.CONFIRMED -> "Simulated. Nothing was tapped."
                GuideStage.CANCELLED -> "Cancelled. Nothing changed."
            },
            meta = ResponseMeta(
                if (guideStage == GuideStage.NEEDS_CONTEXT) Confidence.LOW else Confidence.MEDIUM,
                ActionRisk.NEEDS_CONFIRMATION,
                "Sample screen · positions are illustrative, not detected"
            ),
            stage = guideStage,
            requiredAccess = "Screen content (Accessibility) to find controls, and your confirmation before any tap",
            candidates = guideTargets,
            selected = guideSelected
        )
        ResponseKind.CLARIFY -> (livePayload as? ClarifyPayload) ?: ClarifyPayload(
            title = "Quick question",
            spokenSummary = "What kind of help would be most useful?",
            meta = ResponseMeta(Confidence.LOW, ActionRisk.NONE, "Asking instead of guessing"),
            originalRequest = clarifyRequest,
            question = "What would help most right now?",
            options = listOf(
                ClarifyOption("Lay out the afternoon", "An editable list of steps", ResponseKind.PLAN, "Plan my afternoon"),
                ClarifyOption("Protect 25 minutes", "Start a focus timer", ResponseKind.FOCUS_TIMER, "Start a 25 minute focus timer"),
                ClarifyOption("Get a message out", "Draft a reply you can edit", ResponseKind.DRAFT, ResponseKind.DRAFT.sampleUtterance)
            )
        )
    }

    private fun buildComparison(options: List<CompareOption>, best: CompareOption) = ComparisonPayload(
        title = "Walk or bus",
        spokenSummary = "For ${comparePriority.label.lowercase()}, ${best.name.lowercase()} wins.",
        meta = ResponseMeta(Confidence.MEDIUM, ActionRisk.NONE, "Using only the times you gave · no live transit data"),
        options = options,
        priority = comparePriority,
        recommendedId = best.id,
        reason = when (comparePriority) {
            Priority.FASTEST -> "About 7 minutes quicker, if the 6-minute wait holds."
            Priority.CHEAPEST -> "Costs nothing and the time is predictable."
            Priority.LEAST_EFFORT -> "Mostly sitting; only the walk to the stop."
        },
        unknowns = "Not known: today’s delays, weather, your fare."
    )

    private fun defaultPlan() = listOf(
        PlanStep("water", "Water and 5 minutes away from the phone", false, hint = "warm-up"),
        PlanStep("deep", "One deep-work block on the hardest task", false),
        PlanStep("inbox", "Inbox: reply only to what blocks others", false),
        PlanStep("walk", "Short walk before the next meeting", false, hint = "reset"),
        PlanStep("review", "Two-minute review: what’s next after lunch", false, hint = "wrap-up")
    )

    private val guideTargets = listOf(
        GuideTarget("display", "Dark theme", "Display › Dark theme", 0.80f, 0.34f),
        GuideTarget("tile", "Dark theme tile", "Quick settings › Dark theme", 0.30f, 0.12f)
    )
}
