package pl.arekp.deskmate.schedule

import org.json.JSONObject
import java.time.*
import java.util.UUID

internal class AgendaError(message: String) : Exception(message)
internal fun reject(message: String): Nothing = throw AgendaError(message)

internal fun localInstant(local: String, zone: String, offset: String = ""): Long {
    val time = LocalDateTime.parse(local)
    val offsets = ZoneId.of(zone).rules.getValidOffsets(time)
    if (offsets.isEmpty()) reject("Ta godzina nie istnieje. Wybierz inną.")
    val chosen = if (offset.isEmpty()) offsets.singleOrNull() else offsets.find { it.id == offset }
    return time.toInstant(chosen ?: reject("Wybierz przesunięcie UTC: ${offsets.joinToString()}")).toEpochMilli()
}

internal data class Clocks(val utc: Long, val elapsed: Long, val boot: Int)

internal data class Alarm(
    val label: String, val due: Long, val zone: String,
    val elapsed: Long = -1, val boot: Int = -1,
    val meeting: String = "", val advance: Long = 0,
    val id: String = UUID.randomUUID().toString(), val fired: Boolean = false
) {
    fun timer(seconds: Long, now: Clocks): Alarm {
        if (seconds !in 1L..31_536_000L) reject("Podaj od 1 do 31536000 sekund.")
        return Alarm(label, now.utc + seconds * 1000, zone, now.elapsed + seconds * 1000, now.boot)
    }

    fun reconcile(now: Clocks): Alarm = when {
        fired || elapsed < 0 -> this
        boot != now.boot -> copy(elapsed = now.elapsed + (due - now.utc).coerceAtLeast(0), boot = now.boot)
        else -> copy(due = now.utc + (elapsed - now.elapsed))
    }

    fun moved(start: Long?): Alarm? = start?.let { copy(due = it - advance) }

    fun json(): JSONObject = JSONObject()
        .put("id", id).put("label", label).put("due", due).put("zone", zone)
        .put("elapsed", elapsed).put("boot", boot).put("fired", fired)
        .put("meeting", meeting).put("advance", advance)

    companion object {
        fun read(j: JSONObject) = Alarm(j.getString("label"), j.getLong("due"), j.getString("zone"),
            j.getLong("elapsed"), j.getInt("boot"), j.getString("meeting"), j.getLong("advance"),
            j.getString("id"), j.getBoolean("fired"))
    }
}

internal fun List<Alarm>.settle(now: Clocks, deliver: Boolean): Pair<List<Alarm>, Int> {
    var count = 0
    val updated = map { it.reconcile(now) }.map {
        if (deliver && !it.fired && it.due <= now.utc) {
            count++
            it.copy(fired = true)
        } else it
    }
    return updated to count
}

internal fun startOfMeeting(epoch: Long, allDay: Boolean, zone: ZoneId): Long =
    if (!allDay) epoch else Instant.ofEpochMilli(epoch).atZone(ZoneOffset.UTC)
        .toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
