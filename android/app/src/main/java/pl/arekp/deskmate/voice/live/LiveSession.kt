package pl.arekp.deskmate.voice.live

import android.media.AudioManager
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import pl.arekp.deskmate.DiagLog
import pl.arekp.deskmate.ai.AssistantTool
import pl.arekp.deskmate.ai.ToolResult
import pl.arekp.deskmate.ai.objectSchema
import pl.arekp.deskmate.ai.toSpec
import pl.arekp.deskmate.ui.Emotion
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Jedna rozmowa głosowa przez Gemini Live: mikrofon płynie do Google na bieżąco, głos wraca od razu,
 * można przerwać w pół zdania, a model w trakcie mówienia woła narzędzia (mina, pogoda, kamera, dom…).
 *
 * [run] trwa, dopóki rozmowa żyje: kończy ją cisza ([IDLE_END_MS]), pożegnanie (narzędzie `end_conversation`),
 * [end] albo `shouldEnd()`. Gdy połączenia nie da się zestawić – zwraca [Outcome.Unavailable] i mózg
 * odpowiada zwykłym trybem (rozpoznawanie mowy → router modeli → synteza mowy).
 */
class LiveSession(
    audioManager: AudioManager,
    private val apiKey: String,
    private val models: List<String>,
    private val voice: String,
    private val systemPrompt: String,
    private val tools: List<AssistantTool>,
    private val scope: CoroutineScope,
    private val listener: Listener,
    private val bind: (AssistantTool) -> AssistantTool = { it },
    private val context: () -> List<pl.arekp.deskmate.ai.llm.ChatMessage> = { emptyList() },
    private val permitted: () -> Boolean = { true },
    private val hasWrites: () -> Boolean = { false },
) {
    interface Listener {
        fun onConnected(model: String, echoCancel: Boolean)
        /** Kawałek tego, co usłyszał (napisy). */
        fun onHeard(text: String, finished: Boolean)
        fun onInterrupted()
        /** Kawałek tego, co mówi (napisy). */
        fun onSaid(text: String)
        fun onTurnComplete()
        /** Co 100 ms: czy mówi i jak głośno (usta), czy słucha. */
        fun onLevel(speaking: Boolean, level: Float)
        fun onExpress(emotion: Emotion, gesture: String?)
        fun onTool(name: String, ok: Boolean, ms: Long)
        fun onInfo(text: String)
    }

    sealed class Outcome {
        data class Ended(val reason: String) : Outcome()
        data class Unavailable(val reason: String) : Outcome()
        object Disconnected : Outcome()
    }

    /** Uchwyt do wznowienia (kontekst rozmowy) – mózg przechowuje go między rozmowami. */
    @Volatile var resumeHandle: String? = null
    @Volatile var model: String? = null
        private set

    private val speaker = LiveSpeaker(audioManager)
    private val mic = LiveMicrophone()
    private val client get() = sharedClient

    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var closedReason: String? = null
    @Volatile private var goAway = false
    @Volatile private var endRequested: String? = null
    @Volatile private var endAfterSpeech = false
    @Volatile private var lastActivity = SystemClock.uptimeMillis()
    private val toolJobs = ConcurrentHashMap<String, Job>()

    /** Wbudowane narzędzie: koniec rozmowy po pożegnaniu. */
    private val endTool = object : AssistantTool {
        override val name = "end_conversation"
        override val description = "Zakończ rozmowę, gdy użytkownik się żegna albo mówi, że to wszystko (najpierw krótko się pożegnaj)."
        override val inputSchema = objectSchema()
        override suspend fun run(input: JSONObject) = ToolResult.text("ok")
    }
    private val allTools get() = tools + endTool

    fun end(reason: String = "koniec") {
        endRequested = reason
    }

    /**
     * @param preRoll dźwięk do wysłania zaraz po połączeniu (np. zebrany po słowie budzącym) – wołane, gdy
     *  połączenie gotowe, tuż przed włączeniem mikrofonu (wtedy też zwalnia się mikrofon nasłuchu).
     */
    suspend fun run(
        preRoll: suspend () -> List<ByteArray> = { emptyList() },
        greet: String? = null,
        shouldEnd: () -> Boolean = { false },
    ): Outcome = try {
        runSession(preRoll, greet, shouldEnd)
    } finally {
        close()
    }

    private suspend fun runSession(
        preRoll: suspend () -> List<ByteArray>,
        greet: String?,
        shouldEnd: () -> Boolean,
    ): Outcome {
        val startedAt = SystemClock.uptimeMillis()
        val open = openAny() ?: return if (endRequested != null || shouldEnd() || !permitted())
            Outcome.Ended("przerwano") else Outcome.Unavailable(closedReason ?: "brak połączenia")
        if (endRequested != null || shouldEnd() || !permitted()) return Outcome.Ended("przerwano")
        speaker.beginConversation()
        preRoll().forEach { sendAudio(it) }
        greet?.let { socket?.send(LiveProtocol.text(it)) }
        mic.onSound = { sendAudio(it) }
        if (!mic.start()) {
            return Outcome.Unavailable("mikrofon zajęty")
        }
        listener.onConnected(open, mic.echoCancel)
        lastActivity = SystemClock.uptimeMillis()
        var reason = "?"
        while (true) {
                delay(100)
                val now = SystemClock.uptimeMillis()
                val busy = speaker.busy()
                listener.onLevel(busy, if (busy) speaker.level() else 0f)
                if (busy || toolJobs.isNotEmpty()) lastActivity = now
                endRequested?.let { reason = it }
                if (endRequested != null) break
                if (shouldEnd() || !permitted()) { reason = "przerwano"; break }
                if (endAfterSpeech && !busy && now - lastActivity > 600) { reason = "pożegnanie"; break }
                if (now - lastActivity > IDLE_END_MS) { reason = "cisza"; break }
                if (now - startedAt > MAX_SESSION_MS) { reason = "limit czasu rozmowy"; break }
                if (goAway || (closedReason != null && ready.not())) {
                    // Serwer kończy połączenie (goAway) albo je zerwał – wznów z uchwytem, rozmowa trwa dalej
                    val why = closedReason ?: "goAway"
                    goAway = false
                    socket?.close(1000, null)
                    listener.onInfo("Live: wznawiam połączenie ($why)")
                    if (endAfterSpeech) return Outcome.Ended("pożegnanie")
                    if (hasWrites() || resumeHandle == null || reopen() == null) {
                        return if (endRequested != null || shouldEnd() || !permitted()) Outcome.Ended("przerwano")
                        else Outcome.Disconnected
                    }
                }
        }
        return Outcome.Ended(reason)
    }

    private fun sendAudio(bytes: ByteArray) {
        val s = socket ?: return
        if (!ready || endRequested != null || !permitted()) return
        s.send(LiveProtocol.audio(Base64.encodeToString(bytes, Base64.NO_WRAP)))
    }

    private fun close() {
        endRequested = "zamknięto"
        ready = false
        socket?.cancel()
        socket = null
        mic.onSound = null
        mic.stop()
        toolJobs.values.forEach { it.cancel() }
        toolJobs.clear()
        speaker.endConversation()
    }

    /** Zestawia połączenie z pierwszym działającym modelem; przy wygasłym uchwycie – bez niego. */
    private suspend fun openAny(): String? {
        for (m in models) {
            when (val r = connect(m, resumeHandle)) {
                null -> { model = m; return m }
                else -> {
                    DiagLog.w(TAG, "Live $m: $r")
                    if (resumeHandle != null && !LiveProtocol.isModelProblem(r)) {
                        resumeHandle = null // uchwyt mógł wygasnąć – spróbuj od zera
                        if (connect(m, null) == null) { model = m; return m }
                    }
                    if (!LiveProtocol.isModelProblem(r)) return null // limit / klucz – inny model nic nie da
                }
            }
        }
        return null
    }

    private suspend fun reopen(): String? {
        val m = model ?: return null
        return if (connect(m, resumeHandle) == null) m else null
    }

    /** null = gotowe (setupComplete); inaczej opis błędu (też w [closedReason]). */
    private suspend fun connect(model: String, handle: String?): String? {
        if (!permitted() || endRequested != null) return "przerwano"
        ready = false
        closedReason = null
        val setupDone = CompletableDeferred<String?>()
        val request = Request.Builder().url(LiveProtocol.URL).header("x-goog-api-key", apiKey).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (endRequested != null || !permitted()) return webSocket.cancel()
                webSocket.send(LiveProtocol.setup(model, voice, systemPrompt, allTools.map { it.toSpec() }, handle))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (stale(webSocket)) return
                handle(webSocket, text, setupDone)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (stale(webSocket)) return
                handle(webSocket, bytes.utf8(), setupDone)
            }

            /** Wiadomość ze starego połączenia (po wznowieniu) – pomijamy. */
            private fun stale(webSocket: WebSocket) = endRequested != null || (setupDone.isCompleted && webSocket !== socket)

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (webSocket !== socket && setupDone.isCompleted) return
                val why = LiveProtocol.describeClose(code, reason)
                DiagLog.w(TAG, "Live zamknięte: $code")
                closedReason = if (LiveProtocol.isModelProblem(reason)) "model: $reason" else why
                ready = false
                setupDone.complete(closedReason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== socket && setupDone.isCompleted) return
                closedReason = "błąd połączenia: ${t.javaClass.simpleName} ${response?.code ?: ""}".trim()
                ready = false
                setupDone.complete(closedReason)
            }
        })
        socket = ws
        // null z setupDone oznacza sukces, nie timeout.
        val setup = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { Result.success(setupDone.await()) }
        val result = if (setup != null) setup.getOrThrow() else
            "brak odpowiedzi w ${CONNECT_TIMEOUT_MS / 1000} s".also { closedReason = it; ws.cancel() }
        if (result != null) socket = null
        else if (handle == null && permitted()) {
            val history = context()
            if (history.isNotEmpty() && !ws.send(LiveProtocol.history(history))) {
                ws.cancel()
                return "Nie udało się przekazać kontekstu"
            }
        }
        return result
    }

    private fun handle(ws: WebSocket, text: String, setupDone: CompletableDeferred<String?>) {
        val events = runCatching { LiveProtocol.parse(text) }.getOrElse {
            DiagLog.w(TAG, "Nieczytelna wiadomość Live: ${it.javaClass.simpleName}")
            return
        }
        for (e in events) when (e) {
            LiveProtocol.Event.SetupComplete -> {
                ready = true
                setupDone.complete(null)
            }
            is LiveProtocol.Event.ResumeHandle -> resumeHandle = e.handle
            is LiveProtocol.Event.GoAway -> goAway = true
            is LiveProtocol.Event.Audio -> {
                lastActivity = SystemClock.uptimeMillis()
                speaker.play(Base64.decode(e.base64, Base64.DEFAULT))
            }
            is LiveProtocol.Event.Heard -> {
                if (e.text.isNotBlank()) lastActivity = SystemClock.uptimeMillis()
                listener.onHeard(e.text, e.finished)
            }
            is LiveProtocol.Event.Said -> listener.onSaid(e.text)
            LiveProtocol.Event.Interrupted -> {
                speaker.stop()
                listener.onInterrupted()
            }
            LiveProtocol.Event.TurnComplete -> listener.onTurnComplete()
            is LiveProtocol.Event.Tools -> e.calls.forEach { runTool(ws, it) }
            is LiveProtocol.Event.ToolsCancelled -> e.ids.forEach { toolJobs.remove(it)?.cancel() }
        }
    }

    private fun runTool(ws: WebSocket, call: LiveProtocol.ToolCall) {
        lastActivity = SystemClock.uptimeMillis()
        when (call.name) {
            "express" -> {
                val gesture = call.args.optString("gesture", "none").takeIf { it.isNotBlank() && it != "none" }
                listener.onExpress(Emotion.parse(call.args.optString("emotion")), gesture)
                ws.send(LiveProtocol.toolResponse(call.id, call.name, "ok", silent = true))
                return
            }
            "end_conversation" -> {
                endAfterSpeech = true
                ws.send(LiveProtocol.toolResponse(call.id, call.name, "ok", silent = true))
                return
            }
        }
        val tool = tools.firstOrNull { it.name == call.name }?.let(bind)
        if (tool == null) {
            ws.send(LiveProtocol.toolResponse(call.id, call.name, "Nieznane narzędzie", isError = true))
            return
        }
        val key = call.id ?: "${call.name}-${SystemClock.uptimeMillis()}"
        val job = scope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (ws !== socket || endRequested != null || !permitted()) return@launch
            val t0 = SystemClock.uptimeMillis()
            val result = runCatching { tool.run(call.args) }.getOrElse {
                if (it is CancellationException) throw it
                DiagLog.e(TAG, "Narzędzie ${call.name}: ${it.javaClass.simpleName}")
                ToolResult.text("Błąd narzędzia", isError = true)
            }
            currentCoroutineContext().ensureActive()
            if (ws !== socket || endRequested != null || !permitted()) return@launch
            DiagLog.i(TAG, "Narzędzie ${call.name} → ${if (result.isError) "BŁĄD" else "OK"}")
            // Obrazy (np. zrzut ekranu) najpierw do rozmowy, potem wynik – żeby model miał je przed odpowiedzią
            result.images.forEach { ws.send(LiveProtocol.image(result.text, it.mediaType, it.base64)) }
            ws.send(LiveProtocol.toolResponse(call.id, call.name, result.text, result.isError))
            listener.onTool(call.name, !result.isError, SystemClock.uptimeMillis() - t0)
            lastActivity = SystemClock.uptimeMillis()
        }
        if (toolJobs.putIfAbsent(key, job) != null) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { toolJobs.remove(key, job) }
        job.start()
    }

    companion object {
        private const val TAG = "Live"
        /** Jeden klient na całą aplikację (wątki OkHttp nie mnożą się z każdą rozmową). */
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }
        const val CONNECT_TIMEOUT_MS = 8_000L
        /** Tyle ciszy (nikt nie mówi, robot też nie) kończy rozmowę. */
        const val IDLE_END_MS = 12_000L
        const val MAX_SESSION_MS = 15 * 60_000L
    }
}
