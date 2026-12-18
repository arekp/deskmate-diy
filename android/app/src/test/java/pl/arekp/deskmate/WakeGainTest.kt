package pl.arekp.deskmate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.arekp.deskmate.voice.WakeGain

class WakeGainTest {

    @Test
    fun quietSpeech_isSlowlyBoosted_upToLimit() {
        val g = WakeGain()
        repeat(200) { g.update(-42f) } // cicha mowa z daleka
        // cel −18 dB → potrzeba +24 dB (limit)
        assertEquals(24f, 20f * kotlin.math.log10(g.gain), 0.5f)
    }

    @Test
    fun loudSpeech_dropsGainFast_andSilenceKeepsIt() {
        val g = WakeGain()
        repeat(200) { g.update(-40f) }
        val boosted = g.gain
        g.update(-10f) // ktoś mówi głośno tuż przy telefonie
        assertTrue("wzmocnienie spada od razu", g.gain < boosted / 3f)
        val after = g.gain
        repeat(100) { g.update(-80f) } // cisza – bez zmian (nie pompujemy szumu)
        assertEquals(after, g.gain, 1e-6f)
    }

    @Test
    fun normalSpeech_noGain() {
        val g = WakeGain()
        repeat(100) { g.update(-15f) }
        assertEquals(1f, g.gain, 0.01f)
    }
}
