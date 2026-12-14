package pl.arekp.deskmate.vision

import android.os.SystemClock
import pl.arekp.deskmate.Config
import pl.arekp.deskmate.DeviceProfile
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sign

/**
 * Ruch głowy za człowiekiem – „jak pies”, nie jak serwomechanizm (pomysł z projektu Orbit, MIT).
 *
 *  - **Twarz w pokoju, nie w kadrze.** Kamera jedzie razem z głową, więc kierunek twarzy liczymy jako
 *    rzeczywista poza głowy + odchyłka w kadrze. Rzeczywistą pozę zgłasza firmware (`A pan tilt`,
 *    razem z gestami i mikro-ruchami); bez niej – szacunek z modelu sprężyny firmware.
 *    Dzięki temu gest (kiwnięcie, „oddychanie”) nie wygląda jak ruch człowieka i głowa nie „szuka”.
 *  - **Najpierw oczy, potem głowa.** Małe przesunięcia załatwiają oczy na ekranie; głowa rusza dopiero,
 *    gdy jesteś wyraźnie z boku (histereza: start przy [startPan]/[startTilt], koniec blisko środka).
 *  - **Zgubiony człowiek:** chwilę czeka, patrzy w stronę, w którą wyszedł, wraca, a potem co jakiś
 *    czas spokojnie rozgląda się po pokoju (aż robot zaśnie – to decyduje mózg).
 *
 * Komendy: `L pan tilt ms` (docs/protokol-ble.md); ms = czas dojścia, firmware wygładza ruch sprężyną.
 */
class HeadController(
    private val profile: DeviceProfile,
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    private val send: (String) -> Unit,
) {
    /** Cel głowy (stopnie) – tam, gdzie głowa ma patrzeć. */
    var pan = 0f
        private set
    var tilt = 0f
        private set

    /** Co robi głowa – do paska debug. */
    var mode = Mode.IDLE
        private set

    enum class Mode(val label: String) {
        IDLE("spoczynek"), WATCHING("patrzę na Ciebie"), TURNING("obracam się za Tobą"),
        LOST("patrzę, gdzie poszedłeś"), SCANNING("rozglądam się"),
    }

    // --- Poza głowy -----------------------------------------------------------
    /** Rzeczywista poza z firmware (stopnie) i kiedy przyszła. */
    private var actualPan = 0f
    private var actualTilt = 0f
    private var actualAt = Long.MIN_VALUE / 2
    /** Szacunek pozy, gdy firmware jej nie zgłasza (starsza wersja): model sprężyny. */
    private var estPan = 0f
    private var estTilt = 0f
    private var estAt = clock()
    private var lastMs = TRACK_MS

    // --- Śledzenie ---------------------------------------------------------------
    private var lastSentAt = Long.MIN_VALUE / 2
    // Głowa startuje na środku (firmware: wake → środek), więc nie wysyłamy „L 0 0” na dzień dobry.
    private var lastPan = 0f
    private var lastTilt = 0f
    private var pausedUntil = 0L
    private var turningPan = false
    private var turningTilt = false

    // --- Zgubiony człowiek ---------------------------------------------------------
    private var faceVisible = false
    private var lastFaceAt = Long.MIN_VALUE / 2
    private var lastWorldPan = 0f
    private var lastWorldTilt = 0f
    private var lastX = 0f
    private var plan: ArrayDeque<Move> = ArrayDeque()
    private var lostHandledAt = Long.MIN_VALUE / 2
    private var nextScanAt = Long.MAX_VALUE

    private data class Move(val at: Long, val pan: Float, val tilt: Float, val ms: Int, val mode: Mode)

    /** Wstrzymaj śledzenie (np. na czas gestu, żeby go nie przerwać). */
    fun pauseFor(ms: Long) {
        pausedUntil = clock() + ms
    }

    /** Rzeczywista poza zgłoszona przez firmware (`A pan tilt`). */
    fun onActualPose(pan: Float, tilt: Float) {
        actualPan = pan
        actualTilt = tilt
        actualAt = clock()
    }

    /** Gdzie naprawdę patrzy kamera w tej chwili. */
    fun cameraPose(): Pair<Float, Float> {
        val now = clock()
        advanceEstimate(now)
        return if (now - actualAt < POSE_FRESH_MS) actualPan to actualTilt else estPan to estTilt
    }

    fun onFace(face: FaceObservation) {
        val now = clock()
        if (!face.present) {
            faceVisible = false
            return
        }
        val (camPan, camTilt) = cameraPose()
        val panSign = if (profile.invertPan) -1f else 1f
        val tiltSign = if (profile.invertTilt) -1f else 1f
        val errPan = face.x * profile.cameraHfovDeg / 2f * panSign
        val errTilt = face.y * profile.cameraVfovDeg / 2f * tiltSign
        val worldPan = camPan + errPan
        val worldTilt = camTilt + errTilt

        faceVisible = true
        lastFaceAt = now
        lastWorldPan = worldPan
        lastWorldTilt = worldTilt
        lastX = face.x
        plan.clear()
        nextScanAt = Long.MAX_VALUE
        lostHandledAt = Long.MIN_VALUE / 2
        if (now < pausedUntil) return

        // Daleko (mała twarz) – luźniej; blisko – trzymaj w środku.
        val far = face.size in 0.001f..FAR_FACE_SIZE
        val startPan = if (far) START_PAN_FAR else START_PAN
        val startTilt = if (far) START_TILT_FAR else START_TILT
        // Odchyłka liczona od CELU głowy (nie od chwilowej pozy) – żeby nie wysyłać celu w kółko w trakcie ruchu.
        val offPan = worldPan - pan
        val offTilt = worldTilt - tilt
        if (abs(offPan) > startPan) turningPan = true else if (abs(offPan) < STOP_DEG) turningPan = false
        if (abs(offTilt) > startTilt) turningTilt = true else if (abs(offTilt) < STOP_DEG) turningTilt = false
        if (turningPan) pan = worldPan.coerceIn(Config.PAN_MIN, Config.PAN_MAX)
        if (turningTilt) tilt = worldTilt.coerceIn(Config.TILT_MIN, Config.TILT_MAX)
        mode = if (turningPan || turningTilt) Mode.TURNING else Mode.WATCHING

        val changed = abs(pan - lastPan) > 0.8f || abs(tilt - lastTilt) > 0.8f
        if (changed && now - lastSentAt >= Config.LOOK_INTERVAL_MS) emit(now, TRACK_MS)
    }

    /** Wywoływane regularnie (~10×/s): zachowania, gdy człowieka nie widać. */
    fun tick() {
        val now = clock()
        if (faceVisible || now < pausedUntil) return
        val since = now - lastFaceAt
        if (lastFaceAt < 0 && nextScanAt == Long.MAX_VALUE) {
            // Jeszcze nikogo nie widział – pierwsze rozejrzenie po chwili
            nextScanAt = now + FIRST_SCAN_AFTER_MS
        }
        if (lastFaceAt >= 0 && since > LOST_AFTER_MS && lostHandledAt < lastFaceAt) {
            lostHandledAt = now
            turningPan = false
            turningTilt = false
            val dir = if (abs(lastX) > EXIT_EDGE) sign(lastX) * (if (profile.invertPan) -1f else 1f) else 0f
            if (dir != 0f) {
                // Wyszedł bokiem: spójrz tam, gdzie poszedł, potem wróć
                plan += Move(now, lastWorldPan + dir * LOOK_AFTER_DEG, lastWorldTilt, 600, Mode.LOST)
                plan += Move(now + LOOK_AFTER_HOLD_MS, lastWorldPan, lastWorldTilt, 1500, Mode.IDLE)
            }
            nextScanAt = now + SCAN_AFTER_MS
        }
        if (plan.isEmpty() && now >= nextScanAt) {
            val base = if (lastFaceAt >= 0) lastWorldPan else 0f
            val t = (if (lastFaceAt >= 0) lastWorldTilt else 0f).coerceIn(-5f, 10f)
            var at = now
            for (p in listOf(-SCAN_DEG, SCAN_DEG, base)) {
                plan += Move(at, p.coerceIn(Config.PAN_MIN, Config.PAN_MAX), t, SCAN_MS, Mode.SCANNING)
                at += SCAN_MS + SCAN_HOLD_MS
            }
            nextScanAt = at + SCAN_EVERY_MS
        }
        while (plan.isNotEmpty() && plan.first().at <= now) {
            val m = plan.removeFirst()
            pan = m.pan
            tilt = m.tilt
            mode = m.mode
            emit(now, m.ms)
        }
        if (plan.isEmpty() && mode == Mode.SCANNING && now - lastSentAt > SCAN_MS + SCAN_HOLD_MS) mode = Mode.IDLE
    }

    fun reset() {
        pan = 0f
        tilt = 0f
        lastPan = 0f
        lastTilt = 0f
        turningPan = false
        turningTilt = false
        plan.clear()
        nextScanAt = Long.MAX_VALUE
        mode = Mode.IDLE
    }

    /** Opis kierunku człowieka dla modelu AI (bez zdjęcia): „na wprost”, „po lewej”… */
    fun whereIsPerson(): String {
        val now = clock()
        if (lastFaceAt < 0) return "nie widziałem jeszcze nikogo"
        val side = when {
            lastWorldPan > 20f -> "po prawej stronie robota"
            lastWorldPan < -20f -> "po lewej stronie robota"
            else -> "na wprost robota"
        }
        return if (faceVisible) "widzę Cię $side" else "ostatnio ${(now - lastFaceAt) / 1000} s temu, $side"
    }

    private fun emit(now: Long, ms: Int) {
        advanceEstimate(now)
        lastMs = ms
        send(String.format(Locale.US, "L %.1f %.1f %d", pan, tilt, ms))
        lastSentAt = now
        lastPan = pan
        lastTilt = tilt
    }

    /** Model sprężyny z firmware (FOLLOW_EASING 0.35 / 20 ms, prędkość z czasu ruchu). */
    private fun advanceEstimate(now: Long) {
        val dt = (now - estAt).coerceIn(0, 1000) / 1000f
        estAt = now
        if (dt <= 0f) return
        val dp = pan - estPan
        val dtl = tilt - estTilt
        val dist = kotlin.math.sqrt(dp * dp + dtl * dtl)
        if (dist < 0.05f) { estPan = pan; estTilt = tilt; return }
        val frac = 1f - exp(dt / 0.020f * kotlin.math.ln(1f - FOLLOW_EASING))
        val speed = (dist / (lastMs / 1000f) * 1.8f).coerceIn(15f, 220f)
        val step = min(dist * frac, speed * dt)
        estPan += dp / dist * step
        estTilt += dtl / dist * step
    }

    companion object {
        const val TRACK_MS = 180
        const val FOLLOW_EASING = 0.35f
        const val POSE_FRESH_MS = 1500L
        // Histereza „oczy prowadzą, głowa podąża”
        const val START_PAN = 9f
        const val START_TILT = 7f
        const val START_PAN_FAR = 13f
        const val START_TILT_FAR = 10f
        const val STOP_DEG = 2f
        const val FAR_FACE_SIZE = 0.12f
        // Zgubiony człowiek
        const val LOST_AFTER_MS = 700L
        const val EXIT_EDGE = 0.45f
        const val LOOK_AFTER_DEG = 25f
        const val LOOK_AFTER_HOLD_MS = 3500L
        const val SCAN_AFTER_MS = 9_000L
        const val FIRST_SCAN_AFTER_MS = 5_000L
        const val SCAN_EVERY_MS = 20_000L
        const val SCAN_DEG = 35f
        const val SCAN_MS = 2500
        const val SCAN_HOLD_MS = 1200L
    }
}
