package pl.arekp.deskmate.ai.llm

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import pl.arekp.deskmate.DiagLog
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Dostawca modelu językowego (Gemini, OpenRouter, Claude…). */
interface LlmProvider {
    /** Stały identyfikator, np. "gemini". */
    val id: String
    /** Nazwa do wyświetlenia, np. "Gemini (gemini-flash-latest)". */
    val label: String
    /** Czy korzystamy z darmowego pakietu (router w trybie AUTO zaczyna od darmowych). */
    val isFree: Boolean
    val supportsTools: Boolean get() = false
    val supportsImages: Boolean get() = false
    fun supports(request: ChatRequest): Boolean =
        (!request.needsTools || supportsTools) && (!request.needsImages || supportsImages)
    /** Czy wpisano klucz itp. */
    fun isConfigured(): Boolean

    /** Rzuca [ProviderException] przy błędzie. */
    suspend fun complete(request: ChatRequest): ChatResponse
}

internal val ChatRequest.needsTools: Boolean get() = tools.isNotEmpty() ||
    messages.any { m -> m.parts.any { it is Part.ToolCall || it is Part.ToolResult } }
internal val ChatRequest.needsImages: Boolean get() = messages.any { m ->
    m.parts.any { it is Part.Image || (it is Part.ToolResult && it.images.isNotEmpty()) }
}
internal val ChatRequest.purpose: String get() = when {
    needsImages && needsTools -> "obraz+narzędzia"
    needsImages -> "obraz"
    needsTools -> "narzędzia"
    else -> "tekst"
}

/** Jedna próba routera może obejmować kilka wysłań HTTP. */
internal class Attempt(val permitted: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<Attempt>
    val onSuccess = mutableListOf<() -> Unit>()
    val onFailure = mutableListOf<() -> Unit>()
    var sends = 0
}

internal suspend fun rememberSuccess(action: () -> Unit) {
    val attempt = coroutineContext[Attempt]
    if (attempt == null) action() else attempt.onSuccess.add(action)
}

internal suspend fun rememberFailure(action: () -> Unit) {
    val attempt = coroutineContext[Attempt]
    if (attempt == null) action() else attempt.onFailure.add(action)
}

internal fun apiTokens(json: JSONObject): String {
    val usage = json.optJSONObject("usageMetadata") ?: json.optJSONObject("usage") ?: return "brak danych"
    fun count(key: String) = (usage.opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
    return (count("totalTokenCount") ?: count("total_tokens") ?:
        count("input_tokens")?.let { input -> count("output_tokens")?.let { input + it } })?.toString() ?: "brak danych"
}

internal suspend fun LlmProvider.sendChat(
    request: ChatRequest, model: String, stillCurrent: () -> Boolean, send: suspend () -> JSONObject,
): JSONObject {
    coroutineContext.ensureActive()
    val attempt = coroutineContext[Attempt]
    if (attempt?.permitted?.invoke() == false || !stillCurrent() || !supports(request)) {
        throw ProviderException(ProviderException.Kind.BAD_REQUEST, "Model niedozwolony lub niezgodny z zadaniem")
    }
    // Nie zapisujemy dowolnego tekstu z pola modelu ani komunikatów serwera.
    val safeModel = when {
        model in GeminiModels.FREE_TIER || model == "openrouter/free" -> model
        else -> "id-${model.hashCode().toUInt().toString(16)}"
    }
    val retry = attempt != null && attempt.sends++ > 0
    val info = "$id/$safeModel cel=${request.purpose} ponowienie=$retry"
    val start = System.nanoTime()
    var tokens = "brak danych"
    var status = "błąd"
    try {
        return send().also {
            tokens = apiTokens(it)
            status = "HTTP_OK"
        }
    } catch (e: ProviderException) {
        status = e.kind.name
        throw e
    } catch (e: kotlinx.coroutines.CancellationException) {
        status = "anulowano"
        throw e
    } finally {
        DiagLog.i("LLM", "HTTP $info $status ms=${(System.nanoTime() - start) / 1_000_000} tokeny=$tokens")
    }
}

/**
 * Wspólny klient HTTP + mapowanie błędów na [ProviderException].
 * Krótkie limity czasu (robot ma odpowiadać od razu, a router w razie czego zapyta inny model)
 * i prawdziwe anulowanie – gdy router dostanie odpowiedź od szybszego modelu, wolniejsze zapytanie jest przerywane.
 */
object HttpJson {
    private val JSON = "application/json".toMediaType()

    /** Cały czas jednego zapytania (połączenie + odpowiedź). */
    const val CALL_TIMEOUT_MS = 15_000L
    /** Darmowe modele OpenRouter bywają wolne (logi: pusta odpowiedź po 15 s) – dajemy im więcej czasu. */
    const val OPENROUTER_TIMEOUT_MS = 35_000L

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(OPENROUTER_TIMEOUT_MS, TimeUnit.MILLISECONDS) // całość pilnuje limit na zapytanie (call.timeout)
        .retryOnConnectionFailure(true)
        .build()

    // Ponowieniami modeli sterują dostawcy po ponownym sprawdzeniu polityki.
    private val chatClient = client.newBuilder().retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).build()

    suspend fun post(url: String, headers: Map<String, String>, body: JSONObject, timeoutMs: Long = CALL_TIMEOUT_MS): JSONObject =
        execute(
            Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }
                .post(body.toString().toRequestBody(JSON)).build(),
            timeoutMs,
        )

    suspend fun put(url: String, headers: Map<String, String>, body: JSONObject): JSONObject =
        execute(
            Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }
                .put(body.toString().toRequestBody(JSON)).build(),
        )

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): JSONObject =
        execute(Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.get().build())

    /** GET zwracający surowy tekst (np. RSS / XML). */
    suspend fun getText(url: String, headers: Map<String, String> = emptyMap()): String =
        fetchText(Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.get().build())

    private suspend fun execute(request: Request, timeoutMs: Long = CALL_TIMEOUT_MS): JSONObject {
        val text = fetchText(request, timeoutMs)
        if (text.isBlank()) throw ProviderException(ProviderException.Kind.SERVER, "Pusta odpowiedź serwera", detail = "pusta odpowiedź")
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            throw ProviderException(ProviderException.Kind.SERVER, "Niepoprawny JSON: ${text.take(200)}", cause = e)
        }
    }

    private suspend fun fetchText(request: Request, timeoutMs: Long = CALL_TIMEOUT_MS): String {
        val attempt = coroutineContext[Attempt]
        if (attempt != null && !attempt.permitted()) {
            throw ProviderException(ProviderException.Kind.BAD_REQUEST, "Model niedostępny")
        }
        return suspendCancellableCoroutine { cont ->
            val call = (if (attempt == null) client else chatClient).newCall(request)
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        val kind = if (e is java.io.InterruptedIOException) ProviderException.Kind.SERVER else ProviderException.Kind.NETWORK
                        cont.resumeWithException(ProviderException(kind, e.message ?: "błąd sieci", cause = e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val text = runCatching { resp.body?.string().orEmpty() }.getOrElse { "" }
                        when {
                            !cont.isActive -> Unit
                            !resp.isSuccessful ->
                                cont.resumeWithException(ProviderException.fromHttp(resp.code, text, resp.header("Retry-After")))
                            else -> cont.resume(text)
                        }
                    }
                }
            })
        }
    }
}
