package pl.arekp.deskmate.ai

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Jedna tura użytkownika, również po przełączeniu z Live na router. */
internal class ToolGate(private val allowed: () -> Boolean) {
    private val lock = Mutex()
    private val completed = mutableMapOf<Pair<String, String>, ToolResult>()

    fun guard(tool: AssistantTool): AssistantTool = object : AssistantTool by tool {
        override suspend fun run(input: JSONObject): ToolResult {
            currentCoroutineContext().ensureActive()
            if (!allowed()) return denied()
            if (tool.name !in writes) return tool.run(input)
            val key = tool.name to input.keys().asSequence().sorted()
                .joinToString(",") { JSONObject().put(it, input.get(it)).toString() }
            return lock.withLock {
                if (!allowed()) return@withLock denied()
                completed[key] ?: tool.run(input).also { if (!it.isError) completed[key] = it }
            }
        }
    }

    private fun denied() = ToolResult.text("Dostęp wstrzymany", isError = true)

    private companion object {
        val writes = setOf("remember", "forget", "note_save", "note_delete", "set_timer",
            "set_reminder", "alarm_cancel", "alarm_snooze", "calendar_alarm", "calendar_add")
    }
}
