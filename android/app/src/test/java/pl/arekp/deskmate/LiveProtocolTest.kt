package pl.arekp.deskmate

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.arekp.deskmate.ai.llm.ToolSpec
import pl.arekp.deskmate.ai.Conversation
import pl.arekp.deskmate.voice.live.LiveModels
import pl.arekp.deskmate.voice.live.LiveProtocol
import pl.arekp.deskmate.voice.live.LiveProtocol.Event

class LiveProtocolTest {

    @Test fun onlyExplicitFinalTranscriptCanBeContinued() {
        val parts = LiveProtocol.parse("""{"serverContent":{"inputTranscription":{"text":"ustaw"}}}""")
        assertEquals(listOf(Event.Heard("ustaw", false)), parts)
        val end = LiveProtocol.parse("""{"serverContent":{"inputTranscription":{"finished":true}}}""")
        assertEquals(listOf(Event.Heard("", true)), end)
    }

    @Test fun contextContainsOnlyWholePairsAndDoesNotStartAnotherReply() {
        var now = 0L
        val conversation = Conversation { now }
        repeat(Config.HISTORY_LIMIT / 2 + 1) { conversation.record("pytanie $it", "odpowiedź $it") }
        conversation.record("niepełna tura", "")
        val content = JSONObject(LiveProtocol.history(conversation.snapshot())).getJSONObject("clientContent")
        val turns = content.getJSONArray("turns")
        assertFalse(content.getBoolean("turnComplete"))
        assertEquals(Config.HISTORY_LIMIT, turns.length())
        assertEquals("pytanie 1", turns.getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals("model", turns.getJSONObject(1).getString("role"))
        now = 599_999L
        assertFalse(conversation.expired())
        now++
        assertTrue(conversation.expired())
    }

    private val weather = ToolSpec(
        "get_weather", "Pogoda",
        JSONObject("""{"type":"object","${'$'}schema":"x","additionalProperties":false,
            "properties":{"city":{"type":"string","default":"Warszawa"}},"required":["city"]}"""),
    )
    private val express = ToolSpec("express", "Mina", JSONObject("""{"type":"object","properties":{"emotion":{"type":"string"}}}"""))
    private val noArgs = ToolSpec("look_around", "Patrz", JSONObject("""{"type":"object","properties":{},"required":[]}"""))

    @Test
    fun setup_hasModelVoiceAudioTranscriptionAndTools() {
        val s = JSONObject(LiveProtocol.setup("gemini-x-live", "Puck", "Jesteś DeskMate", listOf(weather, express, noArgs), "H1"))
            .getJSONObject("setup")
        assertEquals("models/gemini-x-live", s.getString("model"))
        val gen = s.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertEquals("Puck", gen.getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
        assertEquals("H1", s.getJSONObject("sessionResumption").getString("handle"))
        assertTrue(s.has("inputAudioTranscription") && s.has("outputAudioTranscription"))
        val decls = s.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(3, decls.length())
        val w = decls.getJSONObject(0).getJSONObject("parameters")
        assertFalse("pola nieznane Gemini usunięte", w.has("\$schema") || w.has("additionalProperties"))
        assertFalse(w.getJSONObject("properties").getJSONObject("city").has("default"))
        assertEquals("NON_BLOCKING", decls.getJSONObject(1).getString("behavior"))
        assertFalse("bez parametrów, gdy brak właściwości", decls.getJSONObject(2).has("parameters"))
    }

    @Test
    fun setup_withoutHandle_hasEmptyResumption() {
        val s = JSONObject(LiveProtocol.setup("models/m", "Kore", "p", emptyList())).getJSONObject("setup")
        assertEquals("models/m", s.getString("model"))
        assertEquals(0, s.getJSONObject("sessionResumption").length())
        assertFalse(s.has("tools"))
    }

    @Test
    fun parse_serverContent() {
        val ev = LiveProtocol.parse(
            """{"serverContent":{"inputTranscription":{"text":"jaka pogoda"},"outputTranscription":{"text":"Słonecznie"},
               "modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAAA"}}]},"turnComplete":true}}""",
        )
        assertEquals(listOf(Event.Heard("jaka pogoda"), Event.Said("Słonecznie"), Event.Audio("AAAA"), Event.TurnComplete), ev)
    }

    @Test
    fun parse_setupToolsInterruptHandle() {
        assertEquals(listOf(Event.SetupComplete), LiveProtocol.parse("""{"setupComplete":{}}"""))
        assertEquals(listOf(Event.Interrupted), LiveProtocol.parse("""{"serverContent":{"interrupted":true}}"""))
        assertEquals(
            listOf(Event.ResumeHandle("abc")),
            LiveProtocol.parse("""{"sessionResumptionUpdate":{"newHandle":"abc","resumable":true}}"""),
        )
        assertTrue(LiveProtocol.parse("""{"sessionResumptionUpdate":{"newHandle":"abc","resumable":false}}""").isEmpty())
        val tools = LiveProtocol.parse("""{"toolCall":{"functionCalls":[{"id":"7","name":"get_weather","args":{"city":"Kraków"}}]}}""")
        val call = (tools.single() as Event.Tools).calls.single()
        assertEquals("7", call.id)
        assertEquals("Kraków", call.args.getString("city"))
        assertEquals(listOf(Event.GoAway("5s")), LiveProtocol.parse("""{"goAway":{"timeLeft":"5s"}}"""))
    }

    @Test
    fun toolResponse_silentAndError() {
        val r = JSONObject(LiveProtocol.toolResponse("1", "express", "ok", silent = true))
            .getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("1", r.getString("id"))
        assertEquals("SILENT", r.getJSONObject("response").getString("scheduling"))
        val e = JSONObject(LiveProtocol.toolResponse(null, "x", "zepsute", isError = true))
            .getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertFalse(e.has("id"))
        assertEquals("zepsute", e.getJSONObject("response").getString("error"))
    }

    @Test
    fun audioAndImageMessages() {
        val a = JSONObject(LiveProtocol.audio("QUJD")).getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", a.getString("mimeType"))
        val img = JSONObject(LiveProtocol.image("zrzut", "image/jpeg", "Zm9v")).getJSONObject("clientContent")
        assertFalse(img.getBoolean("turnComplete"))
    }

    @Test
    fun closeReasons_andModelCandidates() {
        assertTrue(LiveProtocol.isModelProblem("models/gemini-x is not found for API version v1beta"))
        assertFalse(LiveProtocol.isModelProblem("Quota exceeded"))
        assertEquals("limit Gemini Live wyczerpany", LiveProtocol.describeClose(1011, "Resource has been exhausted (quota)"))
        val c = LiveModels.candidates("moj-model")
        assertEquals("moj-model", c.first())
        assertEquals(c.distinct(), c)
        assertEquals(LiveModels.FALLBACKS.distinct(), LiveModels.candidates(LiveModels.DEFAULT))
    }
}
