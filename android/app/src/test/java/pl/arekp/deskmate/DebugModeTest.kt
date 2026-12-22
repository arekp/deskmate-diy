package pl.arekp.deskmate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.arekp.deskmate.ui.TickerState
import pl.arekp.deskmate.voice.VoiceCommands

class DebugModeTest {

    @Test fun localActionsRecognizeWholeCommandsNotQuestionsAboutThem() {
        val timer = requireNotNull(VoiceCommands.action("Alfred, ustaw minutnik na pięć minut."))
        assertEquals(300, timer.args.getInt("seconds"))
        val reminder = requireNotNull(VoiceCommands.action("Przypomnij mi za 2 godziny: kupić mleko"))
        assertEquals(7200, reminder.args.getInt("seconds"))
        assertEquals("kupić mleko", reminder.args.getString("label"))
        assertNull(VoiceCommands.action("Czy mogę ustawić minutnik na 5 minut?"))
        assertNull(VoiceCommands.action("Ustaw minutnik na 2 minuty i 10 sekund"))
        assertNull(VoiceCommands.action("Nie włączaj radia"))
    }

    @Test fun localNoteKeepsNamesAndDoesNotInterpretContentAsACommand() {
        val note = requireNotNull(VoiceCommands.action("Alfredzie, zanotuj: Stop w Warszawie"))
        assertEquals("note_save", note.tool)
        assertEquals("Stop w Warszawie", note.args.getString("text"))
    }

    @Test
    fun techInfoHiddenUnlessDebug() {
        val t = TickerState().withTech("STT", "Google · w chmurze")
        assertFalse(t.text().contains("STT"))
        val d = t.copy(debug = true).withTech("TTS", "Samsung TTS")
        assertTrue(d.text().contains("DEBUG ▸ STT: Google · w chmurze · TTS: Samsung TTS"))
    }

    @Test
    fun techValueUpdatesInPlaceAndBlankRemoves() {
        val t = TickerState(debug = true).withTech("STT", "a").withTech("LLM", "1 s").withTech("STT", "b")
        assertEquals(listOf("STT" to "b", "LLM" to "1 s"), t.tech.toList())
        assertFalse(t.withTech("LLM", "").tech.containsKey("LLM"))
        assertTrue(TickerState(debug = true).text().contains("DEBUG ▸ brak danych"))
    }

    @Test
    fun debugVoiceCommands() {
        assertEquals(true, VoiceCommands.debugToggle("tryb debug"))
        assertEquals(true, VoiceCommands.debugToggle("Włącz debug."))
        assertEquals(true, VoiceCommands.debugToggle("pokaż informacje techniczne"))
        assertEquals(false, VoiceCommands.debugToggle("wyłącz tryb debug"))
        assertEquals(false, VoiceCommands.debugToggle("koniec debugu"))
        assertEquals(false, VoiceCommands.debugToggle("ukryj informacje techniczne"))
        assertNull(VoiceCommands.debugToggle("jaka jest pogoda"))
        assertNull(VoiceCommands.debugToggle("opowiedz mi długo o tym jak działa debugowanie programów w Kotlinie"))
    }
}

class SyllablesTest {
    @Test
    fun polishSyllables() {
        assertEquals(1, pl.arekp.deskmate.voice.Syllables.count("nie"))
        assertEquals(1, pl.arekp.deskmate.voice.Syllables.count("się"))
        assertEquals(2, pl.arekp.deskmate.voice.Syllables.count("robot"))
        assertEquals(2, pl.arekp.deskmate.voice.Syllables.count("Dzisiaj,"))
        assertEquals(4, pl.arekp.deskmate.voice.Syllables.count("telefonem"))
        assertEquals(1, pl.arekp.deskmate.voice.Syllables.count("w")) // samo „w” – też ruch ust
        assertEquals(0, pl.arekp.deskmate.voice.Syllables.count("…"))
    }
}

class StopCommandTest {
    @Test
    fun stopWords() {
        assertTrue(VoiceCommands.isStop("stop"))
        assertTrue(VoiceCommands.isStop("Cisza!"))
        assertTrue(VoiceCommands.isStop("dobra, wystarczy"))
        assertTrue(VoiceCommands.isStop("przestań"))
        assertFalse(VoiceCommands.isStop("przestań mówić o pogodzie i powiedz mi coś o kosmosie"))
        assertFalse(VoiceCommands.isStop("jaka jest pogoda"))
        assertFalse(VoiceCommands.isStop(""))
    }
}

class LocalAnswerTest {
    private val now = java.time.LocalDateTime.of(2026, 11, 3, 19, 5)

    @Test
    fun timeAndDateWithoutAi() {
        assertEquals("Jest 19:05.", VoiceCommands.localAnswer("Która godzina?", now))
        assertEquals("Jest 19:05.", VoiceCommands.localAnswer("powiedz mi która jest godzina", now))
        assertTrue(VoiceCommands.localAnswer("jaki dziś dzień", now)!!.startsWith("Dziś jest wtorek, 3 listopada"))
        assertNull(VoiceCommands.localAnswer("o której godzinie zaczyna się mecz w niedzielę wieczorem", now))
        assertNull(VoiceCommands.localAnswer("opowiedz dowcip", now))
    }
}
