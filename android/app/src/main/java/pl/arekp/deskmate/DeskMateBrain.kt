package pl.arekp.deskmate

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import pl.arekp.deskmate.ai.ToolGate
import pl.arekp.deskmate.ai.Conversation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pl.arekp.deskmate.media.PlayerDesk
import pl.arekp.deskmate.people.People
import pl.arekp.deskmate.personal.Memory
import pl.arekp.deskmate.schedule.Agenda
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import pl.arekp.deskmate.ai.AssistantTool
import pl.arekp.deskmate.ai.Assistant
import pl.arekp.deskmate.ai.llm.ClaudeProvider
import pl.arekp.deskmate.ai.llm.GeminiProvider
import pl.arekp.deskmate.ai.llm.GeminiModels
import pl.arekp.deskmate.ai.llm.LlmRouter
import pl.arekp.deskmate.ai.llm.OpenRouterProvider
import pl.arekp.deskmate.ai.Expression
import pl.arekp.deskmate.ai.ReasoningFilter
import pl.arekp.deskmate.ai.SpeechText
import pl.arekp.deskmate.ai.LookTool
import pl.arekp.deskmate.ai.toSpec
import pl.arekp.deskmate.ai.WeatherTool
import pl.arekp.deskmate.ai.WebSearchTool
import pl.arekp.deskmate.ai.llm.ChatMessage
import pl.arekp.deskmate.ai.llm.ChatRequest
import pl.arekp.deskmate.ai.llm.ProviderException
import pl.arekp.deskmate.ai.ScreenTool
import pl.arekp.deskmate.ble.RobotLink
import pl.arekp.deskmate.ui.Activity
import pl.arekp.deskmate.ui.Emotion
import pl.arekp.deskmate.ui.SpeechBeat
import pl.arekp.deskmate.ui.UiState
import androidx.camera.core.Preview
import pl.arekp.deskmate.vision.FaceObservation
import pl.arekp.deskmate.vision.SceneObservation
import pl.arekp.deskmate.vision.FaceTracker
import pl.arekp.deskmate.vision.HeadController
import pl.arekp.deskmate.mcp.McpManager
import pl.arekp.deskmate.mcp.McpServerConfig
import pl.arekp.deskmate.voice.AmbientEar
import pl.arekp.deskmate.voice.BargeInMic
import pl.arekp.deskmate.ai.ExpressTool
import pl.arekp.deskmate.voice.live.LiveModels
import pl.arekp.deskmate.voice.live.LiveSession
import pl.arekp.deskmate.voice.wake.WakeWordDetector
import pl.arekp.deskmate.voice.ListenPolicy
import pl.arekp.deskmate.voice.Speech
import pl.arekp.deskmate.voice.SpeechOption
import pl.arekp.deskmate.voice.VoiceCommands

/**
 * "Mózg" robota: łączy kamerę, głos, model językowy, oczy na ekranie i ruch głowy.
 *
 * Zachowanie:
 *  - widzi twarz -> obraca głowę w jej stronę, oczy patrzą na użytkownika,
 *  - patrzysz w kamerę przez chwilę -> zaczyna słuchać (bez słowa-klucza),
 *  - po wypowiedzi pyta model, mówi odpowiedź, okazuje emocje i gestykuluje,
 *  - nikogo długo nie ma -> zasypia; wraca twarz -> budzi się,
 *  - pogłaskanie (czujnik dotyku) -> radość.
 */
class DeskMateBrain(private val activity: ComponentActivity) {

    val profile: DeviceProfile = DeviceProfile.detect()
    val settings = Settings(activity)

    private val _ui = MutableStateFlow(
        UiState(eyeScale = profile.eyeScale).let {
            it.copy(showCamera = settings.showCameraPreview, ticker = it.ticker.copy(debug = settings.debugMode).withTech("Wzrok", "ML Kit na urządzeniu: twarz, etykiety, poza, OCR"))
        },
    )
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    /** Dla okienka podglądu kamery. */
    val face: StateFlow<FaceObservation> get() = faces.faces
    val scene: StateFlow<SceneObservation> get() = faces.scene
    fun attachPreview(provider: Preview.SurfaceProvider?) = faces.setPreviewSurface(provider)

    private val _gaze = MutableStateFlow(Offset.Zero)
    /** Kierunek spojrzenia oczu (−1..1) – osobno od [ui], bo zmienia się z każdą klatką. */
    val gaze: StateFlow<Offset> = _gaze.asStateFlow()

    private val parent = activity.lifecycleScope.coroutineContext
    private val scope = CoroutineScope(parent + SupervisorJob(parent[Job]))
    val memory = Memory(activity)
    val agenda = Agenda(activity, memory::owner, memory::cloud)
    val player = PlayerDesk(activity)
    val people = People(activity)
    private val robot = RobotLink(activity, scope)
    private val head = HeadController(profile) { robot.send(it) }
    private val faces = FaceTracker(activity, activity).also { it.people = people }
    private var beatSeq = 0L
    private val speech = Speech(
        activity, settings,
        onInfo = { key, value -> tech(key, value) },
        onWord = { syl -> _ui.update { it.copy(speechBeat = SpeechBeat(++beatSeq, syl)) } },
    )
    private var lastWaveAt = 0L

    /** Prośba o przerwanie bieżącej wypowiedzi (dotyk, ręka, głos) – aktywna tylko podczas mówienia. */
    @Volatile private var interruptRequest: CompletableDeferred<String>? = null
    /** Kiedy słuchać: dotyk, przerwanie, jedno dopytanie po odpowiedzi albo głos, gdy patrzysz na robota. */
    private val policy = ListenPolicy()
    /**
     * Słowo budzące (modele w assets/wake) – tworzone przy pierwszym nasłuchu (poza wątkiem głównym).
     * Gdy się nie uda (np. Usługi Google Play jeszcze pobierają TFLite), nasłuch spróbuje znów za minutę.
     */
    @Volatile private var wakeDetectorReady: WakeWordDetector? = null
    private fun wakeDetector(): WakeWordDetector? {
        wakeDetectorReady?.let { return it }
        synchronized(this) {
            wakeDetectorReady?.let { return it }
            val d = WakeWordDetector.create(activity)
            wakeDetectorReady = d
            if (d != null) event("Słowo budzące gotowe: „${Config.WAKE_PHRASE}”")
            else event("Słowo budzące niedostępne – spróbuję za minutę (szczegóły w logach)")
            return d
        }
    }

    /** Mikrofon w spoczynku: głośność (zaczynasz mówić, patrząc na robota) + słowo budzące „Alfred”. */
    private val ear = AmbientEar(
        wake = { if (settings.wakeWord) wakeDetector() else null },
        onSpeech = {
            policy.onVoice(SystemClock.uptimeMillis())
            _ui.update { it.copy(listening = true) } // natychmiastowa reakcja, zanim ruszy rozpoznawanie
        },
        onWake = {
            policy.onWakeWord()
            lastFaceAt = SystemClock.uptimeMillis() // ktoś jest, nawet jeśli go nie widać
            _ui.update { it.copy(listening = true) }
            DiagLog.i("Rozmowa", "Słowo budzące")
        },
        onInfo = { k, v -> tech(k, v) },
    )

    /** Trwająca rozmowa Gemini Live (null = brak). */
    @Volatile private var live: LiveSession? = null
    /** Kontekst ostatniej rozmowy Live – następna może go kontynuować. */
    private var liveHandle: String? = null
    private var liveHandleAt = 0L
    private var liveModelOk: String? = null
    /** Po nieudanym połączeniu Live przez chwilę zwykły tryb (nie próbujemy przy każdej wypowiedzi). */
    private var liveFailUntil = 0L
    private var speakStartedAt = 0L
    /** Poprzednia odpowiedź została przerwana – powiemy o tym modelowi. */
    private var answerWasCut = false
    /** Router modeli: Gemini (darmowy) → OpenRouter (darmowe) → Claude (płatny), wg trybu w ustawieniach. */
    val router = LlmRouter(
        providers = listOf(
            GeminiProvider({ settings.geminiKey }, { settings.geminiModel }),
            OpenRouterProvider({ settings.openRouterKey }, { settings.openRouterModel }),
            ClaudeProvider({ settings.claudeKey }, { settings.claudeModel }),
        ),
        mode = { settings.routerMode },
        allowed = settings::allowsAi,
        onEvent = { event(it) },
    )
    private var robotStatus = ""
    private var aiStatus = ""
    /** Serwery MCP użytkownika (np. Home Assistant) – narzędzia dołączane do agenta. */
    val mcp = McpManager(scope, { McpServerConfig.listFromJson(settings.mcpServersJson) }, onEvent = { event(it) })
    private val builtInTools = buildTools()
    @Volatile private var conversation = Conversation(SystemClock::elapsedRealtime)
    private fun catalog() = (builtInTools.filterNot {
        it.name == "look_at_screen" && settings.screenHelperUrl.isBlank()
    } + mcp.tools()).groupBy { it.name }.values.mapNotNull { it.singleOrNull() }

    private suspend fun confirmExternal(name: String, args: String): Boolean = withContext(Dispatchers.Main.immediate) {
        if (paused || activity.isFinishing || activity.isDestroyed || Privacy.active(activity)) return@withContext false
        val answer = CompletableDeferred<Boolean>()
        val dialog = android.app.AlertDialog.Builder(activity)
            .setTitle(if (name == "look_at_screen") "Udostępnić ekran komputera do analizy AI?" else "Wykonać działanie MCP?")
            .setMessage(if (name == "look_at_screen") "Zrzut trafi do dozwolonych modeli obsługujących obrazy." else "$name\n$args")
            .setPositiveButton("Wykonaj") { _, _ -> answer.complete(true) }
            .setNegativeButton("Anuluj") { _, _ -> answer.complete(false) }
            .setOnCancelListener { answer.complete(false) }
            .show()
        try {
            withTimeoutOrNull(30_000L) { answer.await() } ?: false
        } finally {
            dialog.dismiss()
        }
    }

    private fun gate() = ToolGate(::confirmExternal) { scope.isActive && !paused && !Privacy.active(activity) }
    @Volatile private var turn = gate()
    private fun nextTurn() {
        turn.close()
        turn = gate()
    }
    private fun guarded(tool: AssistantTool): AssistantTool {
        val owner = turn
        return owner.guard(tool) { owner === turn && catalog().any { it === tool } }
    }

    private val assistant = Assistant(router, { catalog().map(::guarded) }) { label ->
        if (label != aiStatus && aiStatus.isNotBlank()) event("Model zmieniony na $label")
        aiStatus = label
        refreshStatus()
    }

    private var faceSince = 0L
    private var lastFaceAt = SystemClock.uptimeMillis()
    private var asleep = false
    private var resetEmotionJob: Job? = null
    private var started = false

    fun start() {
        if (started || !scope.isActive || Privacy.active(activity)) return
        started = true
        speech.init()
        robot.start()
        faces.start()

        scope.launch { faces.faces.collect { onFace(it) } }
        scope.launch { faces.waves.collect { onWave() } }
        scope.launch { speech.speaking.collect { s -> _ui.update { it.copy(speaking = s) } } }
        scope.launch {
            faces.scene.collect { sc ->
                tech("Widzę", sc.labels.joinToString(", ") { "${it.name} ${(it.confidence * 100).toInt()}%" }.ifBlank { "—" })
                tech("Poza", if (sc.handRaised) "ręka w górze" else if (sc.personPose) "sylwetka" else "")
            }
        }
        scope.launch {
            robot.events.collect { line ->
                when {
                    line.startsWith("A ") -> parsePose(line)?.let { (p, t) -> head.onActualPose(p, t) }
                    line.startsWith("TOUCH") -> onTouch()
                }
            }
        }
        scope.launch { headLoop() }
        scope.launch {
            var wasConnected = false
            robot.state.collect { s ->
                val connected = s == RobotLink.State.CONNECTED
                if (connected && !wasConnected) event("Połączono z robotem")
                if (!connected && wasConnected) event("Utracono połączenie z robotem")
                wasConnected = connected
                robotStatus = s.label
                refreshStatus()
            }
        }
        if (!useLive() && !router.isAnyConfigured()) {
            _ui.update { it.copy(caption = "Cześć! Powiedz „Alfred, co potrafisz?”") }
        }
        conversationJob = scope.launch { conversationLoop() }
        scope.launch { sleepWatcher() }
        mcp.refresh()
        scope.launch { autoUploadWatcher() }
        scope.launch { people.greeting.collect { if (canGreet()) greet(it) } }
        scope.launch {
            while (isActive) {
                delay(60_000)
                if (canGreet()) memory.suggestion()?.let { if (canGreet()) greet(it) }
            }
        }
    }

    private fun canGreet() = !paused && !asleep && !player.playing && live == null && !Privacy.active(activity) &&
        !_ui.value.listening && !speech.speaking.value && _ui.value.ticker.activity == Activity.IDLE &&
        faceEngaged(SystemClock.uptimeMillis())

    private suspend fun greet(text: String) {
        setActivity(Activity.SPEAKING)
        player.conversation(true)
        try {
            setEmotion(Emotion.HAPPY, holdMs = 2400)
            gesture("happy")
            speech.say(text)
        } finally {
            player.conversation(false)
            if (!paused) setActivity(Activity.IDLE)
        }
    }

    fun forgetContext() {
        live?.end("wyczyszczono kontekst")
        conversation = Conversation(SystemClock::elapsedRealtime)
        answerWasCut = false
        liveHandle = null
        liveHandleAt = 0L
        nextTurn()
        _ui.update { it.copy(caption = "", ticker = it.ticker.copy(heard = "")) }
    }

    fun enrollmentCamera(enabled: Boolean) {
        if (!started || !paused) return
        if (enabled && !Privacy.active(activity)) faces.start() else faces.pause()
    }

    private var conversationJob: Job? = null
    /** Robot wstrzymany (ustawienia otwarte): nie słucha, nie mówi, kamera wyłączona. */
    @Volatile var paused = false
        private set

    /** Wejście w ustawienia: oczy zamknięte, koniec słuchania i mówienia, kamera wyłączona, głowa w pozycji wyjściowej. */
    fun pause() {
        if (paused || !started) return
        paused = true
        turn.close()
        conversationJob?.cancel() // przerywa słuchanie i mówienie w toku
        conversationJob = null
        speech.stopSpeaking()
        ear.requestStop()
        live?.end("ustawienia")
        faces.pause()
        robot.send("H")
        _ui.update { it.copy(listening = false, caption = "") }
        setActivity(Activity.SLEEPING)
        DiagLog.i("App", "Ustawienia otwarte – robot wstrzymany")
    }

    /** Wyjście z ustawień: kamera i rozmowa wracają. */
    fun resume() {
        if (!paused || !scope.isActive || Privacy.active(activity)) return
        paused = false
        faces.start()
        setActivity(Activity.IDLE)
        setEmotion(Emotion.NEUTRAL)
        conversationJob = scope.launch { conversationLoop() }
        DiagLog.i("App", "Ustawienia zamknięte – robot wznowiony")
    }

    private var stopped = false
    fun stop() {
        if (stopped) return
        stopped = true
        paused = true
        started = false
        scope.cancel()
        ear.requestStop()
        live?.end("zamknięcie aplikacji")
        forgetContext()
        player.close()
        faces.stop()
        people.close()
        speech.shutdown()
        robot.stop()
    }

    private fun refreshStatus() {
        val ai = aiStatus.ifBlank { "AI: ${settings.routerMode.label}" }
        _ui.update {
            it.copy(
                status = "${profile.label} · $robotStatus · $ai",
                ticker = it.ticker.copy(model = aiStatus, mode = settings.routerMode.label, robot = robotStatus),
            )
        }
    }

    // --- Pasek informacji ------------------------------------------------------

    private fun setActivity(a: Activity) = _ui.update { it.copy(ticker = it.ticker.copy(activity = a)) }

    private fun event(text: String) {
        DiagLog.i("Zdarzenie", text)
        _ui.update { it.copy(ticker = it.ticker.withEvent(text)) }
    }

    /** Informacja techniczna – widoczna w pasku tylko w trybie debug. */
    private fun tech(key: String, value: String?) {
        // do dziennika tylko rzadkie i ważne (bez poziomów mikrofonu co 0,5 s)
        if (key in LOGGED_TECH && _ui.value.ticker.tech[key] != value) DiagLog.i("Tech", "$key: $value")
        _ui.update { it.copy(ticker = it.ticker.withTech(key, value)) }
    }

    private fun setDebug(on: Boolean) {
        settings.debugMode = on
        _ui.update { it.copy(ticker = it.ticker.copy(debug = on)) }
    }

    // --- Ustawienia (okno po przytrzymaniu palca) --------------------------------

    /** Test połączenia z modelami (przycisk w ustawieniach) – dokładny wynik albo błąd każdego z nich. */
    suspend fun testProviders(): List<String> {
        val all = router.all()
        if (all.isEmpty()) return listOf("Żaden dostawca nie jest dozwolony w ograniczeniach AI.")
        if (all.none { it.isConfigured() }) return listOf("Brak kluczy dla dozwolonych dostawców AI.")
        val inMode = router.order().map { it.id }.toSet()
        val tools = catalog()
        val toolSpecs = tools.map { it.toSpec() }
        val mcpCount = mcp.tools().size
        val lines = mutableListOf<String>()
        lines += "Tryb: ${settings.routerMode.label} → w rozmowie: ${router.order().joinToString(" → ") { it.label }.ifBlank { "nic" }}"
        if (settings.routerMode != LlmRouter.Mode.AUTO) lines += "⚠️ Tryb inny niż Automatycznie – część modeli nie jest używana w rozmowie."
        lines += "Narzędzia: ${tools.size} (w tym MCP: $mcpCount). " + mcp.statuses.joinToString("; ") { (if (it.ok) "✅ " else "❌ ") + it.text }.ifBlank { "Brak serwerów MCP (dodaj i Zapisz)." }
        for (p in all) {
            if (!settings.allowsAi(p.id)) { lines += "• ${p.label}: wyłączony w ograniczeniach AI"; continue }
            if (!p.isConfigured()) { lines += "• ${p.label}: brak klucza"; continue }
            val used = if (p.id in inMode) "" else " (nieużywany w tym trybie)"
            fun fail(e: Exception) = if (e is ProviderException) "❌ ${router.describe(e)} [${e.message?.take(140)}]" else "❌ ${e.message?.take(140)}"
            val t0 = SystemClock.uptimeMillis()
            val basic = try {
                val r = p.complete(ChatRequest("Odpowiadasz jednym słowem.", listOf(ChatMessage.user("Napisz: OK")), emptyList(), 50))
                "✅ ${SystemClock.uptimeMillis() - t0} ms „${r.text.take(20)}”"
            } catch (e: Exception) { fail(e) }
            lines += "• ${p.label}$used: $basic"
            // każdy model osobno tylko przy problemie – test nie powinien sam wyczerpywać limitu na minutę
            if (p is GeminiProvider && (!basic.startsWith("✅") || SystemClock.uptimeMillis() - t0 > 4_000)) {
                // Każdy model Gemini osobno – żeby było widać, który ma limit, który jest przeciążony, a który wycofany
                for (m in GeminiModels.candidates(settings.geminiModel)) {
                    if (!settings.allowsAi(p.id)) break
                    val tm = SystemClock.uptimeMillis()
                    val r = try {
                        p.completeWith(m, ChatRequest("Odpowiadasz jednym słowem.", listOf(ChatMessage.user("Napisz: OK")), emptyList(), 50))
                        "✅ ${SystemClock.uptimeMillis() - tm} ms"
                    } catch (e: Exception) { fail(e) }
                    lines += "   model $m: $r"
                }
            }
            if (!basic.startsWith("✅") || !settings.allowsAi(p.id)) continue
            // Drugi test: z pełną listą narzędzi (wbudowane + MCP) – czy model je przyjmuje
            val t1 = SystemClock.uptimeMillis()
            val withTools = try {
                val r = p.complete(
                    ChatRequest("Odpowiadasz jednym słowem. Nie używaj narzędzi.", listOf(ChatMessage.user("Napisz: OK")), toolSpecs, 50),
                )
                "✅ przyjmuje ${toolSpecs.size} narzędzi (${SystemClock.uptimeMillis() - t1} ms)" + if (r.toolCalls.isNotEmpty()) " – od razu wywołał ${r.toolCalls.first().name}" else ""
            } catch (e: Exception) { fail(e) }
            lines += "   z narzędziami: $withTools"
        }
        lines += if (!settings.allowsAi("gemini") || settings.geminiKey.isBlank()) "• Gemini niedostępne (zapas: Google News + Wikipedia)"
        else "• Wyszukiwarka Google (przez Gemini): " + builtInTools.filterIsInstance<WebSearchTool>().single().testGoogle()
        lines += "Pogoda, Google News i Wikipedia nie wymagają klucza."
        DiagLog.i("Test", "Zakończono sprawdzanie dostawców AI: ${all.size}")
        return lines
    }

    /** Raport do wysłania (ustawienia → Logi): wersja, telefon, ustawienia bez kluczy + dziennik. */
    fun diagnosticReport(): String = LogShare.report(activity, settings, profile, router.order().map { it.label })

    private val logUploader = LogUploader(settings)
    private var lastAutoUploadAt = 0L
    private var errorsAtLastUpload = 0

    /** Przycisk „Wyślij logi na GitHub” w ustawieniach. */
    suspend fun uploadLogs(): String = logUploader.upload(diagnosticReport(), "ręcznie").message

    /** Automatyczna wysyłka: po awarii poprzedniego uruchomienia i po nowych błędach (najwyżej co 10 min). */
    private suspend fun autoUploadWatcher() {
        if (settings.logAutoUpload && logUploader.isConfigured() && DiagLog.previousRunCrashed()) {
            logUploader.upload(diagnosticReport(), "awaria poprzedniego uruchomienia")
        }
        var liveSize = -1
        while (scope.isActive) {
            delay(60_000)
            val now = SystemClock.uptimeMillis()
            // Tryb debug = tryb deweloperski: log na żywo co minutę (tylko gdy coś przybyło)
            if (settings.debugMode && logUploader.isConfigured()) {
                val report = diagnosticReport()
                if (report.length != liveSize) {
                    val r = logUploader.uploadLive(report)
                    if (r is LogUploader.Result.Ok) liveSize = report.length
                    tech("Logi", if (r is LogUploader.Result.Ok) "na żywo OK" else r.message)
                }
            }
            if (!settings.debugMode && DiagLog.errorCount > errorsAtLastUpload && now - lastAutoUploadAt > 10 * 60_000L &&
                settings.logAutoUpload && logUploader.isConfigured()
            ) {
                lastAutoUploadAt = now
                errorsAtLastUpload = DiagLog.errorCount
                logUploader.upload(diagnosticReport(), "automatycznie po błędach")
            }
        }
    }

    fun sttOptions(): List<SpeechOption> = speech.recognizers()
    fun ttsOptions(): List<SpeechOption> = speech.ttsEngines()

    /** Wywoływane po zapisaniu ustawień: odświeża pasek i – gdy trzeba – usługi mowy. */
    fun onSettingsSaved(speechChanged: Boolean) {
        forgetContext()
        liveModelOk = null
        liveFailUntil = 0L
        _ui.update { it.copy(ticker = it.ticker.copy(debug = settings.debugMode), showCamera = settings.showCameraPreview) }
        mcp.refresh()
        if (speechChanged) {
            speech.reload()
            event("Zmieniono ustawienia mowy")
        }
        refreshStatus()
    }

    // Mina i gest przychodzą jako znacznik w odpowiedzi ([happy nod]), a data/godzina jest w prompcie –
    // dzięki temu zwykła odpowiedź to jedno zapytanie do AI, bez rund narzędzi `express` / `get_current_time`.
    private fun buildTools(): List<AssistantTool> = listOfNotNull(
        LookTool({ faces.faces.value }, { faces.scene.value }, { faces.readText() }),
        WeatherTool { settings.homeCity },
        WebSearchTool({ if (settings.allowsAi("gemini")) settings.geminiKey else "" }, { settings.geminiModel }),
        ScreenTool(settings),
    ) + memory.tools + agenda.tools + player.tools

    // --- Wzrok ---------------------------------------------------------------

    /** Zachowania głowy, gdy człowieka nie widać (spojrzenie tam, gdzie poszedł; rozglądanie). */
    private suspend fun headLoop() {
        var lastMode = head.mode
        while (scope.isActive) {
            delay(100)
            if (paused || asleep) continue
            head.tick()
            if (head.mode != lastMode) {
                lastMode = head.mode
                tech("Głowa", head.mode.label)
            }
        }
    }

    private fun onFace(f: FaceObservation) {
        val now = SystemClock.uptimeMillis()
        if (!f.present) head.onFace(f)
        if (f.present) {
            lastFaceAt = now
            if (faceSince == 0L) faceSince = now
            if (asleep) wakeUp()
            head.onFace(f)
            _gaze.value = Offset(f.x * 0.6f, f.y * 0.6f)
        } else {
            faceSince = 0L
            _gaze.value = Offset.Zero
        }
    }

    private suspend fun sleepWatcher() {
        while (scope.isActive) {
            delay(2000)
            if (!asleep && SystemClock.uptimeMillis() - lastFaceAt > Config.SLEEP_AFTER_MS) {
                asleep = true
                setActivity(Activity.SLEEPING)
                event("Nikogo nie ma – zasypiam")
                head.reset()
                gesture("sleep", pauseMs = Long.MAX_VALUE / 4)
                setEmotion(Emotion.SLEEPY)
            }
        }
    }

    private fun wakeUp() {
        asleep = false
        setActivity(Activity.IDLE)
        event("Widzę Cię – budzę się")
        head.pauseFor(0)
        gesture("wake")
        setEmotion(Emotion.HAPPY, holdMs = 1500)
    }

    // --- Rozmowa -------------------------------------------------------------

    private fun faceEngaged(now: Long): Boolean {
        val f = faces.faces.value
        return f.present && f.attentive && faceSince != 0L && now - faceSince > Config.ENGAGE_AFTER_MS
    }

    private suspend fun conversationLoop() {
        while (currentCoroutineContext().isActive && !paused && !Privacy.active(activity)) {
            val now = SystemClock.uptimeMillis()
            val engaged = faceEngaged(now)
            val someoneHere = now - lastFaceAt < 3_000
            val trigger = if (speech.canListen && !speech.speaking.value) policy.next(now, someoneHere, engaged, asleep) else null

            if (trigger == null) {
                // W spoczynku: głośność (gdy ktoś patrzy na robota) i słowo budzące (zawsze, jeśli włączone)
                val wantVad = policy.wantsVoiceDetection(engaged, asleep) && !speech.speaking.value
                val wantEar = !player.playing && !speech.speaking.value && (wantVad || settings.wakeWord)
                ear.vadEnabled = wantVad
                ear.wakeEnabled = settings.wakeWord
                if (wantEar && !ear.isRunning) ear.start()
                if (!wantEar && ear.isRunning) ear.stop()
                if (!wantVad && _ui.value.listening) _ui.update { it.copy(listening = false) }
                delay(100)
                continue
            }

            policy.onListened()
            if (conversation.expired()) forgetContext() else nextTurn()
            if (trigger == ListenPolicy.Trigger.WAKE) {
                event("Usłyszałem swoje imię")
                if (asleep) wakeUp()
            }
            player.conversation(true)
            try {
                if (useLive()) {
                    // Podczas łączenia z Live zachowaj początek wypowiedzi.
                    if (trigger != ListenPolicy.Trigger.WAKE) {
                        if (!ear.isRunning) ear.start()
                        ear.startCapture(includeRecent = trigger == ListenPolicy.Trigger.VOICE)
                    }
                    if (liveConversation(trigger)) continue
                    ear.takeCapture()
                }
                ear.stop()
                converse(trigger)
            } finally {
                player.conversation(false)
            }
        }
    }

    private fun journal(question: String, answer: String) {
        if (paused || Privacy.active(activity)) return
        val owner = conversation
        DiagLog.i("Rozmowa", "Tura zakończona: odpowiedź=${answer.isNotBlank()}, zapis=${turn.hasWrites}")
        scope.launch(Dispatchers.IO) {
            if (conversation !== owner || paused || Privacy.active(activity)) return@launch
            if (question.isNotBlank()) memory.journal("user", question)
            if (conversation !== owner || paused || Privacy.active(activity)) return@launch
            if (answer.isNotBlank()) memory.journal("assistant", answer)
        }
    }

    private fun useLive(): Boolean =
        settings.liveVoice && settings.allowsAi("gemini") && settings.geminiKey.isNotBlank() && SystemClock.uptimeMillis() >= liveFailUntil

    /**
     * Rozmowa na żywo przez Gemini Live: trwa, dopóki rozmawiacie (koniec po ciszy, pożegnaniu albo dotyku).
     * Zwraca false, gdy połączenia nie było – wtedy mózg odpowiada zwykłym trybem.
     */
    private suspend fun liveConversation(trigger: ListenPolicy.Trigger): Boolean {
        tech("Słucham, bo", trigger.label)
        setEmotion(Emotion.LISTENING)
        setActivity(Activity.LISTENING)
        _ui.update { it.copy(listening = true, caption = "") }
        val now0 = SystemClock.uptimeMillis()
        val owner = conversation
        fun active() = owner === conversation && !paused && !Privacy.active(activity) && settings.allowsAi("gemini")
        val heard = StringBuilder()
        val said = StringBuilder()
        var complete = false
        var interrupted = false
        var newTurn = true
        var speakingNow = false
        var lastBeatAt = 0L
        val listener = object : LiveSession.Listener {
            override fun onConnected(model: String, echoCancel: Boolean) {
                tech("Rozmowa", "Gemini Live: $model, wycinanie echa: ${if (echoCancel) "tak" else "nie"}")
                tech("LLM czas", "${SystemClock.uptimeMillis() - now0} ms do połączenia")
                if (model != liveModelOk) event("Rozmowa na żywo: $model")
            }
            override fun onHeard(text: String, finished: Boolean) {
                if (!active()) return
                complete = finished
                heard.append(text)
                val h = heard.toString().trim()
                _ui.update { it.copy(caption = "„${h.takeLast(140)}”", ticker = it.ticker.copy(heard = h.takeLast(200))) }
            }
            override fun onSaid(text: String) {
                if (!active()) return
                if (newTurn) { said.clear(); newTurn = false }
                said.append(text)
                _ui.update { it.copy(caption = said.toString().trim().takeLast(160)) }
            }
            override fun onInterrupted() {
                interrupted = true
            }
            override fun onTurnComplete() {
                if (!active()) return
                val question = heard.toString().trim()
                val answer = if (newTurn || interrupted) "" else said.toString().trim()
                owner.record(question, answer)
                journal(question, answer)
                nextTurn()
                heard.clear()
                complete = false
                interrupted = false
                newTurn = true
                if (_ui.value.emotion == Emotion.LISTENING || _ui.value.emotion == Emotion.THINKING) setEmotion(Emotion.NEUTRAL)
            }
            override fun onLevel(speaking: Boolean, level: Float) {
                val now = SystemClock.uptimeMillis()
                if (speaking != speakingNow) {
                    speakingNow = speaking
                    _ui.update { it.copy(speaking = speaking, listening = !speaking) }
                    setActivity(if (speaking) Activity.SPEAKING else Activity.LISTENING)
                }
                if (speaking && level > 0.12f && now - lastBeatAt > 170) {
                    lastBeatAt = now
                    _ui.update { it.copy(speechBeat = SpeechBeat(++beatSeq, 1)) }
                }
            }
            override fun onExpress(emotion: Emotion, gesture: String?) {
                setEmotion(emotion, holdMs = 4000)
                gesture?.let {
                    this@DeskMateBrain.gesture(it)
                    event("Gest: ${GESTURE_NAMES[it] ?: it}")
                }
            }
            override fun onTool(name: String, ok: Boolean, ms: Long) {
                event("Narzędzie $name ${if (ok) "✓" else "✗"} ($ms ms)")
            }
            override fun onInfo(text: String) = event(text)
        }
        val session = LiveSession(
            audioManager = activity.getSystemService(android.media.AudioManager::class.java),
            apiKey = settings.geminiKey,
            models = LiveModels.candidates(liveModelOk ?: settings.liveModel),
            voice = settings.liveVoiceName,
            systemPrompt = Config.livePrompt(whereIsPerson = head.whereIsPerson()),
            tools = catalog() + ExpressTool { _, _ -> },
            bind = ::guarded,
            context = owner::snapshot,
            permitted = ::active,
            hasWrites = { turn.hasWrites },
            scope = scope,
            listener = listener,
        )
        if (now0 - liveHandleAt < LIVE_CONTEXT_KEEP_MS) session.resumeHandle = liveHandle
        live = session
        val outcome = try {
            session.run(
                preRoll = {
                    val pre = ear.takeCapture()
                    ear.stop()
                    if (pre.isNotEmpty()) tech("Nasłuch", "do rozmowy: ${pre.size * 80} ms nagrania sprzed połączenia")
                    pre
                },
                shouldEnd = { paused },
            )
        } finally {
            live = null
        }
        if (!active()) return true
        liveHandle = if (outcome is LiveSession.Outcome.Ended) session.resumeHandle else null
        liveHandleAt = SystemClock.uptimeMillis()
        _ui.update { it.copy(speaking = false, listening = false) }
        setActivity(Activity.IDLE)
        if (_ui.value.emotion == Emotion.LISTENING || _ui.value.emotion == Emotion.THINKING) setEmotion(Emotion.NEUTRAL)
        return when (outcome) {
            LiveSession.Outcome.Disconnected -> {
                liveFailUntil = SystemClock.uptimeMillis() + LIVE_RETRY_AFTER_MS
                val question = heard.toString().trim()
                DiagLog.i("Rozmowa", "Live zerwane: pełna transkrypcja=$complete, operacje=${turn.hasWrites}")
                when {
                    turn.hasWrites -> {
                        val status = turn.summary()
                        owner.record(question, status)
                        journal(question, status)
                        _ui.update { it.copy(caption = status) }
                        speakInterruptible(status)
                    }
                    question.isBlank() || interrupted -> Unit
                    complete -> respond(question)
                    else -> speakInterruptible("Połączenie przerwane. Powtórz proszę polecenie.")
                }
                true
            }
            is LiveSession.Outcome.Unavailable -> {
                liveFailUntil = SystemClock.uptimeMillis() + LIVE_RETRY_AFTER_MS
                event("Gemini Live niedostępny (${outcome.reason}) – zwykły tryb")
                DiagLog.w("Rozmowa", "Live niedostępny: ${outcome.reason}")
                tech("Rozmowa", "zwykły tryb: ${outcome.reason}")
                _ui.update { it.copy(caption = "Powtórz proszę polecenie.") }
                false
            }
            is LiveSession.Outcome.Ended -> {
                liveModelOk = session.model ?: liveModelOk
                DiagLog.i("Rozmowa", "Koniec rozmowy Live: ${outcome.reason} (${(SystemClock.uptimeMillis() - now0) / 1000} s)")
                scope.launch {
                    delay(3000)
                    if (live == null && _ui.value.ticker.activity == Activity.IDLE) _ui.update { it.copy(caption = "") }
                }
                true
            }
        }
    }

    /** Jedna wymiana: słuchanie → (polecenie lokalne | model AI) → odpowiedź. */
    private suspend fun converse(trigger: ListenPolicy.Trigger) {
        tech("Słucham, bo", trigger.label)
        setEmotion(Emotion.LISTENING)
        setActivity(Activity.LISTENING)
        _ui.update { it.copy(listening = true) }
        val heard = speech.listenOnce(
            onPartial = { part -> _ui.update { it.copy(caption = "„$part…”") } },
            onSpeechEnd = {
                setEmotion(Emotion.THINKING)
                setActivity(Activity.THINKING)
            },
        )
        _ui.update { it.copy(listening = false) }
        setActivity(Activity.IDLE)

        DiagLog.i("Rozmowa", "Słuchanie (${trigger.label}) → ${if (heard.isNullOrBlank()) "cisza/brak" else "rozpoznano"}")
        if (heard.isNullOrBlank()) {
            // Cisza – NIE słuchamy od nowa; czekamy na nowy sygnał (głos, dotyk)
            setEmotion(Emotion.NEUTRAL)
            if (trigger == ListenPolicy.Trigger.VOICE || trigger == ListenPolicy.Trigger.TAP) {
                _ui.update { it.copy(caption = "") }
            }
            return
        }

        respond(heard)
    }

    private suspend fun performLocal(action: VoiceCommands.Action): String {
        if (action.tool in setOf("set_timer", "note_save") && !memory.owner()) {
            return "Odblokuj telefon i włącz profil właściciela w ustawieniach Pamięć i zwyczaje."
        }
        val tool = if (action.tool == "set_timer") agenda.localTimer
            else builtInTools.singleOrNull { it.name == action.tool } ?: return "Ta funkcja jest niedostępna."
        if (action.tool == "get_weather" && settings.homeCity.isBlank()) {
            return "Wpisz swoją miejscowość w ustawieniach pogody."
        }
        val result = try {
            turn.guard(tool).run(action.args)
        } catch (e: pl.arekp.deskmate.ai.llm.ProviderException) {
            DiagLog.w("Lokalnie", "${action.tool}: ${e.kind}")
            return "Nie udało się pobrać pogody. Sprawdź połączenie z internetem."
        } catch (e: java.io.IOException) {
            DiagLog.w("Lokalnie", "${action.tool}: ${e.javaClass.simpleName}")
            return "Nie udało się wykonać polecenia. Sprawdź połączenie."
        }
        if (result.isError) return result.text
        if (action.tool == "set_timer" && result.text.endsWith("przybliżony")) {
            return "${action.confirmation} Telefon może powiadomić z opóźnieniem."
        }
        return action.confirmation ?: result.text
    }

    private suspend fun respond(heard: String) {
        val owner = conversation
        val current = turn
        liveHandle = null
        _ui.update { it.copy(caption = "„$heard”", ticker = it.ticker.copy(heard = heard)) }

        val action = VoiceCommands.action(heard)
        if (action != null) {
            setEmotion(Emotion.THINKING)
            setActivity(Activity.THINKING)
            val reply = try { performLocal(action) } finally { setActivity(Activity.IDLE) }
            if (current !== turn || owner !== conversation || paused || Privacy.active(activity)) return
            setEmotion(Emotion.NEUTRAL)
            _ui.update { it.copy(caption = reply) }
            answerWasCut = speakInterruptible(reply)
            // Nie przenoś treści lokalnych notatek ani przypomnień do historii wysyłanej do AI.
            return
        }

        if (VoiceCommands.isStop(heard)) {
            player.stop()
            event("Zatrzymano")
            answerWasCut = false
            setEmotion(Emotion.NEUTRAL)
            return
        }
        VoiceCommands.debugToggle(heard)?.let { on ->
            setDebug(on)
            event(if (on) "Tryb debug włączony" else "Tryb debug wyłączony")
            setEmotion(Emotion.HAPPY, holdMs = 1500)
            speakInterruptible(if (on) "Tryb debug włączony." else "Tryb debug wyłączony.")
            return
        }
        val localAnswer = VoiceCommands.localAnswer(heard)
        if (localAnswer != null || !router.isAnyConfigured()) {
            val local = localAnswer ?: "Rozumiem podstawowe polecenia. Powiedz „co potrafisz”. Do swobodnej rozmowy włącz AI w ustawieniach."
            if (localAnswer != null) {
                owner.record(heard, local)
                journal(heard, local)
            }
            tech("LLM czas", "0 ms (odpowiedź lokalna)")
            setEmotion(Emotion.HAPPY, holdMs = 2000)
            _ui.update { it.copy(caption = local) }
            answerWasCut = speakInterruptible(local)
            return
        }

        setEmotion(Emotion.THINKING)
        setActivity(Activity.THINKING)
        val askedAt = SystemClock.uptimeMillis()
        val question = if (answerWasCut) "(Przerwałem Ci poprzednią odpowiedź.) $heard" else heard
        answerWasCut = false
        val raw = assistant.ask(question, owner.snapshot())
        currentCoroutineContext().ensureActive()
        if (owner !== conversation || current !== turn || paused || Privacy.active(activity)) return
        tech("LLM czas", "${SystemClock.uptimeMillis() - askedAt} ms")
        DiagLog.i("Rozmowa", "Odpowiedź (${SystemClock.uptimeMillis() - askedAt} ms)")
        val expr = Expression.parse(ReasoningFilter.clean(raw))
        val answer = SpeechText.completeSentences(expr.text).ifBlank { "Hmm." }
        if (expr.emotion != null) setEmotion(expr.emotion, holdMs = 4000)
        else if (_ui.value.emotion == Emotion.THINKING) setEmotion(Emotion.NEUTRAL)
        expr.gesture?.let {
            gesture(it)
            event("Gest: ${GESTURE_NAMES[it] ?: it}")
        }
        _ui.update { it.copy(caption = answer) }
        answerWasCut = speakInterruptible(answer)
        if (owner === conversation && !paused && !Privacy.active(activity)) {
            if (!answerWasCut) owner.record(heard, answer)
            journal(heard, if (answerWasCut) "" else answer)
        }
    }

    // --- Dotyk, emocje, gesty --------------------------------------------------

    /** Ktoś macha – przywitaj się (najwyżej raz na [Config.WAVE_GREET_COOLDOWN_MS]). */
    private fun onWave() {
        if (paused) return
        // Podczas mówienia machanie = przerwanie, ale dopiero po 1 s (żeby gest sprzed odpowiedzi nie uciął jej na starcie)
        if (interruptRequest != null) {
            if (SystemClock.uptimeMillis() - speakStartedAt > Config.WAVE_INTERRUPT_AFTER_MS) requestInterrupt("machanie")
            return
        }
        if (live != null) return
        event("Widzę machanie")
        val now = SystemClock.uptimeMillis()
        lastFaceAt = now
        if (asleep) wakeUp()
        val act = _ui.value.ticker.activity
        if (act != Activity.IDLE || now - lastWaveAt < Config.WAVE_GREET_COOLDOWN_MS) return
        lastWaveAt = now
        setEmotion(Emotion.EXCITED, holdMs = 2500)
        gesture("happy")
        scope.launch {
            setActivity(Activity.SPEAKING)
            speech.say(GREETINGS.random())
            if (_ui.value.ticker.activity == Activity.SPEAKING) setActivity(Activity.IDLE)
        }
    }

    /** Dotknięcie ekranu: przerwij mówienie albo zacznij słuchać od razu. */
    fun onTap() {
        live?.let {
            it.end("dotyk")
            event("Koniec rozmowy (dotyk)")
            return
        }
        if (requestInterrupt("dotyk")) return
        if (_ui.value.ticker.activity == Activity.IDLE || asleep) {
            if (asleep) wakeUp()
            policy.onTap()
            event("Dotyk – słucham")
        }
    }

    /** Zgłasza przerwanie; true, jeśli robot właśnie mówił. */
    private fun requestInterrupt(reason: String): Boolean {
        val req = interruptRequest ?: return false
        return req.complete(reason)
    }

    /**
     * Mówi [text], ale da się mu przerwać (dotyk, ręka, a w ustawieniach też głos).
     * Zwraca true, gdy przerwano – wtedy od razu słuchamy nowego pytania.
     */
    private suspend fun speakInterruptible(text: String): Boolean = coroutineScope {
        val req = CompletableDeferred<String>()
        speakStartedAt = SystemClock.uptimeMillis()
        interruptRequest = req
        val mic = if (settings.bargeInVoice) {
            BargeInMic(onSpeech = { requestInterrupt("głos") }, onInfo = { k, v -> tech(k, v) }).also { it.start() }
        } else null
        val watcher = launch {
            val reason = req.await()
            event("Przerwano ($reason) – słucham")
            speech.stopSpeaking()
        }
        setActivity(Activity.SPEAKING)
        try {
            speech.say(text)
        } finally {
            interruptRequest = null
            mic?.requestStop()
            watcher.cancel()
            mic?.stop()
        }
        setActivity(Activity.IDLE)
        val interrupted = req.isCompleted
        if (interrupted) policy.onInterrupted() else policy.onAnswered(SystemClock.uptimeMillis())
        interrupted
    }

    private fun onTouch() {
        event("Ktoś mnie pogłaskał")
        if (asleep) wakeUp()
        setEmotion(Emotion.HAPPY, holdMs = 2500)
    }

    private fun gesture(name: String, pauseMs: Long = Config.GESTURE_PAUSE_MS) {
        head.pauseFor(pauseMs)
        robot.send("G $name")
    }

    private fun setEmotion(emotion: Emotion, holdMs: Long = 0) {
        resetEmotionJob?.cancel()
        _ui.update { it.copy(emotion = emotion) }
        if (holdMs > 0) {
            resetEmotionJob = scope.launch {
                delay(holdMs)
                if (!asleep) _ui.update { it.copy(emotion = Emotion.NEUTRAL) }
            }
        }
    }

    private companion object {
        /** „A 12.5 -3.0” → (12.5, -3.0); null przy błędzie. */
        fun parsePose(line: String): Pair<Float, Float>? {
            val parts = line.trim().split(' ')
            if (parts.size < 3) return null
            val p = parts[1].toFloatOrNull() ?: return null
            val t = parts[2].toFloatOrNull() ?: return null
            return p to t
        }
        /** Kolejna rozmowa Live w tym czasie pamięta poprzednią (wznowienie sesji). */
        const val LIVE_CONTEXT_KEEP_MS = 10 * 60_000L
        const val LIVE_RETRY_AFTER_MS = 3 * 60_000L
        val LOGGED_TECH = setOf("Rozmowa", "STT", "TTS", "STT czas", "TTS czas", "LLM czas", "Słucham, bo", "Wzrok")
        val GREETINGS = listOf("Cześć!", "Hej, hej!", "O, cześć! Miło Cię widzieć.", "Witaj!")
        val GESTURE_NAMES = mapOf(
            "nod" to "kiwam głową",
            "shake" to "kręcę głową",
            "happy" to "radość",
            "sad" to "smutek",
            "curious" to "ciekawość",
        )
    }
}
