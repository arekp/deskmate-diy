package pl.arekp.deskmate.voice

import java.util.Locale
import org.json.JSONObject

/**
 * Polecenia głosowe obsługiwane lokalnie, bez pytania modelu AI.
 */
object VoiceCommands {
    data class Action(val tool: String, val args: JSONObject, val confirmation: String? = null)

    private val wake = Regex("""^(?:alfredzie|alfred)\b[,\s]*""", RegexOption.IGNORE_CASE)
    private val duration = Regex(
        """(?:(?:ustaw |włącz |uruchom )?(?:minutnik|timer) (?:na )?|przypomnij mi za )([1-9]\d{0,5}|jedną|dwie|trzy|cztery|pięć|dziesięć|piętnaście|pół) (sekund[ayę]?|minut[ayę]?|godzin[ayę]?)(?:[,:]? (.+))?""",
        RegexOption.IGNORE_CASE,
    )
    private val note = Regex("""(?:zapisz notatkę|dodaj notatkę|zanotuj)[,:]?\s+(.+)""", RegexOption.IGNORE_CASE)
    private fun clean(text: String) = text.trim().replaceFirst(wake, "").trimEnd('.', '?', '!', ' ')

    fun action(text: String): Action? {
        val command = clean(text)
        note.matchEntire(command)?.let {
            val body = it.groupValues[1].trim()
            return Action("note_save", JSONObject().put("title", body.take(60)).put("text", body), "Notatka zapisana.")
        }
        duration.matchEntire(command)?.let {
            val (_, amount, unit, label) = it.groupValues
            val reminder = command.startsWith("przypomnij", ignoreCase = true)
            if (!reminder && label.isNotBlank()) return null
            val scale = when {
                unit.startsWith("min", true) -> 60
                unit.startsWith("godz", true) -> 3600
                else -> 1
            }
            val seconds = when (amount.lowercase()) {
                "pół" -> if (scale == 3600) 1800 else return null
                "jedną" -> scale
                "dwie" -> 2 * scale
                "trzy" -> 3 * scale
                "cztery" -> 4 * scale
                "pięć" -> 5 * scale
                "dziesięć" -> 10 * scale
                "piętnaście" -> 15 * scale
                else -> (amount.toIntOrNull() ?: return null) * scale.toLong()
            }
            val args = JSONObject().put("seconds", seconds).put("label", label.ifBlank { if (reminder) "Przypomnienie" else "Minutnik" })
            return Action("set_timer", args, if (reminder) "Przypomnę za $amount $unit." else "Minutnik ustawiony na $amount $unit.")
        }
        val media = when (command.lowercase()) {
            "pogoda", "jaka pogoda", "jaka jest pogoda", "jaka dziś pogoda", "jaka jest dziś pogoda" ->
                return Action("get_weather", JSONObject().put("days", 1))
            "włącz radio", "uruchom radio" -> "radio"
            "włącz muzykę", "odtwórz muzykę" -> "queue"
            "pauza", "wstrzymaj muzykę", "wstrzymaj radio" -> "pause"
            "wznów muzykę", "wznów radio" -> "play"
            "następny utwór" -> "next"
            "wyłącz muzykę", "wyłącz radio" -> "stop"
            else -> return null
        }
        return Action("media_control", JSONObject().put("action", media))
    }

    /**
     * "tryb debug", "włącz debug", "pokaż informacje techniczne" → true,
     * "wyłącz debug", "koniec trybu debug", "ukryj informacje techniczne" → false,
     * inne wypowiedzi → null.
     */
    fun debugToggle(text: String): Boolean? {
        val t = text.lowercase(Locale.forLanguageTag("pl")).replace(Regex("[^\\p{L}\\s]"), " ")
        val words = t.split(Regex("\\s+")).filter { it.isNotBlank() }
        val about = words.any { it.startsWith("debug") || it.startsWith("debag") || it == "dbg" } ||
            (words.any { it.startsWith("informacj") || it.startsWith("dan") } && words.any { it.startsWith("techniczn") })
        if (!about || words.size > 6) return null
        val off = words.any { it in OFF_WORDS || it.startsWith("wyłącz") || it.startsWith("ukryj") || it.startsWith("schowaj") }
        return !off
    }

    /**
     * Pytania o godzinę i datę – odpowiedź od razu, bez modelu AI. Null, gdy to inne pytanie.
     */
    fun localAnswer(text: String, now: java.time.LocalDateTime = java.time.LocalDateTime.now()): String? {
        val t = clean(text).lowercase(Locale.forLanguageTag("pl"))
        if (t.split(Regex("\\s+")).size > 7) return null
        val pl = Locale.forLanguageTag("pl-PL")
        return when {
            t in setOf("cześć", "hej", "dzień dobry", "witaj", "dobry wieczór") -> "Cześć! Słucham."
            t in setOf("pomoc", "co potrafisz", "co umiesz") ->
                "Zapytaj o godzinę, datę lub pogodę. Możesz też powiedzieć: ustaw minutnik na pięć minut, zanotuj kupić chleb albo włącz radio."
            Regex("któr(a|ej) (jest )?godzin|ile (jest )?czasu|jaka (jest )?godzina").containsMatchIn(t) ->
                "Jest ${now.format(java.time.format.DateTimeFormatter.ofPattern("H:mm"))}."
            Regex("jaki (dziś|dzisiaj|mamy|jest)( dzisiaj| dziś)? (dzień|data)|któr(y|ego) (dziś|dzisiaj|jest|mamy)|jaka (jest )?(dziś |dzisiaj )?data").containsMatchIn(t) ->
                "Dziś jest " + now.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM", pl)) + "."
            else -> null
        }
    }

    /** Krótkie „stop / cisza / przestań / wystarczy” – robot milknie, bez pytania modelu. */
    fun isStop(text: String): Boolean {
        val words = text.lowercase(Locale.forLanguageTag("pl")).replace(Regex("[^\\p{L}\\s]"), " ")
            .split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 3) return false
        return words.any { w -> STOP_WORDS.any { w.startsWith(it) } } && words.none { it.startsWith("debug") }
    }

    private val STOP_WORDS = listOf("stop", "cisza", "przestań", "wystarczy", "dość", "nieważne", "zamilcz", "milcz", "starczy")

    private val OFF_WORDS = setOf("koniec", "stop", "zakończ", "bez", "wyłącz", "off")
}

/**
 * Przybliżona liczba sylab w polskim słowie = liczba grup samogłosek
 * ("nie", "się" → 1, "robot" → 2, "dzień dobry" liczone osobno dla słów). Do ruchu ust.
 */
object Syllables {
    private const val VOWELS = "aeiouyąęó"

    fun count(word: String): Int {
        var groups = 0
        var inVowel = false
        for (c in word.lowercase(Locale.forLanguageTag("pl"))) {
            val v = c in VOWELS
            if (v && !inVowel) groups++
            inVowel = v
        }
        return if (groups == 0 && word.any { it.isLetterOrDigit() }) 1 else groups
    }
}
