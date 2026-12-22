package pl.arekp.deskmate.personal

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

internal enum class Kind(val label: String) {
    FACT("Fakt"), NOTE("Notatka"), JOURNAL("Dziennik"), HOBBY("Hobby"), EVENT("Rocznica")
}

internal data class Entry(
    val kind: Kind, val title: String, val text: String, val created: Long,
    val changed: Long = created, val source: String = "ekran",
    val id: String = UUID.randomUUID().toString()
) {
    val expiry get() = if (kind == Kind.JOURNAL) created + 30L * 86_400_000 else Long.MAX_VALUE
    fun date(zone: ZoneId) = Instant.ofEpochMilli(created).atZone(zone).toLocalDate()

    fun json(): JSONObject = JSONObject().put("kind", kind.name).put("title", title)
        .put("text", text).put("created", created).put("changed", changed).put("source", source)

    companion object {
        fun read(id: String, o: JSONObject) = Entry(
            Kind.valueOf(o.getString("kind")), o.getString("title"), o.getString("text"),
            o.getLong("created"), o.getLong("changed"), o.getString("source"), id
        )

        fun journal(enabled: Boolean, role: String, text: String, session: String, turn: Long, now: Long): Entry? {
            if (!enabled || role !in setOf("user", "assistant", "model") || text.isBlank() || text.length > 32000) return null
            return Entry(Kind.JOURNAL, role, text, now, source = "$session:$turn")
        }
    }
}

internal fun List<Entry>.search(kind: Kind, query: String, cloud: Boolean): String {
    if (!cloud) return "Wyniki tylko na telefonie w „Co pamiętam”."
    require(query.isNotBlank() && kind in setOf(Kind.NOTE, Kind.FACT))
    val results = filter { it.kind == kind && (it.title.contains(query, true) || it.text.contains(query, true)) }
        .sortedByDescending { it.changed }.take(5)
    return JSONArray(results.map {
        JSONObject().put("id", it.id).put("title", it.title).put("text", it.text.take(500))
    }).toString()
}

internal fun validEvent(value: String) = runCatching { MonthDay.parse("--$value") }.isSuccess

/** Rezerwacja razem z ustawieniami w tej samej transakcji co odczyt źródeł. */
internal fun JSONObject.reserve(now: ZonedDateTime, entries: () -> List<Entry>): String? {
    if (!optBoolean("proactive") || optBoolean("focus")) return null
    val from = optInt("from", 22)
    val to = optInt("to", 8)
    if (if (from > to) now.hour >= from || now.hour < to else now.hour in from until to) return null
    val today = now.toLocalDate()
    val last = optString("day")
    if (last.isNotEmpty() && LocalDate.parse(last) > today) return null
    val used = if (last == today.toString()) getJSONArray("used") else JSONArray()
    if (used.length() >= optInt("limit", 1)) return null
    val available = entries().filter { entry -> (0 until used.length()).none { used.getString(it) == entry.id } }
    val previous = today.minusYears(1)
    val entry = available.firstOrNull { it.kind == Kind.EVENT && "--${it.text}" == MonthDay.from(today).toString() }
        ?: available.firstOrNull {
            it.kind == Kind.NOTE && it.date(now.zone) == previous && previous.plusYears(1) == today
        }
        ?: available.firstOrNull { it.kind == Kind.HOBBY } ?: return null
    put("day", today.toString()).put("used", used.put(entry.id))
    return when (entry.kind) {
        Kind.EVENT -> "Dziś świętujemy: ${entry.title}!"
        Kind.NOTE -> "Rok temu w notatce „${entry.title}”: ${entry.text.take(180)}"
        else -> "Może czas na ${entry.title}?"
    }
}
