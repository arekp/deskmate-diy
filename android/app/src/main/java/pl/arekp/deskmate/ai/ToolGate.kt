package pl.arekp.deskmate.ai

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class OperationId(val value: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OperationId>
}

/** Jedna tura użytkownika, również po przełączeniu z Live na router. */
internal class ToolGate(
    private val confirm: suspend (String, String) -> Boolean = { _, _ -> false },
    private val allowed: () -> Boolean,
) {
    val turnId = UUID.randomUUID().toString()
    private val lock = Mutex()
    private val operations = mutableMapOf<String, Pair<String, ToolResult>>()
    private val ids = mutableMapOf<String, String>()
    @Volatile private var closed = false
    @Volatile private var started = 0
    @Volatile private var succeeded = 0
    @Volatile private var failed = 0
    val hasWrites get() = started > 0
    fun close() { closed = true }
    private fun active() = !closed && allowed()

    fun summary(): String = when {
        started > succeeded + failed -> "Potwierdzono: $succeeded. Nie znam wyniku pozostałych działań. Sprawdź stan przed ponowną próbą."
        failed > 0 -> "Wykonano: $succeeded. Nie potwierdzono wykonania: $failed. Sprawdź stan przed ponowną próbą."
        else -> "Wykonano działań: $succeeded. Nie powtarzam polecenia."
    }

    fun guard(tool: AssistantTool, available: () -> Boolean = { true }): AssistantTool = object : AssistantTool by tool {
        override suspend fun run(input: JSONObject): ToolResult {
            currentCoroutineContext().ensureActive()
            if (!active() || !available()) return denied()
            if (tool.name == "look_at_screen") {
                if (!confirm(tool.name, "") || !active() || !available()) return denied()
                return tool.run(input)
            }
            val external = "__" in tool.name
            if (!external && tool.name !in writes) return tool.run(input)
            val key = tool.name + ":" + input.keys().asSequence().sorted()
                .joinToString(",") { JSONObject().put(it, input.get(it)).toString() }
            val supplied = currentCoroutineContext()[OperationId]?.value
            return lock.withLock {
                if (!active() || !available()) return@withLock denied()
                val id = supplied ?: ids.getOrPut(key) { UUID.randomUUID().toString() }
                operations[id]?.let { (original, result) ->
                    return@withLock if (original == key) result else ToolResult.text("Konflikt parametrów operacji.", true)
                }
                if (external && !confirm(tool.name, input.toString())) {
                    return@withLock denied().also { operations[id] = key to it }
                }
                currentCoroutineContext().ensureActive()
                if (!active() || !available()) return@withLock denied()
                started++
                // Zostaje również po anulowaniu lub utracie odpowiedzi.
                operations[id] = key to ToolResult.text("Wynik nieznany. Nie ponawiaj operacji.", true)
                val result = withContext(OperationId(id)) { tool.run(input) }
                if (result.isError) failed++ else succeeded++
                operations[id] = key to result
                if (active() && available()) result else denied()
            }
        }
    }

    private fun denied() = ToolResult.text("Dostęp wstrzymany", isError = true)

    private companion object {
        val writes = setOf("remember", "forget", "note_save", "note_delete", "set_timer",
            "set_reminder", "alarm_cancel", "alarm_snooze", "calendar_alarm", "calendar_add", "media_control")
    }
}
