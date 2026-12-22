package pl.arekp.deskmate

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.DisposableEffect
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.arekp.deskmate.ui.CameraPip
import pl.arekp.deskmate.ui.EyesScreen
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import pl.arekp.deskmate.ui.SettingsActions
import pl.arekp.deskmate.ui.SettingsScreen
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf

class MainActivity : ComponentActivity() {

    private lateinit var brain: DeskMateBrain
    private enum class Page(val label: String) {
        MEMORY("Pamięć i zwyczaje"), TIME("Alarmy i kalendarz"), MUSIC("Muzyka i start"), PEOPLE("Osoby")
    }
    private var page by mutableStateOf<Page?>(null)
    private var showSettings by mutableStateOf(false)
    private var privateMode by mutableStateOf(false)
    private var saveError by mutableStateOf(false)

    private fun changePrivacy(enabled: Boolean) {
        privateMode = true
        page = null
        saveError = !Privacy.set(this, enabled)
        if (enabled) brain.player.stop()
        brain.stop()
        if (!saveError) recreate()
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (privateMode) return@registerForActivityResult
            if (result.values.all { it }) {
                brain.start()
                if (page != null) brain.pause()
            } else {
                Toast.makeText(this, "Bez uprawnień do kamery, mikrofonu i Bluetooth robot nie zadziała.", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        Settings(this).let { s -> DiagLog.init(filesDir) { LogShare.secretsOf(s) } }
        privateMode = Privacy.active(this)
        brain = DeskMateBrain(this)
        brain.player.onReturnToFace = { page = null; showSettings = false }
        setContent {
            val state by brain.ui.collectAsStateWithLifecycle()
            var settingsReload by remember { mutableIntStateOf(0) }

            // Ustawienia = robot wstrzymany (oczy zamknięte, bez słuchania i mówienia, kamera wyłączona)
            LaunchedEffect(showSettings, page, privateMode) {
                if (privateMode || page != null || showSettings) brain.pause() else brain.resume()
            }

            // Kopia konfiguracji: systemowy wybór pliku (zapis / odczyt)
            val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) {
                    val ok = runCatching {
                        val json = ConfigBackup.toJson(brain.settings.exportAll(), BuildConfig.VERSION_NAME, java.time.LocalDateTime.now().toString())
                        contentResolver.openOutputStream(uri)!!.use { it.write(json.toByteArray()) }
                    }
                    DiagLog.i("Ustawienia", "Eksport konfiguracji: ${ok.exceptionOrNull()?.message ?: "OK"}")
                    toast(if (ok.isSuccess) "Zapisano kopię konfiguracji" else "Nie udało się zapisać: ${ok.exceptionOrNull()?.message}")
                }
            }
            val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    val r = runCatching {
                        val json = contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                        brain.settings.importAll(ConfigBackup.parse(json))
                    }
                    DiagLog.i("Ustawienia", "Import konfiguracji: ${r.exceptionOrNull()?.message ?: "OK"}")
                    if (r.isSuccess) {
                        settingsReload++
                        brain.onSettingsSaved(speechChanged = true)
                        toast("Wczytano konfigurację")
                    } else {
                        toast("Nie wczytano: ${r.exceptionOrNull()?.message}")
                    }
                }
            }

            if (privateMode || page != null) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.padding(12.dp)) {
                            if (privateMode && page == null) {
                                Text("Prywatność • kamera i nasłuch zablokowane")
                                if (saveError) {
                                    Text("Nie udało się zapisać ustawienia. Blokada może nie przetrwać restartu.")
                                    Button(onClick = { changePrivacy(true) }) { Text("Ponów zapis blokady") }
                                }
                                Button(onClick = { changePrivacy(false) }) { Text("Włącz kamerę i mikrofon") }
                                if (!saveError) TextButton(onClick = { page = Page.MEMORY }) {
                                    Text("Lokalna pamięć i alarmy")
                                }
                            } else {
                                BackHandler { page = null }
                                Row(Modifier.horizontalScroll(rememberScrollState())) {
                                    Button(onClick = { page = null }) { Text("Wróć") }
                                    Page.entries.filter { !privateMode || it == Page.MEMORY || it == Page.TIME }.forEach { item ->
                                        TextButton(onClick = { page = item }, enabled = page != item) { Text(item.label) }
                                    }
                                    if (privateMode) Text("Prywatność aktywna")
                                    else TextButton(onClick = { changePrivacy(true) }) { Text("Prywatność") }
                                }
                                Box(Modifier.fillMaxSize()) {
                                    when (page) {
                                        Page.MEMORY -> brain.memory.Panel(brain::forgetContext)
                                        Page.TIME -> brain.agenda.Panel()
                                        Page.MUSIC -> brain.player.Panel()
                                        Page.PEOPLE -> {
                                            LaunchedEffect(Unit) { brain.pause(); brain.enrollmentCamera(true) }
                                            DisposableEffect(Unit) { onDispose { brain.enrollmentCamera(false) } }
                                            brain.people.Panel()
                                        }
                                        null -> Unit
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (showSettings) {
                SettingsScreen(
                    settings = brain.settings,
                    actions = remember {
                        SettingsActions(
                            sttOptions = brain.sttOptions(),
                            ttsOptions = brain.ttsOptions(),
                            testModels = { brain.testProviders() },
                            testMcp = { brain.mcp.test(it) },
                            mcpStatus = { brain.mcp.statuses.map { (if (it.ok) "✅ " else "❌ ") + it.text } },
                            shareLogs = { LogShare.share(this@MainActivity, brain.diagnosticReport()) },
                            saveLogs = { LogShare.saveToDownloads(this@MainActivity, brain.diagnosticReport()) },
                            clearLogs = { DiagLog.clear() },
                            uploadLogs = { brain.uploadLogs() },
                            exportConfig = { exportLauncher.launch("deskmate-konfiguracja.json") },
                            importConfig = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                            appInfo = "Wersja ${BuildConfig.VERSION_NAME}, build ${BuildConfig.BUILD_NUMBER} (${BuildConfig.GIT_SHA}), " +
                                "konfiguracja v${Settings.CONFIG_VERSION}",
                        )
                    },
                    reloadKey = settingsReload,
                    onSaved = { brain.onSettingsSaved(it) },
                    onClose = { showSettings = false },
                )
            } else {
                // Dotknięcie: przerwij robota / zacznij słuchać. Przytrzymanie palca: ustawienia
                Box(Modifier.fillMaxSize()) {
                    EyesScreen(
                        state,
                        brain.gaze,
                        Modifier.pointerInput(Unit) { detectTapGestures(onTap = { brain.onTap() }, onLongPress = { showSettings = true }) },
                    )
                    if (state.showCamera) {
                        val face by brain.face.collectAsStateWithLifecycle()
                        val scene by brain.scene.collectAsStateWithLifecycle()
                        CameraPip(face, scene, brain::attachPreview, Modifier.align(Alignment.TopEnd).padding(12.dp))
                    }
                    Row(Modifier.align(Alignment.BottomStart).padding(8.dp)) {
                        TextButton(onClick = { page = Page.MEMORY }) { Text("Asystent") }
                        TextButton(onClick = { changePrivacy(true) }) { Text("Prywatność") }
                    }
                }
            }
        }

        if (privateMode) return
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) brain.start() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun onStart() {
        super.onStart()
        if (!privateMode) brain.player.onForeground()
    }

    override fun onResume() {
        super.onResume()
        if (!privateMode && !showSettings && page == null) brain.resume()
    }

    override fun onStop() {
        brain.player.onBackground()
        if (getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true) {
            brain.pause()
            brain.memory.guest()
            brain.forgetContext()
        }
        super.onStop()
    }

    override fun onDestroy() {
        brain.stop()
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun requiredPermissions(): List<String> = buildList {
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
}
