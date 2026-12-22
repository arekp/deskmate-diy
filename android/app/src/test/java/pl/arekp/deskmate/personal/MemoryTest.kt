package pl.arekp.deskmate.personal

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pl.arekp.deskmate.ai.ToolResult
import java.util.concurrent.Executors
import java.time.ZonedDateTime
import javax.crypto.KeyGenerator

class MemoryTest {
    @Test fun concurrentNoteRetriesShareEncryptedReceiptEvenAfterDeletion() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val receipts = mutableMapOf<String, ByteArray>()
        val notes = mutableListOf<String>()
        val input = JSONObject().put("title", "test").put("text", "private content")
        fun save(id: String, args: JSONObject = input) = synchronized(receipts) {
            val op = WriteOperation(id, "note_save", args)
            op.memoryResult(receipts[id]?.let { openRow(key, id, it) }, {
                assertFalse(it.toString().contains("private content"))
                receipts[id] = seal(key, id, it)
            }) {
                notes.add(args.getString("text"))
                ToolResult.text("Zapisano: ${notes.size}")
            }
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val a = pool.submit<String> { save("a").text }
            val b = pool.submit<String> { save("a").text }
            assertEquals(a.get(), b.get())
            assertEquals(1, notes.size)
            assertTrue(save("a", JSONObject(input.toString()).put("text", "other")).isError)
            assertEquals(1, notes.size)
            notes.clear()
            assertEquals(a.get(), save("a").text)
            assertTrue(notes.isEmpty())
            assertFalse(save("b").isError)
            assertEquals(1, notes.size)
        } finally {
            pool.shutdownNow()
        }
    }

    private val now = ZonedDateTime.parse("2026-12-22T12:00:00+01:00[Europe/Warsaw]")
    private val start = now.toInstant().toEpochMilli()
    private val anniversary = Entry(Kind.EVENT, "Ślub", "12-22", start)
    private val hobby = Entry(Kind.HOBBY, "spacer", "", start)
    private val note = Entry(Kind.NOTE, "Podróż", "espresso", now.minusYears(1).toInstant().toEpochMilli())

    @Test fun journalRequiresConsentAndEditingDoesNotExtendRetention() {
        fun line(role: String, enabled: Boolean = true) = Entry.journal(enabled, role, "tekst", "s", 1, start)
        assertNull(line("user", false))
        assertNull(line("tool"))
        assertNull(line("partial"))
        val edited = line("assistant")!!.copy(changed = start + 1000)
        val atExpiry = now.plusDays(30).toInstant().toEpochMilli()
        assertEquals(listOf(note), listOf(note, edited).filter { it.expiry > atExpiry })
    }

    @Test fun encryptedRecordSurvivesReloadButNotKeyLossOrRowSwap() {
        val generator = KeyGenerator.getInstance("AES")
        val key = generator.generateKey()
        val bytes = seal(key, note.id, note.json())
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("espresso"))
        assertEquals(note, Entry.read(note.id, openRow(key, note.id, bytes)))
        assertTrue(runCatching { openRow(generator.generateKey(), note.id, bytes) }.isFailure)
        assertTrue(runCatching { openRow(key, hobby.id, bytes) }.isFailure)
    }

    @Test fun cloudRestrictsResultsToMatchingKindAndQuery() {
        val entries = listOf(note, note.copy(title = "Inna", text = "herbata"),
            Entry(Kind.FACT, "napój", "espresso sekret", start))
        assertFalse(entries.search(Kind.NOTE, "espresso", false).contains("espresso"))
        val result = JSONArray(entries.search(Kind.NOTE, "ESPRESSO", true))
        assertEquals(1, result.length())
        assertEquals(note.id, result.getJSONObject(0).getString("id"))
    }

    @Test fun quietHoursAndFocusDoNotSpendQuota() {
        val state = JSONObject()
        fun suggest(hour: Int) = state.reserve(now.withHour(hour)) { listOf(hobby) }
        assertNull(suggest(10))
        state.put("proactive", true).put("focus", true)
        assertNull(suggest(10))
        state.put("focus", false)
        assertNull(suggest(22))
        assertNull(suggest(7))
        assertNotNull(suggest(8))
        assertNull(state.reserve(now) { listOf(anniversary) })
        assertNotNull(state.reserve(now.plusDays(1)) { listOf(hobby) })
    }

    @Test fun restartDoesNotRepeatCelebrationAndDeletedNoteCannotResurface() {
        val state = JSONObject().put("proactive", true).put("limit", 3)
        assertTrue(state.reserve(now) { listOf(note, anniversary) }!!.contains("Ślub"))
        val restored = JSONObject(state.toString())
        assertNull(restored.reserve(now) { listOf(anniversary) })
        assertTrue(restored.reserve(now) { listOf(note) }!!.contains("espresso"))
        assertNull(restored.reserve(now.plusDays(1)) { listOf(note, anniversary) })
    }
}
