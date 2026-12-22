package pl.arekp.deskmate.schedule

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import java.time.*

internal data class Meeting(val key: String, val title: String, val start: Long, val allDay: Boolean) {
    fun description() = "${if (allDay) "Cały dzień" else Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault()).toLocalTime()} $title"
}

internal class Meetings(private val context: Context) {
    val allowed get() = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun query(uri: Uri, columns: Array<String>, where: String? = null, vararg args: String): Cursor {
        if (!allowed) reject("Brak dostępu do kalendarza.")
        return context.contentResolver.query(uri, columns, where, args.takeIf { it.isNotEmpty() }, null)
            ?: reject("Kalendarz niedostępny.")
    }

    fun calendars() = query(Calendars.CONTENT_URI, arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME)).use {
        buildMap { while (it.moveToNext()) put(it.getLong(0), it.getString(1) ?: "Kalendarz") }
    }

    fun day(date: LocalDate, selected: Set<Long>): List<Meeting> {
        if (!allowed) reject("Brak dostępu do kalendarza.")
        if (selected.isEmpty()) reject("Wybierz kalendarz w aplikacji.")
        if (!calendars().keys.containsAll(selected)) reject("Wybrany kalendarz jest niedostępny. Sprawdź wybór.")
        val zone = ZoneId.systemDefault()
        val from = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val until = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val uri = Instances.CONTENT_URI.buildUpon().appendPath("${from - 86400000}")
            .appendPath("${until + 86400000}").build()
        val columns = arrayOf(Instances.CALENDAR_ID, Instances.EVENT_ID, Instances.BEGIN, Instances.END,
            Instances.ALL_DAY, Instances.TITLE, Instances.RRULE, Instances.RDATE, Instances.STATUS)
        val where = "${Instances.CALENDAR_ID} IN (${selected.joinToString()})"
        return query(uri, columns, where).use { c ->
            buildList {
                while (c.moveToNext()) {
                    if (c.getInt(8) == Events.STATUS_CANCELED) continue
                    val all = c.getInt(4) != 0
                    val raw = c.getLong(2)
                    val start = startOfMeeting(raw, all, zone)
                    val end = startOfMeeting(c.getLong(3), all, zone)
                    if (start >= until || maxOf(end, start + 1) <= from) continue
                    val anchor = if (c.isNull(6) && c.isNull(7)) 0L else raw
                    val key = "${c.getLong(0)}:${c.getLong(1)}:$anchor"
                    add(Meeting(key, c.getString(5).orEmpty().take(160), start, all))
                }
            }.sortedBy { it.start }
        }
    }

    // A moved exception retains the original series ID and instance time.
    fun resolve(key: String, selected: Set<Long>): Long? {
        val (calendar, event, anchor) = key.split(':').map { it.toLong() }
        if (calendar !in selected) return null
        val where = if (anchor == 0L) "${Events._ID} = ?" else
            "${Events.ORIGINAL_ID} = ? AND ${Events.ORIGINAL_INSTANCE_TIME} = ?"
        val args = if (anchor == 0L) arrayOf("$event") else arrayOf("$event", "$anchor")
        query(Events.CONTENT_URI, arrayOf(Events.DTSTART, Events.ALL_DAY, Events.STATUS, Events.DELETED),
            "${Events.CALENDAR_ID} = ? AND $where", "$calendar", *args).use { c ->
            if (c.moveToFirst()) {
                if (c.getInt(2) == Events.STATUS_CANCELED || c.getInt(3) != 0) return null
                return startOfMeeting(c.getLong(0), c.getInt(1) != 0, ZoneId.systemDefault())
            }
        }
        if (anchor == 0L) return null
        val uri = Instances.CONTENT_URI.buildUpon().appendPath("$anchor").appendPath("${anchor + 1}").build()
        return query(uri, arrayOf(Instances.ALL_DAY, Instances.STATUS),
            "${Instances.CALENDAR_ID}=? AND ${Instances.EVENT_ID}=? AND ${Instances.BEGIN}=?",
            "$calendar", "$event", "$anchor").use { c ->
            if (!c.moveToFirst() || c.getInt(1) == Events.STATUS_CANCELED) null
            else startOfMeeting(anchor, c.getInt(0) != 0, ZoneId.systemDefault())
        }
    }
}
