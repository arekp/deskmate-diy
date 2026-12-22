package pl.arekp.deskmate.personal

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import pl.arekp.deskmate.Privacy
import pl.arekp.deskmate.ai.AssistantTool
import pl.arekp.deskmate.ai.ToolResult
import pl.arekp.deskmate.ai.objectSchema
import java.time.ZonedDateTime
import java.util.UUID

internal data class Change(val old: Entry, val replacement: Entry?)

class Memory(context: Context) {
    private val app = context.applicationContext
    private val lock = app.getSystemService(KeyguardManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val vault by lazy { Vault(app) }
    private val mutex = Mutex()
    private var session by mutableStateOf<String?>(null)
    private var turn = 0L
    private var consent by mutableStateOf(false)
    internal var pending by mutableStateOf<Change?>(null)
    internal var revision by mutableIntStateOf(0)
    internal var failure by mutableStateOf<String?>(null)

    private fun unlocked() = power?.isInteractive == true &&
        lock?.let { !it.isDeviceLocked && !it.isKeyguardLocked } == true
    fun owner() = session != null && unlocked()
    fun cloud() = owner() && consent && !Privacy.active(app)
    private fun allowed() = owner() && !Privacy.active(app)

    internal fun guest() {
        session = null
        consent = false
        pending = null
    }

    internal fun activate() {
        if (unlocked()) session = UUID.randomUUID().toString()
        else failure = "Odblokuj telefon."
    }

    internal suspend fun <T> access(local: Boolean = true, block: Rows.(JSONObject) -> T): T? {
        val current = session ?: return null
        fun permitted() = current == session && owner() && (local || !Privacy.active(app))
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!permitted()) return@withLock null
                try {
                    var share = false
                    val result = vault.transaction { prefs ->
                        val value = block(prefs)
                        check(permitted())
                        share = prefs.optBoolean("cloud")
                        value
                    }
                    if (!permitted()) return@withLock null
                    consent = share
                    failure = null
                    result
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    consent = false
                    failure = "Nie udało się odczytać lub zapisać pamięci. Sprawdź bazę i klucz telefonu."
                    null
                }
            }
        }
    }

    /** Tylko końcowe wypowiedzi user/assistant/model, nigdy wyniki narzędzi. */
    suspend fun journal(role: String, text: String) {
        if (!allowed()) return
        val added = access(local = false) { prefs ->
            val entry = Entry.journal(prefs.optBoolean("journal"), role, text, session ?: return@access false,
                ++turn, System.currentTimeMillis()) ?: return@access false
            save(entry)
            true
        }
        if (added == true) revision++
    }

    /** Wywołuj tylko poza rozmową. Zwrócenie tekstu zużywa dzienny limit. */
    suspend fun suggestion(): String? {
        if (!allowed()) return null
        return access(local = false) { prefs ->
            prefs.reserve(ZonedDateTime.now()) { entries() }
        }?.takeIf { allowed() }
    }

    @Composable
    fun Panel(onForget: () -> Unit) = MemoryPanel(onForget)

    val tools: List<AssistantTool> = listOf(
        tool("remember", "Tylko na wyraźne „zapamiętaj”. Konflikt potwierdź na telefonie.", "key", "value"),
        tool("recall", "Wyszukaj konkretny fakt.", "query"),
        tool("forget", "Poproś o lokalne usunięcie faktu.", "id"),
        tool("note_save", "Dodaj notatkę lub edytuj istniejącą po id.", "title", "text", "id"),
        tool("note_search", "Wyszukaj notatki po fragmencie.", "query"),
        tool("note_delete", "Poproś o lokalne usunięcie notatki.", "id")
    )

    private fun tool(code: String, help: String, vararg fields: String) = object : AssistantTool {
        override val name = code
        override val description = help
        private val required = fields.filterNot { code == "note_save" && it == "id" }
        override val inputSchema = objectSchema(
            *fields.map { it to JSONObject().put("type", "string") }.toTypedArray(), required = required
        )

        override suspend fun run(input: JSONObject): ToolResult {
            if (!allowed()) return ToolResult.text("Brak dostępu do pamięci.", true)
            if (!required.all(input::has) || input.keys().asSequence().any {
                    val value = input.opt(it) as? String
                    it !in fields || value.isNullOrBlank() || value.length > (if (it in listOf("text", "value")) 16000 else 160)
                }) return ToolResult.text("Nieprawidłowe dane.", true)
            val search = code == "recall" || code == "note_search"
            val result = access(local = false) { prefs ->
                val kind = if (code.startsWith("note_")) Kind.NOTE else Kind.FACT
                val share = prefs.optBoolean("cloud")
                if (search) {
                    val matches = if (share) entries() else emptyList()
                    return@access ToolResult.text(matches.search(kind, input.getString("query").trim(), share))
                }
                val title = input.optString(if (kind == Kind.FACT) "key" else "title").trim()
                val old = entries().firstOrNull {
                    it.kind == kind && if (code == "remember") it.title.equals(title, true)
                    else it.id == input.optString("id")
                }
                if (old == null && input.has("id")) return@access ToolResult.text("Nie znaleziono wpisu.", true)
                val now = System.currentTimeMillis()
                val next = if (code == "forget" || code == "note_delete") null else {
                    val text = input.getString(if (kind == Kind.FACT) "value" else "text")
                    old?.copy(title = title, text = text, changed = now, source = "rozmowa")
                        ?: Entry(kind, title, text, now, source = "rozmowa")
                }
                if (next == null || (old != null && kind == Kind.FACT && old.text != next.text)) {
                    pending = Change(checkNotNull(old), next)
                    ToolResult.text("Nie zmieniono. Potwierdź w „Co pamiętam” na telefonie.", true)
                } else {
                    save(next)
                    ToolResult.text(if (share) "Zapisano: ${next.id}" else "Zapisano lokalnie.")
                }
            } ?: return ToolResult.text("Pamięć niedostępna.", true)
            if (!allowed()) return ToolResult.text("Brak dostępu.", true)
            if (!search) revision++
            if (!cloud() && !result.isError) return ToolResult.text(
                if (search) "Wyniki tylko w „Co pamiętam” na telefonie." else "Zapisano lokalnie."
            )
            return result
        }
    }
}
