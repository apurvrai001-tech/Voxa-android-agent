package app.voxa.prototype

/**
 * Typed contract between Voxa's UI and any assistant event source.
 *
 * Generative UI here means a designer-authored vocabulary: the assistant picks one allowlisted
 * [ResponseKind] and fills its typed payload; the client renders it natively. Nothing executable
 * is generated. A real backend replaces [MockAssistantEngine] by emitting the same
 * [AssistantUiState] and consuming the same [UserAction]s. Unknown or low-confidence input
 * resolves to [ResponseKind.CLARIFY] or [FallbackTextPayload], never a guessed layout.
 */
enum class ResponseKind(val label: String, val sampleUtterance: String) {
    QUICK_ANSWER("Answer", "How do I get back into focus after a break?"),
    PLAN("Plan", "Plan my morning"),
    COMPARISON("Compare", "Walk or bus? The bus is 12 min plus a 6 min wait, walking is 25."),
    DRAFT("Draft", "Draft a reply to Sam saying I’ll be 10 minutes late"),
    FOCUS_TIMER("Timer", "Start a 20 minute focus timer"),
    SCREEN_GUIDE("Guide", "Where do I turn on dark theme here?"),
    CLARIFY("Clarify", "Help me with this afternoon")
}

/** How sure the router is and how costly a wrong action would be. Drives hierarchy and confirmation. */
enum class Confidence { HIGH, MEDIUM, LOW }
enum class ActionRisk { NONE, LOW, NEEDS_CONFIRMATION }

/** Where the content came from; shown quietly so samples are never mistaken for personal data. */
data class ResponseMeta(
    val confidence: Confidence,
    val risk: ActionRisk,
    val basis: String
)

sealed interface ResponsePayload {
    val kind: ResponseKind
    val title: String
    val spokenSummary: String
    val meta: ResponseMeta
}

data class QuickAnswerPayload(
    override val title: String,
    override val spokenSummary: String,
    override val meta: ResponseMeta,
    val answer: String,
    val detail: List<String>,
    val example: String,
    val detailed: Boolean,
    val showExample: Boolean
) : ResponsePayload { override val kind = ResponseKind.QUICK_ANSWER }

data class PlanStep(val id: String, val label: String, val checked: Boolean, val hint: String? = null)

data class PlanPayload(
    override val title: String,
    override val spokenSummary: String,
    override val meta: ResponseMeta,
    val steps: List<PlanStep>,
    val shortened: Boolean
) : ResponsePayload {
    override val kind = ResponseKind.PLAN
    val nextStep: PlanStep? get() = steps.firstOrNull { !it.checked }
}

enum class Priority(val label: String) { FASTEST("Fastest"), CHEAPEST("Cheapest"), LEAST_EFFORT("Least effort") }

data class CompareOption(
    val id: String,
    val name: String,
    val minutes: Int,
    val minutesNote: String,
    val cost: String,
    val effort: String,
    val score: Map<Priority, Int>
)

data class ComparisonPayload(
    override val title: String,
    override val spokenSummary: String,
    override val meta: ResponseMeta,
    val options: List<CompareOption>,
    val priority: Priority,
    val recommendedId: String,
    val reason: String,
    val unknowns: String
) : ResponsePayload { override val kind = ResponseKind.COMPARISON }

enum class DraftTone(val label: String) { WARM("Warm"), BRIEF("Brief"), FORMAL("Formal") }
enum class DraftStage { EDITING, COPIED }

data class DraftPayload(
    override val title: String,
    override val spokenSummary: String,
    override val meta: ResponseMeta,
    val recipient: String,
    val channelNote: String,
    val text: String,
    val tone: DraftTone,
    val edited: Boolean,
    val stage: DraftStage
) : ResponsePayload { override val kind = ResponseKind.DRAFT }

enum class FocusTimerStage { Ready, Running, Paused, Completed }

data class FocusTimerPayload(
    override val title: String,
    override val spokenSummary: String,
    override val meta: ResponseMeta,
    val totalSeconds: Int,
    val remainingSeconds: Int,
    val stage: FocusTimerStage,
    val endedEarly: Boolean,
    val isBreak: Boolean
) : ResponsePayload {
    override val kind = ResponseKind.FOCUS_TIMER
    val isRunning get() = stage == FocusTimerStage.Running
}

enum class GuideStage { NEEDS_CONTEXT, AMBIGUOUS, PREVIEW, CONFIRMED, CANCELLED }

/** A target on a SAMPLE screen. Positions are fractions of the screen; nothing is detected. */
data class GuideTarget(val id: String, val label: String, val path: String, val anchorX: Float, val anchorY: Float)

data class ScreenGuidePayload(
    override val title: String,
    override val spokenSummary: String,
    override val meta: ResponseMeta,
    val stage: GuideStage,
    val requiredAccess: String,
    val candidates: List<GuideTarget>,
    val selected: GuideTarget?
) : ResponsePayload { override val kind = ResponseKind.SCREEN_GUIDE }

data class ClarifyOption(val label: String, val detail: String, val resolvesTo: ResponseKind, val utterance: String)

data class ClarifyPayload(
    override val title: String,
    override val spokenSummary: String,
    override val meta: ResponseMeta,
    val originalRequest: String,
    val question: String,
    val options: List<ClarifyOption>
) : ResponsePayload { override val kind = ResponseKind.CLARIFY }

/** Plain-text fallback when a rich component can't be shown. */
data class FallbackTextPayload(
    override val title: String,
    override val spokenSummary: String,
    override val meta: ResponseMeta,
    val body: String,
    val recoveryLabel: String
) : ResponsePayload { override val kind = ResponseKind.QUICK_ANSWER }

data class AssistantError(val title: String, val message: String, val recoveryLabel: String)

sealed interface AssistantPhase {
    data object Idle : AssistantPhase
    data class Listening(val transcript: String) : AssistantPhase
    data class Thinking(val statusLabel: String, val transcript: String) : AssistantPhase
    data class Speaking(val spokenLine: String, val payload: ResponsePayload) : AssistantPhase
    data class Presenting(val payload: ResponsePayload) : AssistantPhase
    data class Error(val error: AssistantError) : AssistantPhase
    data class Fallback(val payload: FallbackTextPayload) : AssistantPhase
}

data class AssistantUiState(
    val phase: AssistantPhase = AssistantPhase.Idle,
    val kind: ResponseKind = ResponseKind.QUICK_ANSWER,
    val request: String = "",
    val cardExpanded: Boolean = true,
    val orbVisualActive: Boolean = false,
    val activationReplayToken: Int = 0,
    val replyId: Long = 0L,
    /** Short receipt for the last in-place refinement, e.g. "Shortened to 2 steps". */
    val notice: String? = null
)

/** Local, explicit, resettable preferences. Never inferred. */
data class VoxaPreferences(
    val detailedAnswers: Boolean = false,
    val focusMinutes: Int = 20,
    val draftTone: DraftTone = DraftTone.WARM,
    val personalizeFromApps: Boolean = true,
    val wakeWordEnabled: Boolean = false
)

sealed interface UserAction {
    /** A request, typed, chosen or (later) spoken. [minutes] only applies to the timer. */
    data class Ask(val kind: ResponseKind, val utterance: String, val minutes: Int? = null, val withActivation: Boolean = true) : UserAction
    data object Cancel : UserAction
    data object ReplayActivation : UserAction
    data object ExpandCard : UserAction
    data object CollapseCard : UserAction
    data object DismissOverlay : UserAction

    data class SetAnswerDetail(val detailed: Boolean) : UserAction
    data object ToggleAnswerExample : UserAction

    data class TogglePlanStep(val stepId: String) : UserAction
    data class AddPlanStep(val label: String) : UserAction
    data class RemovePlanStep(val stepId: String) : UserAction
    data class ShortenPlan(val shortened: Boolean) : UserAction

    data class SetComparePriority(val priority: Priority) : UserAction

    data class SetDraftTone(val tone: DraftTone) : UserAction
    data class EditDraft(val text: String) : UserAction
    /** Caller already put the text on the clipboard; this records the honest receipt. */
    data object DraftCopied : UserAction

    data class SetFocusDuration(val minutes: Int) : UserAction
    data object ToggleTimerRunning : UserAction
    data object AddFiveMinutes : UserAction
    data object EndTimerEarly : UserAction
    data object StartShortBreak : UserAction
    data object ResetTimer : UserAction

    data object GuideUseSampleScreen : UserAction
    data class GuidePick(val targetId: String) : UserAction
    data object GuideConfirm : UserAction
    data object GuideCancel : UserAction

    data object TriggerSimulatedError : UserAction
    data object TriggerSimulatedFallback : UserAction
    data object Recover : UserAction
}
