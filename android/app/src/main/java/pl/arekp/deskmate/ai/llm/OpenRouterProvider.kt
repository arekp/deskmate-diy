package pl.arekp.deskmate.ai.llm

import org.json.JSONArray
import org.json.JSONObject

/**
 * OpenRouter (format zgodny z OpenAI Chat Completions).
 * Domyślnie "openrouter/free" – OpenRouter sam wybiera dostępny darmowy model.
 * Limity darmowych modeli: ok. 20 zapytań/min, 50/dzień (1000/dzień po jednorazowym doładowaniu 10 USD).
 */
class OpenRouterProvider(
    private val apiKey: () -> String,
    private val model: () -> String,
) : LlmProvider {
    override val id = ID
    override val label: String get() = "OpenRouter (${model()})"
    override val isFree: Boolean get() = isFreeModel(model())
    // Router dynamiczny filtruje modele po parametrach. Dla dowolnego ID nie zakładamy obsługi obrazu.
    override val supportsTools: Boolean get() = model() == "openrouter/free" || model() == "openrouter/auto"
    override fun isConfigured() = apiKey().isNotBlank()

    override suspend fun complete(request: ChatRequest): ChatResponse {
        val selected = model()
        val headers = mapOf(
            "Authorization" to "Bearer ${apiKey()}",
            "HTTP-Referer" to "https://github.com/arekp/deskmate-diy",
            "X-Title" to "DeskMate DIY",
        )
        val body = buildBody(request, selected, withTools = true)
        suspend fun send() = parse(sendChat(request, selected, { model() == selected }) {
            HttpJson.post(URL, headers, body, HttpJson.OPENROUTER_TIMEOUT_MS)
        })
        return try {
            send()
        } catch (e: ProviderException) {
            if (e.kind != ProviderException.Kind.SERVER || e.detail != "pusta odpowiedź") throw e
            send()
        }
    }

    companion object {
        const val ID = "openrouter"
        private val freeId = Regex("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+:free")
        fun isFreeModel(name: String) = name == "openrouter/free" || freeId.matches(name)
        private const val URL = "https://openrouter.ai/api/v1/chat/completions"

        fun buildBody(request: ChatRequest, model: String, withTools: Boolean): JSONObject {
            require(withTools || !request.needsTools) { "Nie można pominąć narzędzi ani ich historii" }
            val messages = JSONArray().put(JSONObject().put("role", "system").put("content", request.system))
            for (m in request.messages) {
                if (m.role == Role.ASSISTANT) {
                    val text = m.parts.filterIsInstance<Part.Text>().joinToString(" ") { it.text }
                    val calls = m.parts.filterIsInstance<Part.ToolCall>()
                    val msg = JSONObject().put("role", "assistant").put("content", text.ifBlank { JSONObject.NULL })
                    if (calls.isNotEmpty()) {
                        val arr = JSONArray()
                        calls.forEach {
                            arr.put(
                                JSONObject().put("id", it.id).put("type", "function").put(
                                    "function",
                                    JSONObject().put("name", it.name).put("arguments", it.args.toString()),
                                ),
                            )
                        }
                        msg.put("tool_calls", arr)
                    }
                    if (text.isNotBlank() || calls.isNotEmpty()) messages.put(msg)
                } else {
                    // Najpierw wyniki narzędzi (muszą następować tuż po tool_calls), potem treść użytkownika
                    val pendingImages = mutableListOf<ImageData>()
                    for (r in m.parts.filterIsInstance<Part.ToolResult>()) {
                        messages.put(JSONObject().put("role", "tool").put("tool_call_id", r.callId).put("content", r.text))
                        pendingImages += r.images
                    }
                    val content = JSONArray()
                    m.parts.forEach { p ->
                        when (p) {
                            is Part.Text -> content.put(JSONObject().put("type", "text").put("text", p.text))
                            is Part.Image -> content.put(imageUrl(p.image))
                            else -> Unit
                        }
                    }
                    pendingImages.forEach { content.put(imageUrl(it)) }
                    if (content.length() > 0) messages.put(JSONObject().put("role", "user").put("content", content))
                }
            }

            val body = JSONObject()
                .put("model", model)
                // darmowe modele często „rozumują” w ramach tego samego limitu – zapas, żeby nie ucinać odpowiedzi
                .put("max_tokens", maxOf(request.maxTokens * 3, 1200))
                // rozumowanie modelu poza treścią odpowiedzi (inaczej bywa czytane na głos)
                .put("reasoning", JSONObject().put("exclude", true))
                .put("messages", messages)
            if (request.tools.isNotEmpty()) {
                val tools = JSONArray()
                request.tools.forEach {
                    tools.put(
                        JSONObject().put("type", "function").put(
                            "function",
                            JSONObject().put("name", it.name).put("description", it.description).put("parameters", it.inputSchema),
                        ),
                    )
                }
                body.put("tools", tools)
                // Kieruj tylko do modeli/dostawców, które naprawdę obsługują narzędzia (inaczej openrouter/free
                // potrafi wybrać model bez narzędzi → 404/400 → odpowiedź bez MCP)
                body.put("provider", JSONObject().put("require_parameters", true))
            }
            return body
        }

        fun parse(json: JSONObject): ChatResponse {
            json.optJSONObject("error")?.let {
                throw ProviderException(ProviderException.Kind.SERVER, "OpenRouter: ${it.optString("message")}")
            }
            val message = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: throw ProviderException(ProviderException.Kind.SERVER, "Brak odpowiedzi w choices")
            val parts = mutableListOf<Part>()
            val text = message.optString("content", "").takeUnless { message.isNull("content") }.orEmpty()
            if (text.isNotBlank()) parts += Part.Text(text)
            val calls = message.optJSONArray("tool_calls") ?: JSONArray()
            for (i in 0 until calls.length()) {
                val c = calls.getJSONObject(i)
                val fn = c.getJSONObject("function")
                val args = fn.optString("arguments").let { s ->
                    if (s.isBlank()) JSONObject() else runCatching { JSONObject(s) }.getOrDefault(JSONObject())
                }
                parts += Part.ToolCall(id = c.optString("id").ifBlank { "call_$i" }, name = fn.getString("name"), args = args)
            }
            return ChatResponse(parts)
        }

        private fun imageUrl(img: ImageData) = JSONObject()
            .put("type", "image_url")
            .put("image_url", JSONObject().put("url", "data:${img.mediaType};base64,${img.base64}"))
    }
}
