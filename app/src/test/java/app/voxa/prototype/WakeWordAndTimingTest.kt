package app.voxa.prototype

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordAndTimingTest {
    @Test
    fun `silence thresholds match 5s start gap and 6s mid-sentence pause`() {
        assertEquals(5_000L, WakeWordMatcher.INITIAL_START_GAP_MS)
        assertEquals(6_000L, WakeWordMatcher.MID_SENTENCE_PAUSE_MS)
    }

    @Test
    fun `detect matches Hey Voxa standalone and inline commands`() {
        val standalone = WakeWordMatcher.detect("Hey Voxa")
        assertTrue(standalone.matched)
        assertEquals("", standalone.inlineCommand)

        val inline = WakeWordMatcher.detect("Hey Voxa, plan my morning")
        assertTrue(inline.matched)
        assertEquals("plan my morning", inline.inlineCommand)

        val phonetic = WakeWordMatcher.detect("hey boxa open clock")
        assertTrue(phonetic.matched)
        assertEquals("open clock", phonetic.inlineCommand)

        val noHit = WakeWordMatcher.detect("start a 10 minute timer")
        assertFalse(noHit.matched)
    }

    @Test
    fun `local wake detector rejects silence and monologue, triggers once on two-word cadence`() {
        val detector = LocalWakeDetector()
        val silence = ShortArray(320) { 0 }
        val speech = ShortArray(320) { idx -> if (idx % 20 < 10) 1400 else -1400 }

        // Silence never triggers
        repeat(30) { assertFalse(detector.processFrame(silence)) }

        // Continuous monologue (>30 frames) never triggers
        repeat(45) { assertFalse(detector.processFrame(speech)) }
        detector.reset()

        // Two-word "Hey Voxa" cadence: ~160ms word1, ~80ms gap, ~280ms word2, then end silence
        repeat(8) { assertFalse(detector.processFrame(speech)) }
        repeat(4) { assertFalse(detector.processFrame(silence)) }
        repeat(14) { assertFalse(detector.processFrame(speech)) }
        assertTrue(detector.processFrame(silence))
    }
}
