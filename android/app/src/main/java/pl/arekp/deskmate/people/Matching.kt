package pl.arekp.deskmate.people

import kotlin.math.sqrt

internal fun unitVector(values: FloatArray): FloatArray {
    val length = sqrt(values.sumOf { it.toDouble() * it })
    require(length.isFinite() && length > 1e-8)
    return FloatArray(values.size) { (values[it] / length).toFloat() }
}

private fun cosine(a: FloatArray, b: FloatArray): Double {
    require(a.size == b.size)
    return a.indices.sumOf { a[it].toDouble() * b[it] }
}

/** Inputs are unit vectors. Reject a mixed enrolment rather than averaging different faces. */
internal fun template(samples: List<FloatArray>): FloatArray {
    require(samples.size == 3)
    require(samples.all { a -> samples.all { b -> cosine(a, b) >= .85 } })
    return unitVector(FloatArray(samples.first().size) { i -> samples.sumOf { it[i].toDouble() }.toFloat() })
}

internal class MatchGate {
    private var hits = 0
    private var last = 0L
    private var nextGreeting = 0L

    fun interrupt() { hits = 0 }

    fun accept(reference: FloatArray, sample: FloatArray, now: Long): Boolean {
        if (now - last !in 350L..1500L) interrupt()
        last = now
        if (now < nextGreeting || cosine(reference, sample) < .90) {
            interrupt()
            return false
        }
        if (++hits < 3) return false
        interrupt()
        nextGreeting = now + 300_000
        return true
    }
}
