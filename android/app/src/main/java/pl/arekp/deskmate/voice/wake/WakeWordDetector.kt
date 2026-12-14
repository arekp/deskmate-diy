package pl.arekp.deskmate.voice.wake

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.tflite.java.TfLite
import org.tensorflow.lite.InterpreterApi
import pl.arekp.deskmate.DiagLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Słowo budzące w telefonie, bez wysyłania dźwięku (pomysł i cechy z openWakeWord / projektu Orbit).
 *
 * Co 80 ms (1280 próbek 16 kHz):
 *  1. melspektrogram ostatnich 1760 próbek (model `melspectrogram.tflite`) → 8 nowych ramek po 32 pasma,
 *  2. „odcisk” dźwięku (`embedding_model.tflite`) z ostatnich 76 ramek → 96 liczb,
 *  3. klasyfikator [WakeModel] na ostatnich 16 odciskach → prawdopodobieństwo.
 * Modele TFLite uruchamia środowisko z Usług Google Play (nic nie dokłada do APK).
 *
 * Wołać z jednego wątku (mikrofonu). [create] zwraca null, gdy modeli brak albo TFLite nie wstał –
 * wtedy robot po prostu działa bez słowa budzącego.
 */
class WakeWordDetector private constructor(
    private val mel: InterpreterApi,
    private val embed: InterpreterApi,
    val model: WakeModel,
) {
    private val raw = ShortArray(RAW_KEEP)
    private var rawLen = 0
    private val pending = ShortArray(CHUNK)
    private var pendingLen = 0
    private val melFrames = ArrayDeque<FloatArray>()
    private val embeddings = ArrayDeque<FloatArray>()
    private var above = 0
    private var cooldownUntil = 0L
    private var chunks = 0L

    /** Ostatnie prawdopodobieństwo (do paska debug). */
    @Volatile var lastScore = 0f
        private set

    init {
        repeat(MEL_WINDOW) { melFrames.addLast(FloatArray(32) { 1f }) } // jak w openWakeWord: bufor startowy z jedynek
    }

    /** Dokłada próbki; zwraca true, gdy właśnie padło słowo budzące. */
    fun feed(samples: ShortArray, n: Int, nowMs: Long): Boolean {
        var fired = false
        var i = 0
        while (i < n) {
            val take = minOf(CHUNK - pendingLen, n - i)
            System.arraycopy(samples, i, pending, pendingLen, take)
            pendingLen += take
            i += take
            if (pendingLen == CHUNK) {
                pendingLen = 0
                if (processChunk(nowMs)) fired = true
            }
        }
        return fired
    }

    fun reset() {
        rawLen = 0
        pendingLen = 0
        embeddings.clear()
        above = 0
        melFrames.clear()
        repeat(MEL_WINDOW) { melFrames.addLast(FloatArray(32) { 1f }) }
    }

    private fun processChunk(nowMs: Long): Boolean {
        // bufor surowego dźwięku: ostatnie RAW_KEEP próbek
        if (rawLen + CHUNK > RAW_KEEP) {
            val drop = rawLen + CHUNK - RAW_KEEP
            System.arraycopy(raw, drop, raw, 0, rawLen - drop)
            rawLen -= drop
        }
        System.arraycopy(pending, 0, raw, rawLen, CHUNK)
        rawLen += CHUNK
        chunks++
        if (rawLen < MEL_INPUT) return false

        // 1. melspektrogram ostatnich 1760 próbek
        val input = Array(1) { FloatArray(MEL_INPUT) { k -> raw[rawLen - MEL_INPUT + k].toFloat() } }
        mel.resizeInput(0, intArrayOf(1, MEL_INPUT))
        mel.allocateTensors()
        val shape = mel.getOutputTensor(0).shape() // [1, 1, ramki, 32]
        val frames = shape[shape.size - 2]
        val out = Array(1) { Array(1) { Array(frames) { FloatArray(32) } } }
        mel.run(input, out)
        for (f in out[0][0]) {
            melFrames.addLast(FloatArray(32) { b -> f[b] / 10f + 2f })
            if (melFrames.size > MEL_KEEP) melFrames.removeFirst()
        }
        if (melFrames.size < MEL_WINDOW) return false

        // 2. odcisk z ostatnich 76 ramek
        val start = melFrames.size - MEL_WINDOW
        val embIn = Array(1) { Array(MEL_WINDOW) { r -> Array(32) { c -> floatArrayOf(melFrames[start + r][c]) } } }
        val embOut = Array(1) { Array(1) { Array(1) { FloatArray(96) } } }
        embed.run(embIn, embOut)
        embeddings.addLast(embOut[0][0][0])
        if (embeddings.size > FEATURE_FRAMES) embeddings.removeFirst()
        if (embeddings.size < FEATURE_FRAMES || chunks < WARMUP_CHUNKS) return false

        // 3. klasyfikator
        val features = FloatArray(FEATURE_FRAMES * 96)
        embeddings.forEachIndexed { k, e -> System.arraycopy(e, 0, features, k * 96, 96) }
        val p = model.score(features)
        lastScore = p
        above = if (p >= model.threshold) above + 1 else 0
        if (above >= model.minFrames && nowMs >= cooldownUntil) {
            above = 0
            cooldownUntil = nowMs + COOLDOWN_MS
            return true
        }
        return false
    }

    fun close() {
        runCatching { mel.close() }
        runCatching { embed.close() }
    }

    companion object {
        private const val TAG = "WakeWord"
        const val CHUNK = 1280            // 80 ms
        const val MEL_INPUT = CHUNK + 480 // + 3 × 160 zakładki, jak w openWakeWord
        const val MEL_WINDOW = 76
        const val MEL_KEEP = 120
        const val FEATURE_FRAMES = 16
        const val RAW_KEEP = 4 * CHUNK
        const val WARMUP_CHUNKS = 20      // pierwsze 1,6 s: bufory się zapełniają
        const val COOLDOWN_MS = 2_000L
        const val ASSET_DIR = "wake"
        /** Wagi klasyfikatora dla słowa budzącego (dziś „Alfred” / „Alfredzie”). */
        const val MODEL_FILE = "slowo_budzace.json"

        /** Wczytuje modele z assets/wake; null, gdy czegoś brak (np. model jeszcze niewytrenowany). */
        fun create(context: Context): WakeWordDetector? = try {
            val am = context.assets
            val files = am.list(ASSET_DIR)?.toSet().orEmpty()
            if (!files.containsAll(listOf("melspectrogram.tflite", "embedding_model.tflite", MODEL_FILE))) {
                DiagLog.i(TAG, "Brak modeli słowa budzącego w assets/wake – działam bez niego")
                null
            } else {
                Tasks.await(TfLite.initialize(context), 60, TimeUnit.SECONDS) // 1. raz Usługi Google Play mogą pobierać moduł
                val opts = InterpreterApi.Options().setRuntime(InterpreterApi.Options.TfLiteRuntime.FROM_SYSTEM_ONLY)
                fun load(name: String): ByteBuffer {
                    val bytes = am.open("$ASSET_DIR/$name").use { it.readBytes() }
                    return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also { it.rewind() }
                }
                val model = WakeModel.fromJson(am.open("$ASSET_DIR/$MODEL_FILE").bufferedReader().readText())
                WakeWordDetector(
                    InterpreterApi.create(load("melspectrogram.tflite"), opts),
                    InterpreterApi.create(load("embedding_model.tflite"), opts),
                    model,
                ).also { DiagLog.i(TAG, "Słowo budzące gotowe: ${model.name}, próg ${model.threshold}") }
            }
        } catch (e: Exception) {
            DiagLog.w(TAG, "Słowo budzące niedostępne", e)
            null
        }
    }
}
