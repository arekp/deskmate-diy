package pl.arekp.deskmate.ai

import pl.arekp.deskmate.DiagLog
import pl.arekp.deskmate.Config
import pl.arekp.deskmate.ai.llm.ChatMessage
import pl.arekp.deskmate.ai.llm.ChatRequest
import pl.arekp.deskmate.ai.llm.LlmRouter
import pl.arekp.deskmate.ai.llm.ProviderException
import pl.arekp.deskmate.ai.llm.Part
import pl.arekp.deskmate.ai.llm.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Prowadzi rozmowę: historia + pętla narzędzi. Model wybiera [LlmRouter],
 * więc kolejne kroki mogą obsłużyć różni dostawcy – historia jest w formacie wspólnym.
 */
class Assistant(
    private val router: LlmRouter,
    /** Narzędzia pobierane przy każdym pytaniu: wbudowane + z serwerów MCP (mogą dojść w trakcie działania). */
    private val tools: () -> List<AssistantTool>,
    private val onProviderUsed: (String) -> Unit = {},
) {
    suspend fun ask(userText: String, context: List<ChatMessage> = emptyList()): String {
        if (!router.isAnyConfigured()) {
            return "Brak dostępnego modelu. Sprawdź klucze i ograniczenia AI w ustawieniach."
        }
        val history = context.toMutableList()
        history += ChatMessage.user(userText)

        try {
            repeat(Config.MAX_TOOL_ROUNDS) {
                currentCoroutineContext().ensureActive()
                val routed = router.complete(
                    ChatRequest(Config.systemPrompt(), history.toList(), tools().map { it.toSpec() }, Config.MAX_TOKENS),
                )
                onProviderUsed(routed.provider.label)
                val response = routed.response
                history += ChatMessage(Role.ASSISTANT, response.parts.ifEmpty { listOf(Part.Text("…")) })

                if (response.toolCalls.isEmpty()) {
                    return response.text.ifBlank { "Hmm, nie wiem, co powiedzieć." }
                }
                history += ChatMessage(Role.USER, response.toolCalls.map { runTool(it) })
            }
            return "Za dużo kroków – spróbuj zapytać prościej."
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmRouter.AllProvidersFailed) {
            DiagLog.e(TAG, "Brak odpowiedzi: ${e.errors.keys}")
            val why = e.errors.entries.joinToString("; ") { (id, err) ->
                val name = mapOf("gemini" to "Gemini", "openrouter" to "OpenRouter", "claude" to "Claude")[id] ?: id
                "$name – " + ((err as? ProviderException)?.let { router.describe(it) } ?: "błąd")
            }
            return if (why.isBlank()) "Brak dozwolonego modelu obsługującego wymagane funkcje. Sprawdź ustawienia AI."
            else "Żaden model nie odpowiedział. $why. Szczegóły w ustawieniach: Testuj połączenie."
        } catch (e: Exception) {
            DiagLog.e(TAG, "Błąd rozmowy", e)
            return "Nie udało się uzyskać odpowiedzi. Sprawdź stan przed ponowną próbą."
        }
    }

    private suspend fun runTool(call: Part.ToolCall): Part.ToolResult {
        val tool = tools().firstOrNull { it.name == call.name }
            ?: return Part.ToolResult(call.id, call.name, "Nieznane narzędzie", isError = true)
        val t0 = System.currentTimeMillis()
        val result = runCatching { tool.run(call.args) }
            .getOrElse {
                if (it is CancellationException) throw it
                DiagLog.e(TAG, "Narzędzie ${call.name}: ${it.javaClass.simpleName}")
                ToolResult.text("Błąd narzędzia", isError = true)
            }
        DiagLog.i(
            TAG,
            "Narzędzie ${call.name} → ${if (result.isError) "BŁĄD" else "OK"} ${System.currentTimeMillis() - t0} ms",
        )
        return Part.ToolResult(call.id, call.name, result.text, result.images, result.isError)
    }

    private companion object {
        const val TAG = "Assistant"
    }
}
