package app.voxa.prototype

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure in-memory local acoustic cadence detector for "Hey Voxa" (16 kHz mono PCM frames).
 * Never writes audio to disk, never uploads audio, and never invokes transcription.
 * Note: heuristic envelope/ZCR matcher for prototype fallback; replace with a trained
 * on-device KWS model (e.g. openWakeWord / Porcupine) for production false-accept tuning.
 */
class LocalWakeDetector(
    private val sampleRate: Int = 16_000,
    private val frameSamples: Int = 320 // 20ms @ 16kHz
) {
    private enum class State { IDLE, WORD1, GAP, WORD2 }

    private var state = State.IDLE
    private var stateFrames = 0
    private var cooldownFrames = 0
    var noiseFloor = 180.0
        private set
    var lastRms = 0.0
        private set
    var lastPeak = 0
        private set
    var frameCount = 0L
        private set

    fun reset() {
        state = State.IDLE
        stateFrames = 0
        cooldownFrames = 0
    }

    /** Processes one 20ms PCM-16 frame; returns true exactly once when a two-word wake cadence completes. */
    fun processFrame(samples: ShortArray, count: Int = samples.size): Boolean {
        if (count <= 0) return false
        if (cooldownFrames > 0) {
            cooldownFrames--
            return false
        }

        frameCount++
        var sumSq = 0.0
        var peak = 0
        var zeroCrossings = 0
        var prevSign = samples[0] >= 0
        for (i in 0 until count) {
            val s = samples[i].toInt()
            val absS = abs(s)
            if (absS > peak) peak = absS
            sumSq += s.toDouble() * s.toDouble()
            val sign = samples[i] >= 0
            if (sign != prevSign) {
                zeroCrossings++
                prevSign = sign
            }
        }
        val rms = sqrt(sumSq / count)
        lastRms = rms
        lastPeak = peak
        val zcr = zeroCrossings.toDouble() / count

        // Adaptive noise floor when idle and quiet.
        if (state == State.IDLE && rms < noiseFloor * 1.8) {
            noiseFloor = (0.95 * noiseFloor + 0.05 * rms).coerceIn(120.0, 600.0)
        }

        val voiced = rms > maxOf(220.0, noiseFloor * 1.9) && zcr in 0.015..0.55
        stateFrames++

        when (state) {
            State.IDLE -> {
                if (voiced) {
                    state = State.WORD1
                    stateFrames = 1
                }
            }
            State.WORD1 -> {
                if (!voiced) {
                    if (stateFrames in 2..28) {
                        state = State.GAP
                        stateFrames = 1
                    } else {
                        reset()
                    }
                } else if (stateFrames > 30) {
                    reset()
                }
            }
            State.GAP -> {
                if (voiced) {
                    if (stateFrames in 1..18) {
                        state = State.WORD2
                        stateFrames = 1
                    } else {
                        state = State.WORD1
                        stateFrames = 1
                    }
                } else if (stateFrames > 18) {
                    reset()
                }
            }
            State.WORD2 -> {
                if (!voiced) {
                    val matched = stateFrames in 5..38
                    reset()
                    if (matched) {
                        cooldownFrames = 50 // 1s refractory period
                        return true
                    }
                } else if (stateFrames > 40) {
                    reset()
                }
            }
        }
        return false
    }
}
