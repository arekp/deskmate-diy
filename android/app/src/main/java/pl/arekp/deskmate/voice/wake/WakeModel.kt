package pl.arekp.deskmate.voice.wake

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp

/**
 * Mały klasyfikator słowa budzącego (perceptron wielowarstwowy) na cechach openWakeWord:
 * 16 kolejnych „odcisków” dźwięku po 96 liczb (ostatnie ~1,3 s) → prawdopodobieństwo, że właśnie padło imię robota („Alfred” / „Alfredzie”).
 *
 * Wagi trenuje `tools/wakeword/train.py` (GitHub Actions) i zapisuje w `assets/wake/slowo_budzace.json`.
 * Czysty Kotlin – bez bibliotek, łatwy do testu (plik zawiera przykład wejścia i oczekiwany wynik).
 */
class WakeModel(
    val name: String,
    /** Próg prawdopodobieństwa (dobrany przy treningu). */
    val threshold: Float,
    /** Ile kolejnych ramek (po 80 ms) musi przekroczyć próg. */
    val minFrames: Int,
    private val mean: FloatArray?,
    private val scale: FloatArray?,
    private val layers: List<Layer>,
) {
    class Layer(val weights: Array<FloatArray>, val bias: FloatArray, val relu: Boolean) {
        val inputs get() = weights.size
        val outputs get() = bias.size
    }

    val inputSize: Int get() = layers.first().inputs

    /** [features] – spłaszczone 16 × 96, od najstarszej ramki. */
    fun score(features: FloatArray): Float {
        require(features.size == inputSize) { "Oczekiwano $inputSize cech, jest ${features.size}" }
        var x = FloatArray(features.size) { i ->
            val m = mean?.get(i) ?: 0f
            val s = scale?.get(i) ?: 1f
            (features[i] - m) / (if (s == 0f) 1f else s)
        }
        for (layer in layers) {
            val out = layer.bias.copyOf()
            for (i in 0 until layer.inputs) {
                val xi = x[i]
                if (xi == 0f) continue
                val row = layer.weights[i]
                for (j in out.indices) out[j] += xi * row[j]
            }
            if (layer.relu) for (j in out.indices) if (out[j] < 0f) out[j] = 0f
            x = out
        }
        return sigmoid(x[0])
    }

    companion object {
        private fun sigmoid(v: Float) = (1.0 / (1.0 + exp(-v.toDouble()))).toFloat()

        private fun floats(a: JSONArray) = FloatArray(a.length()) { a.getDouble(it).toFloat() }

        fun fromJson(text: String): WakeModel {
            val j = JSONObject(text)
            val ls = j.getJSONArray("layers")
            val layers = (0 until ls.length()).map { k ->
                val l = ls.getJSONObject(k)
                val w = l.getJSONArray("w")
                Layer(Array(w.length()) { floats(w.getJSONArray(it)) }, floats(l.getJSONArray("b")), l.optString("act") == "relu")
            }
            return WakeModel(
                name = j.optString("name", "alfred"),
                threshold = j.optDouble("threshold", 0.6).toFloat(),
                minFrames = j.optInt("min_frames", 2),
                mean = j.optJSONArray("mean")?.let(::floats),
                scale = j.optJSONArray("scale")?.let(::floats),
                layers = layers,
            )
        }
    }
}
