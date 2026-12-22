package pl.arekp.deskmate.voice.live

import org.json.JSONArray
import org.json.JSONObject
import pl.arekp.deskmate.ai.llm.ToolSpec
import pl.arekp.deskmate.ai.llm.ChatMessage
import pl.arekp.deskmate.ai.llm.Part
import pl.arekp.deskmate.ai.llm.Role

/**
 * Wiadomości Gemini Live API (WebSocket BidiGenerateContent) – budowanie i odczyt, bez Androida
 * (łatwe do testów). Sposób użycia wzorowany na projekcie Orbit (dinosaurmike/Orbit, licencja MIT).
 *
 * Mikrofon idzie w górę jako PCM 16 kHz, głos wraca jako PCM 24 kHz – można przerwać robotowi w pół zdania.
 */
object LiveProtocol {
    const val URL = "wss://generativelanguage.googleapis.com/ws/" +
        "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    /** Narzędzia „w tle” – model mówi dalej, a robot w tym czasie robi minę/gest. */
    val NON_BLOCKING = setOf("express")

    fun setup(
        model: String,
        voice: String,
        systemPrompt: String,
        tools: List<ToolSpec>,
        resumeHandle: String? = null,
    ): String {
        val functions = JSONArray()
        tools.forEach { functions.put(declaration(it)) }
        val setup = JSONObject()
            .put("model", if (model.startsWith("models/")) model else "models/$model")
            .put(
                "generationConfig", JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig", JSONObject().put(
                            "voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)),
                        ),
                    ),
            )
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            // Rozmowa dłuższa niż ~15 min: najstarsza część jest skracana
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            // Uchwyt do wznowienia: po zerwaniu połączenia albo przy kolejnej rozmowie robot pamięta, o czym była mowa
            .put("sessionResumption", resumeHandle?.let { JSONObject().put("handle", it) } ?: JSONObject())
            // Tekst tego, co słyszy i mówi – napisy na ekranie i dziennik
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
        if (functions.length() > 0) setup.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", functions)))
        return JSONObject().put("setup", setup).toString()
    }

    fun declaration(t: ToolSpec): JSONObject {
        val decl = JSONObject().put("name", t.name).put("description", t.description)
        // Gemini nie akceptuje obiektu bez właściwości – wtedy bez parametrów (jak w GeminiProvider)
        val props = t.inputSchema.optJSONObject("properties")
        if (props != null && props.length() > 0) decl.put("parameters", cleanSchema(t.inputSchema))
        if (t.name in NON_BLOCKING) decl.put("behavior", "NON_BLOCKING")
        return decl
    }

    /** Usuwa pola JSON Schema, których Gemini nie zna (narzędzia MCP bywają „bogate”). */
    fun cleanSchema(schema: JSONObject): JSONObject {
        val out = JSONObject()
        for (key in schema.keys()) {
            if (key in DROP_KEYS) continue
            when (val v = schema.get(key)) {
                is JSONObject -> out.put(
                    key,
                    if (key == "properties") JSONObject().apply { v.keys().forEach { p -> put(p, cleanSchema(v.getJSONObject(p))) } }
                    else cleanSchema(v),
                )
                is JSONArray -> out.put(key, JSONArray().apply {
                    for (i in 0 until v.length()) {
                        val item = v.get(i)
                        put(if (item is JSONObject) cleanSchema(item) else item)
                    }
                })
                else -> out.put(key, v)
            }
        }
        return out
    }

    private val DROP_KEYS = setOf("\$schema", "additionalProperties", "\$id", "\$ref", "definitions", "\$defs", "examples", "default")

    fun audio(base64: String): String =
        """{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=16000","data":"$base64"}}}"""

    /** Tekst od nas, jakby powiedział go użytkownik (np. „przywitaj się”). */
    fun text(text: String, turnComplete: Boolean = true): String = JSONObject().put(
        "clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text)))))
            .put("turnComplete", turnComplete),
    ).toString()

    fun history(messages: List<ChatMessage>): String {
        val turns = JSONArray()
        for (message in messages) {
            val role = if (message.role == Role.USER) "user" else "model"
            val text = (message.parts.single() as Part.Text).text
            turns.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", text))))
        }
        return JSONObject().put("clientContent", JSONObject().put("turns", turns).put("turnComplete", false)).toString()
    }

    /** Zdjęcie (np. zrzut ekranu z narzędzia) jako kontekst przed odpowiedzią narzędzia – w kolejności. */
    fun image(caption: String, mime: String, base64: String): String = JSONObject().put(
        "clientContent", JSONObject()
            .put(
                "turns", JSONArray().put(
                    JSONObject().put("role", "user").put(
                        "parts", JSONArray()
                            .put(JSONObject().put("text", "($caption)"))
                            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", mime).put("data", base64))),
                    ),
                ),
            )
            .put("turnComplete", false),
    ).toString()

    fun toolResponse(id: String?, name: String, result: String, isError: Boolean = false, silent: Boolean = false): String {
        val response = JSONObject().put(if (isError) "error" else "result", result)
        if (silent) response.put("scheduling", "SILENT")
        val answer = JSONObject().put("name", name).put("response", response)
        if (!id.isNullOrBlank()) answer.put("id", id)
        return JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(answer))).toString()
    }

    // --- Odczyt ----------------------------------------------------------------

    data class ToolCall(val id: String?, val name: String, val args: JSONObject)

    sealed class Event {
        data object SetupComplete : Event()
        data class Audio(val base64: String) : Event()
        data class Heard(val text: String, val finished: Boolean = false) : Event()
        data class Said(val text: String) : Event()
        data object Interrupted : Event()
        data object TurnComplete : Event()
        data class Tools(val calls: List<ToolCall>) : Event()
        data class ToolsCancelled(val ids: List<String>) : Event()
        data class ResumeHandle(val handle: String) : Event()
        data class GoAway(val timeLeft: String) : Event()
    }

    fun parse(text: String): List<Event> {
        val m = JSONObject(text)
        val out = mutableListOf<Event>()
        if (m.has("setupComplete")) out += Event.SetupComplete
        m.optJSONObject("sessionResumptionUpdate")?.let { u ->
            val h = u.optString("newHandle")
            if (u.optBoolean("resumable") && h.isNotBlank()) out += Event.ResumeHandle(h)
        }
        m.optJSONObject("goAway")?.let { out += Event.GoAway(it.optString("timeLeft")) }
        m.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            out += Event.Tools(
                (0 until calls.length()).map { i ->
                    val c = calls.getJSONObject(i)
                    ToolCall(c.optString("id").ifBlank { null }, c.optString("name"), c.optJSONObject("args") ?: JSONObject())
                },
            )
        }
        m.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            out += Event.ToolsCancelled((0 until ids.length()).map { ids.getString(it) })
        }
        val c = m.optJSONObject("serverContent") ?: return out
        if (c.optBoolean("interrupted")) out += Event.Interrupted
        c.optJSONObject("inputTranscription")?.let {
            val text = it.optString("text")
            val finished = it.optBoolean("finished", false)
            if (text.isNotEmpty() || finished) out += Event.Heard(text, finished)
        }
        c.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { out += Event.Said(it) }
        c.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data")?.takeIf { it.isNotEmpty() }?.let { out += Event.Audio(it) }
            }
        }
        if (c.optBoolean("turnComplete")) out += Event.TurnComplete
        return out
    }

    /** Czy zamknięcie połączenia oznacza, że model nie istnieje / nie obsługuje Live (→ spróbuj następnego). */
    fun isModelProblem(reason: String): Boolean {
        val r = reason.lowercase()
        return "model" in r && ("not found" in r || "not supported" in r || "unsupported" in r || "does not exist" in r)
    }

    /** Czy to limit / klucz – wtedy nie ma sensu próbować innego modelu Live, tylko zwykłego trybu. */
    fun describeClose(code: Int, reason: String): String {
        val r = reason.lowercase()
        return when {
            "quota" in r || "exhausted" in r || "rate" in r -> "limit Gemini Live wyczerpany"
            "api key" in r || "permission" in r || "unauthenticated" in r -> "klucz Gemini nie działa z Live"
            isModelProblem(reason) -> "model niedostępny w Live"
            else -> "połączenie zamknięte ($code${if (reason.isNotBlank()) ": ${reason.take(120)}" else ""})"
        }
    }
}

/** Modele Live do wypróbowania po kolei: wybrany w ustawieniach, potem znane działające. */
object LiveModels {
    const val DEFAULT = "gemini-3.8-live"
    val FALLBACKS = listOf("gemini-3.8-live", "gemini-3.1-flash-live-preview", "gemini-2.5-flash-native-audio-preview-12-2025")
    fun candidates(chosen: String): List<String> = (listOf(chosen.trim()) + FALLBACKS).filter { it.isNotBlank() }.distinct()

    /** Głosy Gemini (wbudowane); działają we wszystkich językach. */
    val VOICES = listOf(
        "Puck" to "Puck – pogodny (męski)",
        "Charon" to "Charon – spokojny (męski)",
        "Fenrir" to "Fenrir – energiczny (męski)",
        "Orus" to "Orus – stanowczy (męski)",
        "Kore" to "Kore – ciepły (kobiecy)",
        "Aoede" to "Aoede – lekki (kobiecy)",
        "Leda" to "Leda – młodzieńczy (kobiecy)",
        "Zephyr" to "Zephyr – jasny (kobiecy)",
    )
}
