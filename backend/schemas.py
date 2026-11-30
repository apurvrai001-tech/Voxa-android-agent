from enum import Enum
from typing import Dict, List, Literal, Optional, Union
from pydantic import BaseModel, Field


class ResponseKind(str, Enum):
    QUICK_ANSWER = "QUICK_ANSWER"
    PLAN = "PLAN"
    COMPARISON = "COMPARISON"
    DRAFT = "DRAFT"
    FOCUS_TIMER = "FOCUS_TIMER"
    SCREEN_GUIDE = "SCREEN_GUIDE"
    CLARIFY = "CLARIFY"


class Confidence(str, Enum):
    HIGH = "HIGH"
    MEDIUM = "MEDIUM"
    LOW = "LOW"


class ActionRisk(str, Enum):
    NONE = "NONE"
    LOW = "LOW"
    NEEDS_CONFIRMATION = "NEEDS_CONFIRMATION"


class Priority(str, Enum):
    FASTEST = "FASTEST"
    CHEAPEST = "CHEAPEST"
    LEAST_EFFORT = "LEAST_EFFORT"


class DraftTone(str, Enum):
    WARM = "WARM"
    BRIEF = "BRIEF"
    FORMAL = "FORMAL"


class ResponseMeta(BaseModel):
    confidence: Confidence = Confidence.MEDIUM
    risk: ActionRisk = ActionRisk.NONE
    basis: str = "Open-source model"


class PlanStep(BaseModel):
    id: str
    label: str
    checked: bool = False
    hint: Optional[str] = None


class CompareOption(BaseModel):
    id: str
    name: str
    minutes: int = 15
    minutesNote: str = ""
    cost: str = "Free"
    effort: str = "Low"
    score: Dict[Priority, int] = Field(
        default_factory=lambda: {
            Priority.FASTEST: 5,
            Priority.CHEAPEST: 5,
            Priority.LEAST_EFFORT: 5,
        }
    )


class ClarifyOption(BaseModel):
    label: str
    detail: str
    resolvesTo: ResponseKind
    utterance: str


class GuideTarget(BaseModel):
    id: str
    label: str
    path: str
    anchorX: float = Field(ge=0.0, le=1.0)
    anchorY: float = Field(ge=0.0, le=1.0)


class AgentStep(BaseModel):
    action: Literal["open_app", "tap", "type", "scroll", "back", "search", "wait"]
    target: str = ""
    text: Optional[str] = None
    requiresConfirmation: bool = False


class QuickAnswerData(BaseModel):
    kind: Literal[ResponseKind.QUICK_ANSWER] = ResponseKind.QUICK_ANSWER
    title: str
    spokenSummary: str
    meta: ResponseMeta
    answer: str
    detail: List[str] = Field(default_factory=list)
    example: str = ""
    detailed: bool = False
    showExample: bool = False


class PlanData(BaseModel):
    kind: Literal[ResponseKind.PLAN] = ResponseKind.PLAN
    title: str
    spokenSummary: str
    meta: ResponseMeta
    steps: List[PlanStep]
    shortened: bool = False


class ComparisonData(BaseModel):
    kind: Literal[ResponseKind.COMPARISON] = ResponseKind.COMPARISON
    title: str
    spokenSummary: str
    meta: ResponseMeta
    options: List[CompareOption]
    priority: Priority = Priority.FASTEST
    recommendedId: str
    reason: str
    unknowns: str = "Local factors and personal preferences aren’t included."


class DraftData(BaseModel):
    kind: Literal[ResponseKind.DRAFT] = ResponseKind.DRAFT
    title: str
    spokenSummary: str
    meta: ResponseMeta
    recipient: str = "Recipient"
    channelNote: str = "Unsent draft · review before sending"
    text: str
    tone: DraftTone = DraftTone.WARM


class FocusTimerData(BaseModel):
    kind: Literal[ResponseKind.FOCUS_TIMER] = ResponseKind.FOCUS_TIMER
    title: str
    spokenSummary: str
    meta: ResponseMeta
    totalMinutes: int = Field(default=20, ge=1, le=90)


class ScreenGuideData(BaseModel):
    kind: Literal[ResponseKind.SCREEN_GUIDE] = ResponseKind.SCREEN_GUIDE
    title: str
    spokenSummary: str
    meta: ResponseMeta
    requiredAccess: str = "No screen access active"
    candidates: List[GuideTarget] = Field(default_factory=list)


class ClarifyData(BaseModel):
    kind: Literal[ResponseKind.CLARIFY] = ResponseKind.CLARIFY
    title: str
    spokenSummary: str
    meta: ResponseMeta
    originalRequest: str
    question: str
    options: List[ClarifyOption]


PayloadUnion = Union[
    QuickAnswerData,
    PlanData,
    ComparisonData,
    DraftData,
    FocusTimerData,
    ScreenGuideData,
    ClarifyData,
]


class UserPreferences(BaseModel):
    detailedAnswers: bool = False
    focusMinutes: int = Field(default=20, ge=1, le=90)
    draftTone: DraftTone = DraftTone.WARM
    personalizeFromApps: bool = True


class UserContext(BaseModel):
    """Non-sensitive metadata gathered only from user-connected apps with explicit permission."""

    connectedApps: List[str] = Field(default_factory=list, max_length=16)
    appCategories: List[str] = Field(default_factory=list, max_length=12)
    preferredBrowser: Optional[str] = Field(default=None, max_length=64)
    timeOfDay: Optional[str] = Field(default=None, max_length=24)
    recentKinds: List[str] = Field(default_factory=list, max_length=8)


class AskRequest(BaseModel):
    utterance: str = Field(max_length=1000)
    preferredKind: Optional[ResponseKind] = None
    minutes: Optional[int] = Field(default=None, ge=1, le=90)
    model: str = Field(default="auto", max_length=128)  # "auto", "ensemble", or explicit model tag
    preferences: UserPreferences = Field(default_factory=UserPreferences)
    userContext: Optional[UserContext] = None


class AskResponse(BaseModel):
    provider: str
    modelUsed: str
    latencyMs: int
    payload: PayloadUnion
    agentSteps: List[AgentStep] = Field(default_factory=list)


class RefineRequest(BaseModel):
    utterance: str = Field(max_length=1000)
    kind: ResponseKind
    refinement: str = Field(max_length=256)  # e.g. "detailed", "brief", "shorten", "tone:WARM", "priority:CHEAPEST"
    model: str = Field(default="auto", max_length=128)
    preferences: UserPreferences = Field(default_factory=UserPreferences)
    userContext: Optional[UserContext] = None


class TtsRequest(BaseModel):
    text: str = Field(min_length=1, max_length=500)
    voice: str = Field(default="af_heart", max_length=40)
