package pl.arekp.deskmate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import pl.arekp.deskmate.vision.FaceObservation
import pl.arekp.deskmate.vision.HeadController

class HeadControllerTest {

    private var now = 1_000L
    private val sent = mutableListOf<String>()
    private lateinit var head: HeadController

    @Before
    fun setUp() {
        sent.clear()
        head = HeadController(DeviceProfile.GALAXY_S23, clock = { now }) { sent += it }
    }

    private fun step(face: FaceObservation) {
        head.onFace(face)
        now += Config.LOOK_INTERVAL_MS
    }

    @Test
    fun faceOnTheRight_turnsHeadRight() {
        step(FaceObservation(present = true, x = 0.5f, y = 0f, attentive = true))
        assertTrue("pan powinien wzrosnąć", head.pan > 0f)
        assertEquals(0f, head.tilt, 0.001f)
        assertTrue(sent.single().startsWith("L "))
    }

    @Test
    fun faceAbove_tiltsHeadUp() {
        step(FaceObservation(present = true, x = 0f, y = 0.5f))
        assertTrue(head.tilt > 0f)
    }

    @Test
    fun smallOffset_isInsideDeadzone() {
        step(FaceObservation(present = true, x = 0.02f, y = -0.02f))
        assertEquals(0f, head.pan, 0.001f)
        assertEquals(0f, head.tilt, 0.001f)
    }

    @Test
    fun commandFormat_usesDotDecimalsAndDuration() {
        step(FaceObservation(present = true, x = 1f, y = 0f))
        val parts = sent.single().split(" ")
        assertEquals("L", parts[0])
        assertEquals(4, parts.size)
        assertTrue(parts[1].contains('.') && !parts[1].contains(','))
        assertEquals("180", parts[3])
    }

    @Test
    fun commandsAreRateLimited() {
        val face = FaceObservation(present = true, x = 1f, y = 0f)
        head.onFace(face)
        head.onFace(face) // ten sam moment – bez nowej komendy
        assertEquals(1, sent.size)
        now += Config.LOOK_INTERVAL_MS
        head.onFace(face)
        assertEquals(2, sent.size)
    }

    @Test
    fun panIsClampedToLimits() {
        repeat(100) { step(FaceObservation(present = true, x = 1f, y = -1f)) }
        assertEquals(Config.PAN_MAX, head.pan, 0.001f)
        assertEquals(Config.TILT_MIN, head.tilt, 0.001f)
    }

    @Test
    fun pause_blocksTracking() {
        head.pauseFor(1_000)
        step(FaceObservation(present = true, x = 1f, y = 0f))
        assertTrue(sent.isEmpty())
        now += 1_000
        step(FaceObservation(present = true, x = 1f, y = 0f))
        assertEquals(1, sent.size)
    }

    @Test
    fun noFace_noCommand() {
        step(FaceObservation(present = false))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun reset_returnsToCenter() {
        repeat(5) { step(FaceObservation(present = true, x = 1f, y = 1f)) }
        head.reset()
        assertEquals(0f, head.pan, 0.001f)
        assertEquals(0f, head.tilt, 0.001f)
    }

    // --- „Jak pies”: oczy prowadzą, kamera jedzie z głową, zgubiony człowiek ---

    @Test
    fun smallSideOffset_onlyEyesMove_headWaits() {
        // 0.2 × 36° = 7,2° – poniżej progu startu (9°): głowa stoi, wystarczą oczy
        step(FaceObservation(present = true, x = 0.2f, y = 0f, size = 0.2f))
        assertTrue(sent.isEmpty())
        // 0.3 × 36° = 10,8° – głowa rusza
        step(FaceObservation(present = true, x = 0.3f, y = 0f, size = 0.2f))
        assertEquals(1, sent.size)
        assertEquals(10.8f, head.pan, 0.2f)
    }

    @Test
    fun faceDirectionUsesActualPose_soGestureIsNotTakenForMovement() {
        // Firmware zgłasza, że głowa jest w trakcie kiwnięcia (tilt -10), a twarz w kadrze przesunęła się w górę
        head.onActualPose(0f, -10f)
        // twarz w pokoju się nie ruszyła: w kadrze jest wyżej o tyle, o ile głowa opadła (10° = y 0,357)
        step(FaceObservation(present = true, x = 0f, y = 10f / 28f, size = 0.2f))
        assertTrue("kiwnięcie nie powinno przestawić celu", sent.isEmpty())
        assertEquals(0f, head.tilt, 0.001f)
    }

    @Test
    fun targetIsAbsolute_noDoubleCountingWhileHeadStillMoving() {
        step(FaceObservation(present = true, x = 0.5f, y = 0f, size = 0.2f)) // cel 18°
        // głowa jeszcze jest w drodze (firmware: 6°), twarz w kadrze nadal po prawej o 12°
        head.onActualPose(6f, 0f)
        step(FaceObservation(present = true, x = 12f / 36f, y = 0f, size = 0.2f))
        assertEquals(18f, head.pan, 0.3f) // ten sam punkt w pokoju – bez dokładania
    }

    @Test
    fun lostToTheRight_looksThatWay_thenComesBack() {
        head.onActualPose(0f, 0f)
        step(FaceObservation(present = true, x = 0.8f, y = 0f, size = 0.2f)) // wychodzi prawą stroną
        val seenAt = head.pan
        step(FaceObservation(present = false))
        sent.clear()
        repeat(10) { now += 100; head.tick() } // 1 s bez twarzy
        assertEquals(HeadController.Mode.LOST, head.mode)
        assertTrue("powinien spojrzeć dalej w prawo", head.pan > seenAt + 10f)
        repeat(40) { now += 100; head.tick() }
        assertEquals(seenAt, head.pan, 0.5f)
    }

    @Test
    fun goneForAWhile_scansTheRoom() {
        step(FaceObservation(present = true, x = 0f, y = 0f, size = 0.2f))
        step(FaceObservation(present = false))
        var sawLeft = false
        var sawRight = false
        repeat(200) {
            now += 100
            head.tick()
            if (head.pan <= -30f) sawLeft = true
            if (head.pan >= 30f) sawRight = true
        }
        assertTrue(sawLeft && sawRight)
        assertTrue(sent.any { it.endsWith(" ${HeadController.SCAN_MS}") }) // spokojne, wolne ruchy
    }

    @Test
    fun faceBack_cancelsScanAndTracksAgain() {
        step(FaceObservation(present = true, x = 0f, y = 0f, size = 0.2f))
        step(FaceObservation(present = false))
        repeat(110) { now += 100; head.tick() } // w trakcie rozglądania
        head.onActualPose(head.pan, head.tilt)
        step(FaceObservation(present = true, x = 0f, y = 0f, size = 0.2f))
        val pan = head.pan
        repeat(50) { now += 100; head.tick() }
        assertEquals(pan, head.pan, 0.001f)
        assertTrue(head.mode == HeadController.Mode.WATCHING || head.mode == HeadController.Mode.TURNING)
    }
}
