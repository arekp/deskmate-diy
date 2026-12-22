package pl.arekp.deskmate.schedule

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pl.arekp.deskmate.personal.WriteOperation
import java.time.Instant
import java.time.ZoneId

class DeadlinesTest {
    private val zone = "Europe/Warsaw"
    private val start = Clocks(100000, 5000, 1)
    private val alarm = Alarm("test", 110000, zone)

    @Test fun restartBeforeRegistrationKeepsDeadlineAndDoesNotResurrectCancelledTimer() {
        val args = JSONObject().put("seconds", 10)
        val op = WriteOperation("one", "set_timer", args)
        val state = Schedule.read(JSONObject("""{"alarms":[],"selected":[]}"""))
        val timer = alarm.timer(10, start)
        state.alarms.add(timer)
        state.prepare(op, timer)
        fun restart(s: Schedule) = Schedule.read(JSONObject(s.json().toString()))
        val pending = restart(state)
        assertThrows(AgendaError::class.java) { pending.result(op) }
        val retry = WriteOperation("one", "set_timer", args)
        assertEquals(timer.due, pending.previous(retry)!!.getLong("due"))
        val (active, count) = pending.alarms.settle(Clocks(105000, 10000, 1), true)
        assertEquals(0, count)
        assertEquals(timer, active.single())
        pending.registered(active, true)
        val registered = restart(pending)
        assertTrue(registered.result(retry).startsWith(timer.id))
        assertNull(registered.previous(WriteOperation("two", "set_timer", args)))
        assertThrows(AgendaError::class.java) {
            registered.previous(WriteOperation("one", "set_timer", JSONObject().put("seconds", 20)))
        }
        assertThrows(AgendaError::class.java) {
            registered.previous(WriteOperation("one", "alarm_snooze", args))
        }
        registered.alarms.clear()
        val deleted = restart(registered)
        assertEquals(pending.result(op), deleted.result(retry))
        assertTrue(deleted.alarms.isEmpty())
    }

    @Test fun ambiguousFormLaunchIsNotConfirmedByAlarmRefresh() {
        val op = WriteOperation("form", "calendar_add", JSONObject())
        val state = Schedule()
        state.prepare(op, null).put("form", true)
        val retry = Schedule.read(JSONObject(state.json().toString()))
        retry.registered(emptyList(), true)
        assertNotNull(retry.previous(op))
        assertThrows(AgendaError::class.java) { retry.result(op) }
    }

    @Test fun warsawRequiresAnExplicitChoice() {
        assertThrows(AgendaError::class.java) { localInstant("2026-03-29T02:30", zone) }
        val local = "2026-10-25T02:30"
        assertThrows(AgendaError::class.java) { localInstant(local, zone) }
        assertThrows(AgendaError::class.java) { localInstant(local, zone, "+03:00") }
        assertEquals(3600000L, localInstant(local, zone, "+01:00") - localInstant(local, zone, "+02:00"))
    }

    @Test fun timerIgnoresWallClockJumpAndRestoresFromUtcAfterReboot() {
        val timer = alarm.timer(10, start)
        val jump = Clocks(200000, 6000, 1)
        val adjusted = timer.reconcile(jump)
        assertEquals(209000L, adjusted.due)
        assertEquals(0, listOf(timer).settle(jump, true).second)
        val loaded = Alarm.read(JSONObject(adjusted.json().toString()))
        assertEquals(adjusted, loaded)
        assertEquals(8000L, loaded.reconcile(Clocks(202000, 1000, 2)).elapsed)
        assertEquals(1, listOf(loaded).settle(Clocks(210000, 10, 2), true).second)
    }

    @Test fun cancelSnoozeAndRedelivery() {
        val cancelled = alarm.timer(3, start)
        val other = alarm.timer(4, start)
        val remaining = listOf(cancelled, other) - cancelled
        val now = Clocks(115000, 20000, 1)
        val (fired, count) = remaining.settle(now, true)
        assertEquals(1, count)
        assertEquals(0, fired.settle(now, true).second)
        val snoozed = fired.single().timer(20, now)
        assertNotEquals(other.id, snoozed.id)
        assertFalse(snoozed.fired)
        assertEquals(135000L, snoozed.due)
        assertThrows(AgendaError::class.java) { snoozed.timer(0, now) }
    }

    @Test fun overdueBatchWaitsForNotificationAccess() {
        val late = Clocks(120000, 100, 2)
        val (waiting, count) = listOf(alarm, alarm.timer(5, start)).settle(late, false)
        assertEquals(0, count)
        assertEquals(2, waiting.settle(late, true).second)
    }

    @Test fun allDayUsesLocalMidnightAndEventChangesKeepLeadTime() {
        val day = Instant.parse("2026-03-30T00:00:00Z").toEpochMilli()
        val midnight = startOfMeeting(day, true, ZoneId.of(zone))
        assertEquals(day - 7200000L, midnight)
        val meeting = alarm.copy(meeting = "5:7:0", advance = 600000)
        assertEquals(midnight - 600000, meeting.moved(midnight)!!.due)
        assertNull(meeting.moved(null))
    }
}
