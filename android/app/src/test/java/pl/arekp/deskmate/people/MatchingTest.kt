package pl.arekp.deskmate.people

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchingTest {
    private fun sample(x: Float, y: Float) = unitVector(floatArrayOf(x, y))
    private val front = sample(1f, 0f)
    private val reference = template(listOf(front, sample(10f, 1f), sample(10f, -1f)))

    @Test fun rejectsInvalidOrMixedEnrolment() {
        assertThrows(IllegalArgumentException::class.java) { sample(0f, 0f) }
        assertThrows(IllegalArgumentException::class.java) { sample(Float.NaN, 1f) }
        assertThrows(IllegalArgumentException::class.java) { template(listOf(front, front)) }
        assertThrows(IllegalArgumentException::class.java) {
            template(listOf(front, front, sample(0f, 1f)))
        }
    }

    @Test fun heldOutSyntheticProbesRequireThreeMatchesAndRespectCooldown() {
        val gate = MatchGate()
        val probe = sample(5f, 1f)
        assertFalse(gate.accept(reference, probe, 0))
        assertFalse(gate.accept(reference, probe, 600))
        assertTrue(gate.accept(reference, probe, 1200))
        for (i in 3..8) assertFalse(gate.accept(reference, probe, i * 600L))
        assertFalse(gate.accept(reference, probe, 302000))
        assertFalse(gate.accept(reference, probe, 302600))
        assertTrue(gate.accept(reference, probe, 303200))
    }

    @Test fun uncertainProbeMultipleFacesAndLongGapBreakStreak() {
        val gate = MatchGate()
        fun reject(at: Long, probe: FloatArray = front) = assertFalse(gate.accept(reference, probe, at))
        reject(0)
        reject(600)
        reject(1200, sample(2f, 1f))
        reject(1800)
        reject(2400)
        gate.interrupt()
        reject(3000)
        reject(3600)
        reject(6000)
        reject(6600)
        assertTrue(gate.accept(reference, front, 7200))
    }
}
