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
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.face.Face
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import pl.arekp.deskmate.Privacy
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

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

    @Synchronized private fun load(uri: Uri? = null) {
        if (closed || busy || Privacy.active(app) || (uri != null && saved)) return
        attempted = true
        if (uri == null && (!file.exists() || ready)) return
        busy = true
        submit {
            val incoming = File(file.parentFile, "people.incoming")
            try {
                check(!Privacy.active(app))
                if (uri != null) {
                    require(uri.scheme == "content")
                    app.contentResolver.openInputStream(uri)!!.use { input ->
                        incoming.outputStream().use { out ->
                            val buf = ByteArray(8192)
                            var total = 0L
                            while (!closed && !Privacy.active(app)) {
                                val n = input.read(buf)
                                if (n == -1) break
                                total += n
                                require(total <= FaceModel.MAX_BYTES)
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                check(!closed && !Privacy.active(app))
                val candidate = FaceModel(app, if (uri == null) file else incoming)
                try {
                    check(!closed && !Privacy.active(app))
                    val restored = if (store.exists) store.load(candidate) else null
                    if (uri != null) check(incoming.renameTo(file))
                    model?.close()
                    model = candidate
                    profile = restored
                    ready = true
                    message = "Model gotowy."
                } catch (e: Exception) {
                    candidate.close()
                    throw e
                }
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
            Text("Powitanie jednej osoby • tylko lokalnie, bez uwierzytelniania")
            Text("Za zgodą osoby zapisujemy zaszyfrowane imię i wzorzec z 3 ujęć, bez zdjęć.")
            if (privacy) Text("Prywatność: kamera i import wyłączone.")
            if (busy) Text("Proszę czekać…")
            Text(message)
            if (saved) {
                Text("Wzorzec zapisany. Usuń go przed zmianą modelu.")
                Button(onClick = ::delete, enabled = !busy) { Text("Usuń wzorzec i imię") }
            } else if (!privacy && enrolling == null) {
                Text("Wybierz zaufany model cech twarzy TFLite do 32 MiB. Sprawdź licencję i jakość. " +
                    "FLOAT32 RGB [1,N,N,3], N=96–224, zakres −1…1 → FLOAT32 [1,64–1024].")
                Button(onClick = { if (!Privacy.active(app)) picker.launch(arrayOf("*/*")) }, enabled = !busy) {
                    Text("Importuj model")
                }
                if (ready) {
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
