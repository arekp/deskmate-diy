package pl.arekp.deskmate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.arekp.deskmate.voice.wake.WakeModel
import java.io.File

class WakeModelTest {

    @Test
    fun tinyNetwork_matchesHandComputation() {
        // 2 wejścia → 2 neurony ReLU → 1 wyjście (sigmoid)
        val json = """{"name":"t","threshold":0.5,"min_frames":1,
            "mean":[1,0],"scale":[2,1],
            "layers":[{"w":[[1,-1],[2,0.5]],"b":[0,0.1],"act":"relu"},{"w":[[1],[-2]],"b":[0.2],"act":"none"}]}"""
        val m = WakeModel.fromJson(json)
        // x = [(3-1)/2, 1] = [1, 1]; h = relu([1+2, -1+0.5+0.1]) = [3, 0]; out = 3 - 0 + 0.2 = 3.2
        val expected = (1.0 / (1.0 + Math.exp(-3.2))).toFloat()
        assertEquals(expected, m.score(floatArrayOf(3f, 1f)), 1e-5f)
        assertEquals(2, m.inputSize)
    }

    @Test
    fun trainedModel_reproducesPythonScore() {
        // Plik z treningu (tools/wakeword/train.py) zawiera przykład wejścia i wynik policzony w Pythonie
        val f = File("src/main/assets/wake/slowo_budzace.json")
        if (!f.exists()) return // model jeszcze niewytrenowany
        val text = f.readText()
        val m = WakeModel.fromJson(text)
        val test = org.json.JSONObject(text).optJSONObject("test") ?: return
        val x = test.getJSONArray("input").let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
        assertEquals(16 * 96, m.inputSize)
        assertEquals(test.getDouble("score").toFloat(), m.score(x), 1e-3f)
        assertTrue(m.threshold in 0.05f..0.99f)
    }
}
