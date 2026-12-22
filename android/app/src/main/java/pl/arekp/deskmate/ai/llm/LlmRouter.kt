package pl.arekp.deskmate.ai.llm

import pl.arekp.deskmate.DiagLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout

/**
 * Router modeli: wybiera dostawcę według trybu i automatycznie przełącza się na następnego,
 * gdy bieżący trafi na limit, brak środków, zły klucz albo awarię.
 *
 * Dostawca z błędem trafia na "ławkę kar" (cooldown) – przez ten czas jest pomijany:
 *  - limit zapytań (429): czas z nagłówka Retry-After albo 60 s,
 *  - brak środków / pakietu (402): 1 h,
 *  - zły klucz (401/403): 30 min,
 *  - awaria serwera / sieć: 30 s,
 *  - odrzucone zapytanie (400): bez kary – po prostu próbujemy następnego.
 */
class LlmRouter(
    private val providers: List<LlmProvider>,
    private val mode: () -> Mode,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Zdarzenia do pokazania użytkownikowi (pasek informacji), np. "Gemini: limit zapytań". */
    private val onEvent: (String) -> Unit = {},
    /** Po tylu ms bez odpowiedzi pytamy równolegle następnego darmowego dostawcę. */
    private val hedgeMs: Long = HEDGE_MS,
    private val allowed: (String) -> Boolean = { true },
) {
    enum class Mode(val label: String) {
        /** Najpierw darmowe (Gemini → OpenRouter), płatny Claude tylko awaryjnie. */
        AUTO("Automatycznie"),
        /** Najpierw najlepsza jakość (Claude), potem darmowe. */
        QUALITY("Najlepsza jakość"),
        /** Tylko darmowe – nigdy nie używa płatnych. */
        FREE_ONLY("Tylko darmowe w trybie zwykłym"),
        GEMINI("Tylko Gemini w trybie zwykłym"),
        OPENROUTER("Tylko OpenRouter w trybie zwykłym"),
        CLAUDE("Tylko Claude w trybie zwykłym"),
    }

    data class Routed(val provider: LlmProvider, val response: ChatResponse)

    class AllProvidersFailed(val errors: Map<String, Throwable>) :
        Exception(if (errors.isEmpty()) "Brak dozwolonego modelu zgodnego z zadaniem" else "Żaden model nie odpowiedział")

    private val cooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Wszyscy dostawcy niezależnie od trybu (do testu połączenia). */
    fun all(): List<LlmProvider> = providers.filter { allowed(it.id) }

    fun order(): List<LlmProvider> {
        fun byId(vararg ids: String) = ids.mapNotNull { id -> providers.firstOrNull { it.id == id } }
        return when (mode()) {
            Mode.AUTO -> providers.filter { it.id != OpenRouterProvider.ID || it.isFree }
                .sortedBy { when (it.id) {
                    GeminiProvider.ID -> 0
                    ClaudeProvider.ID -> 2
                    else -> 1
                } }
            Mode.QUALITY -> byId(ClaudeProvider.ID) + providers.filter { it.id != ClaudeProvider.ID }
            Mode.FREE_ONLY -> providers.filter { it.isFree }
            Mode.GEMINI -> byId(GeminiProvider.ID)
            Mode.OPENROUTER -> byId(OpenRouterProvider.ID)
            Mode.CLAUDE -> byId(ClaudeProvider.ID)
        }.filter { allowed(it.id) }
    }

    /** Dostawcy, których router spróbuje teraz, w kolejności. */
    fun candidates(request: ChatRequest? = null): List<LlmProvider> {
        val now = clock()
        val configured = order().filter { (request == null || it.supports(request)) && it.isConfigured() }
        val ready = configured.filter { (cooldownUntil[it.id] ?: 0L) <= now }
        // Gdy wszyscy są na ławce kar, spróbuj mimo to (lepiej niż milczeć)
        return ready.ifEmpty { configured }
    }

    fun isAnyConfigured(): Boolean = order().any { it.isConfigured() }

    /**
     * Pyta dostawców po kolei. Gdy bieżący nie odpowie w [hedgeMs], równolegle pyta następnego
     * DARMOWEGO (płatnego nie uruchamiamy „na zapas”) – wygrywa pierwsza poprawna odpowiedź,
     * pozostałe zapytania są anulowane. Błąd od razu przechodzi do następnego dostawcy.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun complete(request: ChatRequest): Routed {
        val started = clock()
        val queue = candidates(request)
        if (queue.isEmpty()) throw AllProvidersFailed(emptyMap())
        val errors = linkedMapOf<String, Throwable>()
        val results = Channel<Triple<LlmProvider, Result<ChatResponse>, Attempt>>(Channel.UNLIMITED)
        return coroutineScope {
            var next = 0
            var running = 0
            fun launchNext() {
                val p = queue[next++]
                val parallel = running > 0
                val attempt = Attempt {
                    p in order() && p.supports(request) && p.isConfigured() && (!parallel || p.isFree)
                }
                running++
                launch(attempt) {
                    val t0 = clock()
                    val r = try {
                        if (!attempt.permitted()) {
                            throw ProviderException(ProviderException.Kind.BAD_REQUEST, "Model niedostępny")
                        }
                        DiagLog.i("LLM", "Próba ${p.id} cel=${request.purpose} równoległa=$parallel")
                        Result.success(p.complete(request))
                    } catch (e: CancellationException) {
                        DiagLog.i("LLM", "${p.id} anulowano ms=${clock() - t0}")
                        throw e
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                    results.send(Triple(p, r, attempt))
                }
            }
            launchNext()
            var winner: Routed? = null
            while (winner == null) {
                val canHedge = next < queue.size && queue[next].isFree
                val r = select<Triple<LlmProvider, Result<ChatResponse>, Attempt>?> {
                    results.onReceive { it }
                    if (canHedge) onTimeout(hedgeMs) { null }
                }
                if (r == null) {
                    onEvent("${queue[next - 1].label}: odpowiada wolno – pytam też ${queue[next].label}")
                    launchNext()
                    continue
                }
                running--
                val (p, res, attempt) = r
                val response = res.getOrNull()?.takeIf { attempt.permitted() }
                if (response != null) {
                    attempt.onSuccess.forEach { it() }
                    cooldownUntil.remove(p.id)
                    winner = Routed(p, response)
                    DiagLog.i("LLM", "Pierwsza odpowiedź ${p.id} ms=${clock() - started} prób=$next")
                } else {
                    attempt.onFailure.forEach { it() }
                    val e = res.exceptionOrNull() ?: ProviderException(ProviderException.Kind.BAD_REQUEST, "Model niedostępny")
                    errors[p.id] = e
                    if (e is ProviderException) {
                        penalize(p, e)
                        onEvent("${p.label}: ${describe(e)} – próbuję dalej")
                        logWarn("${p.id}: ${e.kind}")
                    } else {
                        cooldownUntil[p.id] = clock() + SERVER_COOLDOWN_MS
                        onEvent("${p.label}: błąd – próbuję dalej")
                        logWarn("${p.id}: błąd")
                    }
                    if (running == 0) {
                        if (next < queue.size) launchNext() else throw AllProvidersFailed(errors)
                    }
                }
            }
            coroutineContext.cancelChildren() // przerwij wolniejsze zapytania
            winner!!
        }
    }

    private fun penalize(p: LlmProvider, e: ProviderException) {
        val ms = when (e.kind) {
            ProviderException.Kind.RATE_LIMIT -> e.retryAfterMs ?: RATE_LIMIT_COOLDOWN_MS
            ProviderException.Kind.QUOTA -> QUOTA_COOLDOWN_MS
            ProviderException.Kind.AUTH -> AUTH_COOLDOWN_MS
            ProviderException.Kind.SERVER, ProviderException.Kind.NETWORK -> SERVER_COOLDOWN_MS
            ProviderException.Kind.BAD_REQUEST -> 0L
        }
        if (ms > 0) cooldownUntil[p.id] = clock() + ms
    }

    fun describe(e: ProviderException): String = describe(e.kind)

    private fun describe(kind: ProviderException.Kind) = when (kind) {
        ProviderException.Kind.RATE_LIMIT -> "limit zapytań"
        ProviderException.Kind.QUOTA -> "wyczerpany pakiet"
        ProviderException.Kind.AUTH -> "zły klucz"
        ProviderException.Kind.SERVER -> "awaria serwera"
        ProviderException.Kind.NETWORK -> "brak sieci"
        ProviderException.Kind.BAD_REQUEST -> "odrzucone zapytanie"
    }

    private fun logWarn(msg: String) {
        DiagLog.w("LlmRouter", msg)
    }

    companion object {
        const val RATE_LIMIT_COOLDOWN_MS = 60_000L
        const val QUOTA_COOLDOWN_MS = 60 * 60_000L
        const val AUTH_COOLDOWN_MS = 30 * 60_000L
        const val SERVER_COOLDOWN_MS = 30_000L
        const val HEDGE_MS = 5_000L
    }
}
