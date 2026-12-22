package pl.arekp.deskmate.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.arekp.deskmate.voice.wake.WakeWordDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Nasłuch w spoczynku – jeden mikrofon do trzech rzeczy, wszystko w telefonie:
 *  - wykrywacz głosu (głośność, [BargeInVad]) – gdy [vadEnabled], zgłasza [onSpeech],
 *  - słowo budzące ([WakeWordDetector], gdy jest) – zgłasza [onWake],
 *  - po słowie budzącym zbiera dalszy dźwięk ([takeCapture]), żeby „Alfredzie, jaka pogoda?” powiedziane
 *    jednym tchem dotarło do rozmowy w całości, zanim połączy się Gemini Live.
 * Dźwięk nie jest zapisywany ani wysyłany poza rozmowę, o którą poprosiłeś słowem budzącym.
 */
class AmbientEar(
    private val wake: () -> WakeWordDetector?,
    private val onSpeech: () -> Unit,
    private val onWake: () -> Unit,
    private val onInfo: (key: String, value: String) -> Unit = { _, _ -> },
) {
    @Volatile var vadEnabled = false
    @Volatile var wakeEnabled = true
    @Volatile private var running = false
    @Volatile private var thread: Thread? = null
    private val capture = ArrayList<ByteArray>()
    /** Ostatnie ~1,2 s dźwięku – przy wykryciu głosu początek wypowiedzi już był. */
    private val recent = ArrayDeque<ByteArray>()
    @Volatile private var capturing = false

    val isRunning: Boolean get() = running

    /**
     * Zacznij zbierać dźwięk dla rozmowy, która właśnie się łączy (słowo budzące robi to samo).
     * @param includeRecent dołącz ostatnią ~1,2 s (głos wykryty po początku wypowiedzi)
     */
    fun startCapture(includeRecent: Boolean) = synchronized(capture) {
        capture.clear()
        if (includeRecent) capture.addAll(recent)
        capturing = true
    }

    /** Dźwięk zebrany od słowa budzącego (PCM 16 kHz, po 80 ms) – oddaje i kończy zbieranie. */
    fun takeCapture(): List<ByteArray> = synchronized(capture) {
        capturing = false
        capture.toList().also { capture.clear() }
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO sprawdza MainActivity
    fun start() {
        if (running || thread?.isAlive == true) return
        synchronized(capture) { capturing = false; capture.clear(); recent.clear() }
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate / 2),
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull() ?: run {
            onInfo("Nasłuch", "mikrofon niedostępny")
            return
        }
        val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true } else null
        running = true
        thread = Thread({
            var detector = if (wakeEnabled) wake() else null
            var detectorTriedAt = SystemClock.uptimeMillis()
            detector?.reset()
            val vad = BargeInVad()
            val frame = ShortArray(WakeWordDetector.CHUNK) // 80 ms
            val boosted = ShortArray(WakeWordDetector.CHUNK)
            val agc = WakeGain()
            var lastInfo = 0L
            var lastFire = 0L
            var feedErrors = 0
            // Diagnostyka: najwyższy wynik słowa budzącego w każdej wypowiedzi (do logów – dobór progu)
            var burstMax = 0f
            var burstPeakDb = -120f
            var burstFrames = 0
            var quietFrames = 0
            try {
                if (!running) return@Thread
                record.startRecording()
                while (running) {
                    val n = record.read(frame, 0, frame.size)
                    if (n <= 0) continue
                    val now = SystemClock.uptimeMillis()
                    // Wykrywacz głosu liczy na ramki po 20 ms
                    var loudest = -120f
                    for (part in 0 until 4) {
                        val from = part * n / 4
                        val to = (part + 1) * n / 4
                        if (to <= from) continue
                        var sum = 0.0
                        for (i in from until to) sum += frame[i].toDouble() * frame[i]
                        val db = (20 * log10(sqrt(sum / (to - from)) / 32768.0 + 1e-9)).toFloat()
                        loudest = maxOf(loudest, db)
                        if (vad.update(now - (3 - part) * 20L, db) && vadEnabled && now - lastFire > REARM_MS) {
                            lastFire = now
                            onSpeech()
                        }
                    }
                    val bytes = toBytes(frame, n)
                    synchronized(capture) {
                        if (capturing && capture.size < MAX_CAPTURE_CHUNKS) capture += bytes
                        recent.addLast(bytes)
                        while (recent.size > RECENT_CHUNKS) recent.removeFirst()
                    }
                    if (detector == null && wakeEnabled && now - detectorTriedAt > RETRY_WAKE_MS) {
                        // np. moduł TFLite w Usługach Google Play jeszcze się pobierał – spróbuj ponownie
                        detectorTriedAt = now
                        detector = wake()
                        detector?.reset()
                    }
                    val det = detector
                    if (det != null && wakeEnabled && !capturing) {
                        // Cichy mikrofon (1–2 m od telefonu) podciągamy do poziomu, na którym model był uczony
                        val gain = agc.update(loudest)
                        for (i in 0 until n) boosted[i] = (frame[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
                        val fired = try {
                            det.feed(boosted, n, now)
                        } catch (e: Exception) {
                            feedErrors++
                            if (feedErrors == 1 || feedErrors % 500 == 0) {
                                pl.arekp.deskmate.DiagLog.e(TAG, "Słowo budzące: błąd analizy (×$feedErrors)", e)
                                onInfo("Słowo budzące", "błąd: ${e.message ?: e.javaClass.simpleName}")
                            }
                            false
                        }
                        // wypowiedź = ramki głośniejsze niż szum; po 1 s ciszy zapis do logów
                        if (loudest > SPEECH_DB) {
                            burstFrames++
                            quietFrames = 0
                            burstMax = maxOf(burstMax, det.lastScore)
                            burstPeakDb = maxOf(burstPeakDb, loudest)
                        } else if (burstFrames > 0 && ++quietFrames > 12) {
                            if (burstFrames >= 4) {
                                pl.arekp.deskmate.DiagLog.i(
                                    TAG,
                                    String.format(
                                        Locale.ROOT, "Wypowiedź %.1f s: słowo budzące maks. %.2f (próg %.2f), głośność %.0f dB, wzmocnienie ×%.1f",
                                        burstFrames * 0.08f, burstMax, det.model.threshold, burstPeakDb, gain,
                                    ),
                                )
                            }
                            burstFrames = 0
                            burstMax = 0f
                            burstPeakDb = -120f
                        }
                        if (fired) {
                            synchronized(capture) { capture.clear(); capturing = true }
                            onWake()
                        }
                    }
                    if (now - lastInfo > 500) {
                        lastInfo = now
                        onInfo(
                            "Nasłuch",
                            String.format(Locale.ROOT, "%.0f dB", loudest) +
                                (detector?.let { String.format(Locale.ROOT, ", słowo budzące %.2f/%.2f ×%.1f", it.lastScore, it.model.threshold, agc.gain) }
                                    ?: ", bez słowa budzącego"),
                        )
                    }
                }
            } catch (e: Exception) {
                pl.arekp.deskmate.DiagLog.w(TAG, "Nasłuch", e)
            } finally {
                running = false
                runCatching { record.stop() }
                ns?.release()
                record.release()
                synchronized(capture) { capturing = false; capture.clear(); recent.clear() }
            }
        }, "ambient-ear").apply { start() }
    }

    fun requestStop() {
        running = false
    }

    suspend fun stop() {
        running = false
        val t = thread ?: return
        withContext(Dispatchers.IO) { t.join(500) }
    }

    private fun toBytes(s: ShortArray, n: Int): ByteArray {
        val b = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.asShortBuffer().put(s, 0, n)
        return b.array()
    }

    private companion object {
        const val TAG = "AmbientEar"
        const val REARM_MS = 2_000L
        const val MAX_CAPTURE_CHUNKS = 100 // 8 s
        const val RECENT_CHUNKS = 15       // 1,2 s
        const val RETRY_WAKE_MS = 60_000L
        const val SPEECH_DB = -45f
    }
}

/**
 * Wolna automatyczna regulacja wzmocnienia dla słowa budzącego: głośniejsze fragmenty (mowa) mają mieć
 * najgłośniejsze ramki ok. −18 dBFS (RMS) – jak w nagraniach treningowych. Wzmocnienie rośnie powoli (≤ +24 dB), spada szybko,
 * a w ciszy się nie zmienia (żeby nie pompować szumu).
 */
internal class WakeGain {
    var gain = 1f
        private set
    private var peakDb = -30f

    /** [frameDb] – najgłośniejsza ramka 20 ms w tym kawałku 80 ms (dBFS, przed wzmocnieniem). */
    fun update(frameDb: Float): Float {
        if (frameDb > SPEECH_FLOOR_DB) {
            // szczyt mowy: szybko w górę, powoli w dół
            peakDb = if (frameDb > peakDb) peakDb + (frameDb - peakDb) * 0.5f else peakDb + (frameDb - peakDb) * 0.02f
            val wantedDb = (TARGET_DB - peakDb).coerceIn(0f, MAX_GAIN_DB)
            val current = 20f * kotlin.math.log10(gain)
            val next = if (wantedDb < current) wantedDb else current + (wantedDb - current) * 0.05f
            gain = Math.pow(10.0, next / 20.0).toFloat()
        }
        return gain
    }

    companion object {
        const val TARGET_DB = -18f // RMS najgłośniejszych ramek 20 ms mowy w nagraniach treningowych
        const val MAX_GAIN_DB = 24f
        const val SPEECH_FLOOR_DB = -50f
    }
}

