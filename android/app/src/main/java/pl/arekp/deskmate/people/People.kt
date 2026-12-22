package pl.arekp.deskmate.people

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.face.Face
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import pl.arekp.deskmate.Privacy
import pl.arekp.deskmate.ai.llm.HttpJson
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

private const val MODEL_URL = "https://raw.githubusercontent.com/estebanuri/face_recognition/dbf9732725cf1ab6e06b412651bb4858b5dfe0df/android/app/src/main/assets/mobile_face_net.tflite"
private const val MODEL_SHA256 = "b67366e085ec9f6c2afb05c10397a46edeb823367abaec77f64f5ce946ac2847"

private object LocalModelDocument : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

/** One opt-in greeting profile. Never use a match for access control. */
class People(context: Context) {
    private val app = context.applicationContext
    private val file = File(app.noBackupFilesDir, "people.tflite")
    private val store = ProfileStore(app.noBackupFilesDir)
    private val worker = Executors.newSingleThreadExecutor()
    private val lock = ReentrantLock()
    private val epoch = AtomicLong()
    private val events = MutableSharedFlow<Pair<Long, String>>(extraBufferCapacity = 1)
    val greeting: Flow<String> = events
        .filter { (id, _) -> id == epoch.get() && !Privacy.active(app) }
        .map { it.second }

    private var model: FaceModel? = null
    private var profile: Profile? = null
    private val gate = MatchGate()
    private var lastSample = -1000L
    private var sampleEpoch = 0L
    private val samples = mutableListOf<FloatArray>()
    private var enrolling by mutableStateOf<String?>(null)
    private var ready by mutableStateOf(false)
    private var saved by mutableStateOf(store.exists)
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf("")
    @Volatile private var closed = false
    @Volatile private var attempted = false

    @Synchronized private fun submit(action: () -> Unit) {
        if (!closed) worker.execute { lock.withLock { if (!closed) action() } }
    }

    private fun clearSamples() {
        samples.clear()
        enrolling = null
        gate.interrupt()
    }

    internal fun reset() {
        epoch.incrementAndGet()
        submit {
            if (enrolling != null) message = "Anulowano rejestrację."
            clearSamples()
        }
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        epoch.incrementAndGet()
        worker.execute {
            lock.withLock {
                clearSamples()
                profile = null
                model?.close()
                model = null
            }
        }
        worker.shutdown()
    }

    private fun copyModel(input: InputStream, target: File, verify: Boolean) {
        val digest = MessageDigest.getInstance("SHA-256")
        target.outputStream().use { out ->
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                check(!closed && !Privacy.active(app))
                val n = input.read(buf)
                if (n == -1) break
                total += n
                require(total <= FaceModel.MAX_BYTES)
                digest.update(buf, 0, n)
                out.write(buf, 0, n)
            }
        }
        if (verify && digest.digest().joinToString("") { "%02x".format(it) } != MODEL_SHA256)
            throw IOException("Niezgodna suma kontrolna modelu")
    }

    @Synchronized private fun load(uri: Uri? = null, download: Boolean = false) {
        val importing = download || uri != null
        if (closed || busy || Privacy.active(app) || (importing && saved)) return
        attempted = true
        if (!importing && (!file.exists() || ready)) return
        message = if (download) "Pobieram i sprawdzam plik…" else "Wczytuję model…"
        busy = true
        submit {
            val incoming = File(file.parentFile, "people.incoming")
            try {
                check(!Privacy.active(app))
                if (download) {
                    val call = HttpJson.client.newCall(Request.Builder().url(MODEL_URL).build())
                    call.timeout().timeout(60, TimeUnit.SECONDS)
                    call.execute().use { response ->
                        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                        val body = response.body ?: throw IOException("Brak pliku")
                        copyModel(body.byteStream(), incoming, verify = true)
                    }
                } else if (uri != null) {
                    require(uri.scheme == "content")
                    val stream = app.contentResolver.openInputStream(uri) ?: throw IOException("Brak pliku")
                    stream.use { copyModel(it, incoming, verify = false) }
                }
                check(!closed && !Privacy.active(app))
                val candidate = FaceModel(app, if (importing) incoming else file)
                try {
                    check(!closed && !Privacy.active(app))
                    val restored = if (store.exists) store.load(candidate) else null
                    if (importing) check(incoming.renameTo(file))
                    model?.close()
                    model = candidate
                    profile = restored
                    ready = true
                    message = "Model gotowy."
                } catch (e: Exception) {
                    candidate.close()
                    throw e
                }
            } catch (_: IOException) {
                message = if (download) "Nie udało się pobrać lub sprawdzić pliku. Sprawdź internet i spróbuj ponownie."
                else "Nie udało się odczytać pliku. Wybierz go ponownie z folderu Pobrane."
            } catch (_: Exception) {
                message = "Nie udało się wczytać modelu lub wzorca. Sprawdź plik i Usługi Google Play."
            } finally {
                incoming.delete()
                busy = false
            }
        }
    }

    private fun delete() {
        epoch.incrementAndGet()
        busy = true
        submit {
            clearSamples()
            profile = null
            try {
                store.delete()
                message = "Wzorzec usunięty."
            } catch (_: Exception) {
                message = "Błąd usuwania wzorca."
            } finally {
                saved = store.exists
                busy = false
            }
        }
    }

    /** Borrow the proxy only on CameraX's analyzer thread; never queue or retain images. */
    internal fun frame(proxy: ImageProxy, face: Face?, current: () -> Boolean) {
        if (closed || !current()) return
        if (!attempted && saved) load()
        if (!lock.tryLock()) return
        try {
            val id = epoch.get()
            if (sampleEpoch != id) {
                clearSamples()
                sampleEpoch = id
            }
            val engine = model ?: return
            val name = enrolling
            if (busy || (name == null && profile == null)) return
            val rotated = proxy.imageInfo.rotationDegrees % 180 != 0
            val w = if (rotated) proxy.height else proxy.width
            val h = if (rotated) proxy.width else proxy.height
            val box = face?.boundingBox
            if (face == null || box == null || box.width() < 100 || box.height() < 100 ||
                box.left < 0 || box.top < 0 || box.right > w || box.bottom > h ||
                abs(face.headEulerAngleY) > 15 || abs(face.headEulerAngleX) > 15 || abs(face.headEulerAngleZ) > 15
            ) {
                gate.interrupt()
                samples.clear()
                if (name != null) message = "W kadrze musi być jedna twarz. Spójrz prosto w kamerę."
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastSample < 600) return
            lastSample = now
            val sample = engine.embed(proxy, box)
            if (closed || busy || epoch.get() != id || !current()) return
            if (name != null) {
                samples += sample
                message = "Ujęcia: ${samples.size}/3"
                if (samples.size == 3) {
                    val enrolled = Profile(name, template(samples))
                    store.save(enrolled, engine)
                    if (closed || epoch.get() != id || !current()) {
                        store.delete()
                        return
                    }
                    profile = enrolled
                    saved = true
                    clearSamples()
                    message = "Zapisano wzorzec."
                }
            } else {
                val known = profile ?: return
                if (gate.accept(known.vector, sample, now)) events.tryEmit(id to "Cześć, ${known.name}!")
            }
        } catch (_: Exception) {
            clearSamples()
            saved = store.exists
            message = "Błąd modelu, zapisu lub niespójne ujęcia. Spróbuj ponownie."
        } finally {
            lock.unlock()
        }
    }

    @Composable
    fun Panel() {
        var name by remember { mutableStateOf("") }
        val links = LocalUriHandler.current
        val picker = rememberLauncherForActivityResult(LocalModelDocument) { uri ->
            if (uri != null) load(uri)
        }
        val privacy = Privacy.active(app)
        DisposableEffect(privacy) {
            if (!privacy) load()
            onDispose { reset() }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Poznajmy się • opcjonalne powitanie po imieniu")
            Text("Do rozmowy i wykrywania twarzy nic nie musisz pobierać. Powitanie nie odblokowuje telefonu ani pamięci.")
            Text("Za zgodą osoby zapisujemy zaszyfrowane imię i wzorzec z 3 ujęć, bez zdjęć.")
            if (privacy) Text("Prywatność: kamera i import wyłączone.")
            if (busy) Text("Proszę czekać…")
            Text(message)
            if (saved) {
                Text("Wzorzec zapisany. Usuń go przed zmianą modelu.")
                Button(onClick = ::delete, enabled = !busy) { Text("Usuń wzorzec i imię") }
            } else if (!privacy && enrolling == null) {
                if (!ready) {
                    Text("Pobierz raz MobileFaceNet z GitHub (estebanuri, 5 MB). Twarz rozpoznaję na telefonie.")
                    Button(onClick = { load(download = true) }, enabled = !busy) {
                        Text("Pobierz i wczytaj")
                    }
                    TextButton(enabled = !busy, onClick = {
                        if (!Privacy.active(app)) try {
                            links.openUri(MODEL_URL)
                        } catch (_: IllegalArgumentException) {
                            message = "Nie można otworzyć linku. Użyj przycisku „Pobierz i wczytaj”."
                        }
                    }) { Text("Pobierz ręcznie w przeglądarce") }
                    Text("Jeśli pobierasz ręcznie, wybierz mobile_face_net.tflite z folderu Pobrane. Używaj tylko zaufanych plików.")
                }
                TextButton(onClick = { if (!Privacy.active(app)) picker.launch(arrayOf("*/*")) }, enabled = !busy) {
                    Text(if (ready) "Zmień plik modelu" else "Wybierz plik z telefonu")
                }
                if (ready) {
                    Text("Wpisz imię, potwierdź zgodę i spójrz prosto w kamerę.")
                    OutlinedTextField(name, { if (it.length <= 24) name = it }, label = { Text("Imię") }, singleLine = true)
                    Button(enabled = !busy && name.trim().matches(Regex("[\\p{L}]+(?:[ -][\\p{L}]+)*")), onClick = {
                        val chosen = name.trim()
                        val id = epoch.get()
                        submit {
                            if (id == epoch.get() && !Privacy.active(app) && !saved) {
                                clearSamples()
                                sampleEpoch = id
                                enrolling = chosen
                                message = "Spójrz w kamerę."
                            }
                        }
                        name = ""
                    }) { Text("Zgadzam się — zapisz 3 ujęcia jako wzorzec") }
                }
            } else if (enrolling != null) {
                Button(onClick = { reset() }) { Text("Anuluj") }
            }
            if (!ready && !busy && !privacy && file.exists()) {
                Button(onClick = { load() }) { Text("Ponów wczytywanie") }
            }
        }
    }
}
