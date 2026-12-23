package com.hymvp.player.caption

import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SpeakerCutSnapTest {
    private val sampleRate = 16000

    private fun audioWithSilence(totalMs: Int, vararg silent: IntRange): FloatArray {
        val n = totalMs * sampleRate / 1000
        return FloatArray(n) { i ->
            if (silent.any { i in it }) 0f
            else (0.35 * sin(2.0 * PI * 220.0 * i / sampleRate)).toFloat()
        }
    }

    @Test
    fun broadPauseBeatsNarrowClosureInsideWord() {
        val cut = 16000
        val narrow = (14000 until 14320)   // 20 ms closure before the cut
        val broad = (17000 until 18920)    // 120 ms sentence pause after the cut
        val audio = audioWithSilence(2000, narrow, broad)
        val snapped = SpeakerCutSnap.snap(audio, cut, 0, audio.size)
        assertTrue("expected a snap result", snapped != null)
        assertTrue("expected the broad pause, got $snapped", snapped!! in broad)
    }

    @Test
    fun candidatesKeepBothNearbyValleysForSpeakerVerification() {
        val cut = 16000
        val narrow = (15200 until 15440)
        val broad = (17300 until 19100)
        val audio = audioWithSilence(2000, narrow, broad)
        val candidates = SpeakerCutSnap.candidates(audio, cut, 0, audio.size, 2)
        assertTrue("expected two candidates, got $candidates", candidates.size == 2)
        assertTrue("narrow valley missing: $candidates", candidates.any { it in narrow })
        assertTrue("broad valley missing: $candidates", candidates.any { it in broad })
    }

    @Test
    fun snapReachesSentencePauseBeyondOld360msRadius() {
        val cut = 16000
        val narrow = (15200 until 15440)   // closure close to the raw cut
        val broad = (21500 until 23300)    // real turn pause ~0.4 s away
        val audio = audioWithSilence(2000, narrow, broad)
        val candidates = SpeakerCutSnap.candidates(audio, cut, 0, audio.size, 2)
        assertTrue("broad pause missing from candidates: $candidates", candidates.any { it in broad })
        val snapped = SpeakerCutSnap.snap(audio, cut, 0, audio.size)
        assertTrue("expected the far sentence pause, got $snapped", snapped != null && snapped in broad)
    }

    @Test
    fun returnsNullWhenThereIsNoEnergyDip() {
        val audio = audioWithSilence(2000)
        assertNull(SpeakerCutSnap.snap(audio, 16000, 0, audio.size))
    }

    @Test
    fun snapIsStableAcrossSmallCutOffsets() {
        val pause = (17000 until 18600)
        val audio = audioWithSilence(2000, pause)
        val a = SpeakerCutSnap.snap(audio, 15000, 0, audio.size)
        val b = SpeakerCutSnap.snap(audio, 16000, 0, audio.size)
        assertTrue("first snap should land in pause: $a", a != null && a in pause)
        assertTrue("second snap should land in pause: $b", b != null && b in pause)
        assertTrue("offset jitter too large: $a vs $b", kotlin.math.abs(a!! - b!!) <= 640)
    }

    @Test
    fun returnsNullForSilentOrTinyInput() {
        assertNull(SpeakerCutSnap.snap(FloatArray(32000), 16000, 0, 32000))
        assertNull(SpeakerCutSnap.snap(FloatArray(100), 50, 0, 100))
    }
}