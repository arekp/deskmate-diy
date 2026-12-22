package pl.arekp.deskmate.schedule

import org.json.JSONArray
import org.json.JSONObject
import pl.arekp.deskmate.personal.WriteOperation

internal const val UNKNOWN = "Nie wiem, czy udało się wykonać polecenie. Sprawdźmy stan przed kolejną próbą."

internal class Schedule(
    val alarms: MutableList<Alarm> = mutableListOf(),
    val selected: MutableSet<Long> = mutableSetOf(),
    val operations: JSONObject = JSONObject()
) {
    fun json(): JSONObject = JSONObject().put("alarms", JSONArray(alarms.map { it.json() }))
        .put("selected", JSONArray(selected)).put("operations", operations)

    fun previous(op: WriteOperation): JSONObject? {
        if (!operations.has(op.id)) return null
        val row = operations.getJSONObject(op.id)
        if (row.getString("hash") != op.fingerprint) reject("Konflikt identyfikatora operacji.")
        return row
    }

    fun prepare(op: WriteOperation, alarm: Alarm?): JSONObject {
        check(previous(op) == null)
        val row = JSONObject().put("hash", op.fingerprint)
        if (alarm != null) row.put("alarm", alarm.id).put("due", alarm.due)
        operations.put(op.id, row)
        return row
    }

    // Dopiero po pomyślnym ustawieniu obu wspólnych PendingIntentów.
    fun registered(upcoming: List<Alarm>, exact: Boolean) {
        val ids = upcoming.mapTo(mutableSetOf()) { it.id }
        for (key in operations.keys()) {
            val row = operations.getJSONObject(key)
            if (row.has("result") || row.has("form")) continue
            val id = row.optString("alarm")
            if (id.isEmpty()) row.put("result", "Usunięto alarm.")
            else if (id in ids) row.put("result", "$id: ${if (exact) "dokładny" else "przybliżony"}")
        }
    }

    fun result(op: WriteOperation): String {
        val row = previous(op) ?: reject(UNKNOWN)
        if (!row.has("result")) reject(UNKNOWN)
        return row.getString("result")
    }

    companion object {
        fun read(json: JSONObject): Schedule {
            val alarms = json.getJSONArray("alarms")
            val ids = json.getJSONArray("selected")
            return Schedule(MutableList(alarms.length()) { Alarm.read(alarms.getJSONObject(it)) },
                MutableList(ids.length()) { ids.getLong(it) }.toMutableSet(),
                if (json.has("operations")) json.getJSONObject("operations") else JSONObject())
        }
    }
}
