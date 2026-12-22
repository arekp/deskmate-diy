package pl.arekp.deskmate.media

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import pl.arekp.deskmate.Privacy
import pl.arekp.deskmate.ai.AssistantTool
import pl.arekp.deskmate.ai.ToolResult
import pl.arekp.deskmate.ai.enumProp
import pl.arekp.deskmate.ai.objectSchema

/** Jedna instancja na aktywność. Cykl życia i sterowanie odtwarzaczem na głównym wątku. */
class PlayerDesk(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.deskPrefs()
    private val policy = PlaybackPolicy().apply { percent = prefs.getInt("volume", 60).coerceIn(0, 100) }
    private var stations by mutableStateOf(
        prefs.getStringSet("stations", emptySet()).orEmpty().filter(::stationUrl).sorted()
    )
    private var queue by mutableStateOf(emptyList<Uri>())
    private var station by mutableStateOf<String?>(null)
    private var status by mutableStateOf("Zatrzymano")
    private var retry by mutableStateOf(false)
    private var level by mutableIntStateOf(policy.percent)
    private var closed = false
    private var foreground = false
    private var player: ExoPlayer? = null
    private val power = DeskReceiver()
    var onReturnToFace: () -> Unit = {}
    @Volatile var playing = false
        private set

    init {
        ContextCompat.registerReceiver(
            app, power, IntentFilter(Intent.ACTION_POWER_CONNECTED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun allowed() = !closed && foreground && !Privacy.active(app) && app.unlocked()

    fun onForeground() {
        if (closed || foreground) return
        foreground = true
        DeskReceiver.visible = this
        app.getSystemService(NotificationManager::class.java)?.cancel(DeskReceiver.NOTICE)
        if (DeskReceiver.pendingFace) {
            DeskReceiver.pendingFace = false
            if (allowed()) onReturnToFace()
        }
        val resume = policy.resume(prefs.getString(LAST, null), stations, prefs.getBoolean(RESUME, false), allowed())
        prefs.edit().remove(LAST).apply()
        if (resume != null) control("radio", stations.indexOf(resume) + 1)
    }

    fun onBackground() {
        if (closed || !foreground) return
        foreground = false
        if (DeskReceiver.visible === this) DeskReceiver.visible = null
        if (Privacy.active(app)) stop() else release()
    }

    fun close() {
        if (closed) return
        onBackground()
        closed = true
        app.unregisterReceiver(power)
        onReturnToFace = {}
    }

    fun conversation(active: Boolean) {
        policy.talking = active
        player?.volume = policy.volume
    }

    private fun release() {
        val old = player
        player = null
        old?.release()
        playing = false
        retry = false
        status = "Zatrzymano"
    }

    fun stop() {
        prefs.edit().remove(LAST).apply()
        release()
    }

    private fun rememberStation() {
        val last = station?.takeIf { playing && prefs.getBoolean(RESUME, false) }
        prefs.edit().putString(LAST, last).apply()
    }

    private fun failed() {
        stop()
        retry = true
        status = "Przerwano odtwarzanie. Sprawdź sieć lub dostęp do pliku."
    }

    @android.annotation.SuppressLint("UnsafeOptInUsageError")
    private fun start() {
        val radio = station
        val sources = if (radio == null) queue else listOf(Uri.parse(radio))
        // Media3 ponawia połączenia na własnym wątku, także bez kolejnego polecenia.
        val upstream = DefaultDataSource.Factory(app)
        val guarded = DataSource.Factory {
            val source = upstream.createDataSource()
            object : DataSource by source {
                override fun open(dataSpec: DataSpec): Long {
                    if (Privacy.active(app) || dataSpec.uri.scheme !in setOf("https", "content"))
                        throw IOException("Odczyt zablokowany")
                    return source.open(dataSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (Privacy.active(app)) throw IOException("Prywatność")
                    return source.read(buffer, offset, length)
                }
            }
        }
        val engine = ExoPlayer.Builder(app)
            .setMediaSourceFactory(DefaultMediaSourceFactory(guarded)).build()
        player = engine
        engine.setAudioAttributes(AudioAttributes.DEFAULT, true)
        engine.setHandleAudioBecomingNoisy(true)
        engine.volume = policy.volume
        engine.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (player === engine) failed()
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (this@PlayerDesk.player !== engine) return
                if (player.playbackState == Player.STATE_ENDED) {
                    if (radio != null) failed() else stop()
                    return
                }
                playing = player.isPlaying
                status = when {
                    !player.playWhenReady -> "Pauza"
                    !playing -> "Oczekiwanie na dźwięk"
                    radio != null -> "Radio: ${Uri.parse(radio).host}"
                    else -> "Utwór ${player.currentMediaItemIndex + 1} z ${sources.size}"
                }
                if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) rememberStation()
            }
        })
        engine.setMediaItems(sources.map { MediaItem.fromUri(it) })
        engine.prepare()
        engine.play()
    }

    private fun control(action: String, value: Int? = null): ToolResult {
        fun error(message: String): ToolResult {
            status = message
            return ToolResult.text(message, isError = true)
        }
        if (closed) return error("Odtwarzacz jest zamknięty.")
        if (action == "stop") {
            stop()
            return ToolResult.text(status)
        }
        if (!allowed()) return error("Sprawdź prywatność, blokadę i widoczność aplikacji.")
        val engine = player
        try {
            when (action) {
                "pause" -> {
                    if (engine == null) return error("Nic nie gra.")
                    engine.pause()
                    prefs.edit().remove(LAST).apply()
                }
                "next" -> {
                    if (engine == null || !engine.hasNextMediaItem()) return error("Brak kolejnego utworu.")
                    engine.seekToNextMediaItem()
                }
                "volume" -> {
                    if (value == null || value !in 0..100) return error("Podaj głośność 0–100.")
                    policy.percent = value
                    level = value
                    engine?.volume = policy.volume
                    prefs.edit().putInt("volume", value).apply()
                }
                "play", "queue", "radio" -> {
                    val url = when (action) {
                        "radio" -> stations.getOrNull((value ?: 1) - 1) ?: return error("Brak takiej stacji.")
                        "queue" -> null
                        else -> station
                    }
                    if (url == null && queue.isEmpty()) return error("Najpierw wybierz utwory.")
                    if (action == "play" && engine != null) engine.play() else {
                        stop()
                        station = url
                        start()
                    }
                    return ToolResult.text("Zlecono odtwarzanie.")
                }
                else -> return error("Nieznane polecenie.")
            }
        } catch (_: RuntimeException) {
            failed()
            return ToolResult.text(status, isError = true)
        }
        return ToolResult.text("Wykonano: $action")
    }

    val tools: List<AssistantTool> = listOf(object : AssistantTool {
        override val name = "media_control"
        override val description = "Steruj muzyką. play wznawia, queue uruchamia pliki, radio wybiera zapisaną stację."
        override val inputSchema = objectSchema(
            "action" to enumProp("Polecenie", listOf("play", "queue", "radio", "pause", "next", "stop", "volume")),
            "value" to JSONObject().put("type", "integer").put("description", "Głośność 0–100 lub numer stacji od 1 (domyślnie 1)"),
            required = listOf("action"),
        )
        override suspend fun run(input: JSONObject): ToolResult = withContext(Dispatchers.Main.immediate) {
            val action = input.optString("action")
            val value = (input.opt("value") as? Number)?.toString()?.toIntOrNull()
            if (action == "radio" && input.has("value") && value == null)
                ToolResult.text("Niepoprawny numer stacji.", isError = true)
            else control(action, value)
        }
    })

    @Composable
    fun Panel() {
        var address by remember { mutableStateOf("") }
        var volume by remember(level) { mutableFloatStateOf(level.toFloat()) }
        val localAudio = remember {
            object : ActivityResultContracts.OpenMultipleDocuments() {
                override fun createIntent(context: Context, input: Array<String>): Intent =
                    super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            }
        }
        val picker = rememberLauncherForActivityResult(localAudio) { files ->
            val audio = files.filter { it.scheme == "content" }
            if (audio.isNotEmpty()) {
                stop()
                queue = audio
                station = null
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Muzyka i radio · $status")
            Row {
                TextButton({ if (allowed()) picker.launch(arrayOf("audio/*")) }) { Text("Wybierz pliki") }
                TextButton({ control("queue") }) { Text("Kolejka (${queue.size})") }
            }
            Row {
                TextButton({ control("play") }) { Text(if (retry) "Ponów" else "Graj") }
                TextButton({ control("pause") }) { Text("Pauza") }
                TextButton({ control("next") }) { Text("Dalej") }
                Button({ stop() }) { Text("Stop") }
            }
            Text("Głośność ${volume.toInt()}%")
            Slider(volume, { volume = it }, valueRange = 0f..100f, onValueChangeFinished = {
                control("volume", volume.toInt())
                volume = policy.percent.toFloat()
            })
            OutlinedTextField(address, { address = it.trim() }, label = { Text("Bezpośredni strumień HTTPS") }, singleLine = true)
            TextButton({
                stations = (stations + address).sorted()
                prefs.edit().putStringSet("stations", stations.toSet()).apply()
                address = ""
            }, enabled = stationUrl(address) && address !in stations) { Text("Zapisz stację") }
            stations.forEachIndexed { index, url ->
                Row {
                    TextButton({ control("radio", index + 1) }) { Text("${index + 1}. ${Uri.parse(url).host}") }
                    TextButton({
                        if (station == url) {
                            stop()
                            station = null
                        }
                        stations = stations - url
                        prefs.edit().putStringSet("stations", stations.toSet()).apply()
                    }) { Text("Usuń") }
                }
            }
            DeskOptions()
        }
    }

    @Composable
    private fun DeskOptions() {
        val manager = app.getSystemService(NotificationManager::class.java)
        fun available() = manager?.areNotificationsEnabled() == true &&
            manager.getNotificationChannel(DeskReceiver.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        var notifications by remember { mutableStateOf(available()) }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            notifications = available()
        }
        Text("Tryb stacjonarny")
        Text("Na zwykłym telefonie otwórz powiadomienie. Przytrzymaj oczy, aby wrócić do ustawień.")
        for ((key, label) in listOf(
            DOCK to "Pokaż twarz po zadokowaniu lub podłączeniu zasilania",
            BOOT to "Uruchom po restarcie telefonu",
            RESUME to "Wznów ostatnio grającą stację po otwarciu aplikacji",
        )) {
            var enabled by remember(key) { mutableStateOf(prefs.getBoolean(key, false)) }
            Row {
                Checkbox(enabled, {
                    enabled = it
                    prefs.edit().putBoolean(key, it).apply()
                    if (key == RESUME) rememberStation()
                    else if (it && !available() && Build.VERSION.SDK_INT >= 33)
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                })
                Text(label)
            }
            if (enabled && key != RESUME && !notifications) Text("Powiadomienia wyłączone — sprawdź ustawienia Androida.")
        }
    }
}
