package app.voxa.prototype

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeSpeechPlayer(override var isReady: Boolean = true) : SpeechPlayer {
    var currentListener: SpeechPlayer.Listener? = null
    val spoken = mutableListOf<Pair<String, String>>()
    var stopCount = 0
    var shutdownCount = 0
    var failNextSpeak = false

    override fun setListener(listener: SpeechPlayer.Listener?) {
        currentListener = listener
    }

    override fun speak(utteranceId: String, text: String): Boolean {
        if (!isReady || failNextSpeak) {
            failNextSpeak = false
            return false
        }
        spoken += utteranceId to text
        return true
    }

    override fun stop() {
        stopCount++
    }

    override fun shutdown() {
        shutdownCount++
    }
}

class SpeechPlaybackTest {
    private val meta = ResponseMeta(Confidence.HIGH, ActionRisk.NONE, "Card metadata should not be spoken")

    private fun quick(title: String, summary: String, answer: String) = QuickAnswerPayload(
        title = title,
        spokenSummary = summary,
        meta = meta,
        answer = answer,
        detail = emptyList(),
        example = "",
        detailed = false,
        showExample = false
    )

    @Test
    fun `speaks conversational LLM summary when present and falls back when blank or raw JSON`() {
        val withSummary = quick("Focus", "Right there to help you lock in for 10 minutes!", "Longer text.")
        assertEquals("Right there to help you lock in for 10 minutes!", SpeechText.fromPayload(withSummary))

        val noSummaryPlan = PlanPayload(
            title = "Morning plan",
            spokenSummary = "",
            meta = meta,
            steps = listOf(
                PlanStep("1", "Pick your top priority", checked = false),
                PlanStep("2", "Mute notifications for 20 minutes", checked = false)
            ),
            shortened = false
        )
        val spokenPlan = SpeechText.fromPayload(noSummaryPlan)!!
        assertTrue(spokenPlan.contains("pick your top priority"))

        val rawJson = quick("Bad", "{\"kind\":\"QUICK_ANSWER\"}", "{\"raw\":true}")
        assertNull(SpeechText.fromPayload(rawJson))
    }

    @Test
    fun `speaks once per replyId, interrupts with newer reply, and never replays on refinement`() {
        val player = FakeSpeechPlayer(isReady = true)
        val coord = SpeechPlaybackCoordinator(player)
        val p1 = quick("A", "First summary.", "First.")
        val p1Refined = p1.copy(detailed = true)
        val p2 = quick("B", "Second summary.", "Second.")

        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p1), replyId = 1L))
        // In-place refinement keeps replyId=1L -> must NOT replay.
        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p1Refined), replyId = 1L))
        assertEquals(1, player.spoken.size)
        assertEquals("First summary.", player.spoken[0].second)

        // New completed reply -> unique utteranceId, replaces old audio.
        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p2), replyId = 2L))
        assertEquals(2, player.spoken.size)
        assertTrue(player.spoken[0].first != player.spoken[1].first)
        assertEquals("Second summary.", player.spoken[1].second)
    }

    @Test
    fun `retains only latest reply while initializing and clears on overlay close`() {
        val player = FakeSpeechPlayer(isReady = false)
        val coord = SpeechPlaybackCoordinator(player)
        val p1 = quick("A", "Older pending.", "Older.")
        val p2 = quick("B", "Latest pending.", "Latest.")

        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p1), replyId = 1L))
        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p2), replyId = 2L))
        assertTrue(player.spoken.isEmpty())

        player.isReady = true
        coord.onReady()
        assertEquals(1, player.spoken.size)
        assertEquals("Latest pending.", player.spoken[0].second)

        // Closing overlay stops playback and clears pending replies.
        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Idle))
        assertEquals(1, player.stopCount)

        // Rotation preserves initialSpokenReplyId -> never replays replyId 2.
        val afterRotation = SpeechPlaybackCoordinator(player, initialSpokenReplyId = coord.lastRequestedReplyId)
        afterRotation.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p2), replyId = 2L))
        assertEquals(1, player.spoken.size)
    }

    @Test
    fun `ignores stale callbacks and handles speak failure gracefully`() {
        val player = FakeSpeechPlayer(isReady = true)
        val coord = SpeechPlaybackCoordinator(player)
        val p1 = quick("A", "Hello.", "Hello.")

        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p1), replyId = 1L))
        val id1 = player.spoken[0].first
        coord.onDone("stale_id_0")
        player.failNextSpeak = true
        val p2 = quick("B", "Fail gracefully.", "Fail.")
        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p2), replyId = 2L))
        // Only p1 succeeded; p2 failed without crashing.
        assertEquals(1, player.spoken.size)
        assertFalse(id1.isEmpty())
    }

    @Test
    fun `fallback speech player retries on Android TTS when primary errors`() {
        val primary = FakeSpeechPlayer(isReady = true)
        val fallback = FakeSpeechPlayer(isReady = true)
        val combined = FallbackSpeechPlayer(primary, fallback)
        val coord = SpeechPlaybackCoordinator(combined)
        val p1 = quick("A", "Hello from Kokoro.", "Hello.")

        coord.onStateChanged(AssistantUiState(phase = AssistantPhase.Presenting(p1), replyId = 1L))
        assertEquals(1, primary.spoken.size)
        val uid = primary.spoken[0].first
        primary.currentListener?.onError(uid, "kokoro_offline")
        assertEquals(1, fallback.spoken.size)
        assertEquals("Hello from Kokoro.", fallback.spoken[0].second)
    }
}
