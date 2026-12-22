package pl.arekp.deskmate.ai

import pl.arekp.deskmate.Config
import pl.arekp.deskmate.ai.llm.ChatMessage
import pl.arekp.deskmate.ai.llm.Part
import pl.arekp.deskmate.ai.llm.Role
import java.util.UUID

/** Wyłącznie zakończone wymiany tekstowe; bez protokołu narzędzi, zdjęć i audio. */
internal class Conversation(private val now: () -> Long) {
    val conversationId = UUID.randomUUID().toString()
    private val history = mutableListOf<ChatMessage>()
    private var last = now()

    @Synchronized fun expired() = now() - last >= 10 * 60_000L
    @Synchronized fun snapshot() = history.toList()

    @Synchronized fun record(question: String, answer: String) {
        if (question.isBlank() || answer.isBlank()) return
        last = now()
        history += ChatMessage.user(question)
        history += ChatMessage(Role.ASSISTANT, listOf(Part.Text(answer)))
        while (history.size > Config.HISTORY_LIMIT) history.subList(0, 2).clear()
    }
}
