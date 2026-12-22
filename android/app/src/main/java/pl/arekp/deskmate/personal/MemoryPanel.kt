package pl.arekp.deskmate.personal

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.ZoneId

@Composable
internal fun Memory.MemoryPanel(onForget: () -> Unit) {
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text("Co pamiętam", style = MaterialTheme.typography.titleLarge)
        failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (!owner()) {
            Button(onClick = { activate() }) { Text("Gość • włącz profil właściciela") }
            return@Column
        }
        Row {
            TextButton(onClick = { guest(); onForget() }) { Text("Przejdź do gościa") }
            TextButton(onClick = { revision++ }) { Text("Odśwież") }
        }
        var prefs by remember { mutableStateOf<JSONObject?>(null) }
        var rows by remember { mutableStateOf(emptyList<Entry>()) }
        var filter by remember { mutableStateOf<Kind?>(null) }
        var date by remember { mutableStateOf("") }
        var query by remember { mutableStateOf("") }
        var edit by remember { mutableStateOf<Entry?>(null) }
        var wipe by remember { mutableStateOf(false) }

        LaunchedEffect(Unit) {
            while (owner()) delay(500)
            guest()
        }
        LaunchedEffect(revision) {
            val snapshot = access { it to entries(journal = true).sortedByDescending { e -> e.changed } }
            prefs = snapshot?.first
            rows = snapshot?.second.orEmpty()
            val expiry = rows.minOfOrNull { it.expiry }
            if (expiry != null && expiry < Long.MAX_VALUE) {
                delay((expiry - System.currentTimeMillis()).coerceAtLeast(1))
                revision++
            }
        }
        val settings = prefs ?: return@Column
        fun setting(name: String, value: Any) {
            scope.launch {
                if (access { it.put(name, value) } != null) {
                    if (name == "cloud" && value == false) onForget()
                    revision++
                }
            }
        }
        fun commit(old: Entry?, next: Entry?, request: Change? = null) {
            scope.launch {
                val saved = access(local = request?.operation == null) {
                    if (request != null && pending !== request) return@access false
                    val current = entries(journal = true)
                    if (old != null && old !in current) return@access false
                    if (next?.kind == Kind.FACT && current.any { e ->
                            e.kind == Kind.FACT && e.id != next.id && e.title.equals(next.title, true)
                        }) return@access false
                    request?.operation?.let { op ->
                        val row = checkNotNull(receipt(op.id))
                        check(row.getString("hash") == op.fingerprint && row.getBoolean("error"))
                        record(op.id, row.put("pending", false).put("error", false).put("result",
                            if (next == null) "Usunięto wpis." else "Zapisano lokalnie."))
                    }
                    if (next == null) delete(checkNotNull(old).id) else save(next)
                    true
                }
                if (saved == false) failure = "Wpis zmienił się lub klucz już istnieje. Odśwież listę."
                if (saved != true) return@launch
                pending = null
                edit = null
                revision++
                if (old != null) onForget()
            }
        }
        val zone = ZoneId.systemDefault()
        val filtered = rows.filter {
            (filter == null || it.kind == filter) && it.date(zone).toString().startsWith(date) &&
                (it.title.contains(query, true) || it.text.contains(query, true))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                Toggle("Dziennik rozmów • 30 dni", settings.optBoolean("journal")) { setting("journal", it) }
                Toggle("Udostępnij pasujące dane modelowi w chmurze", settings.optBoolean("cloud")) {
                    setting("cloud", it)
                }
                Text("Sama rozmowa Live korzysta z chmury.")
                Toggle("Inicjatywy: hobby, rocznice i notatki sprzed roku", settings.optBoolean("proactive")) {
                    setting("proactive", it)
                }
                Toggle("Skupienie", settings.optBoolean("focus")) { setting("focus", it) }
                Step("Cisza od", settings.optInt("from", 22), 0..23) { setting("from", it) }
                Step("Cisza do", settings.optInt("to", 8), 0..23) { setting("to", it) }
                Step("Limit dzienny", settings.optInt("limit", 1), 0..10) { setting("limit", it) }
                TextButton(onClick = { wipe = true }) { Text("Zapomnij wszystko") }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    Kind.entries.filterNot { it == Kind.JOURNAL }.forEach { kind ->
                        TextButton(onClick = { edit = Entry(kind, "", "", System.currentTimeMillis()) }) {
                            Text("+ ${kind.label}")
                        }
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    (listOf<Kind?>(null) + Kind.entries).forEach { kind ->
                        FilterChip(filter == kind, { filter = kind }, { Text(kind?.label ?: "Wszystkie") })
                    }
                }
                OutlinedTextField(query, { query = it }, label = { Text("Szukaj") }, singleLine = true)
                OutlinedTextField(date, { date = it }, label = { Text("Utworzono: RRRR-MM-DD lub początek") }, singleLine = true)
            }
            items(filtered, key = { it.id }) { entry ->
                Text("${entry.kind.label} • ${entry.date(zone)} • ${entry.title}", style = MaterialTheme.typography.titleMedium)
                if (entry.text.isNotEmpty()) Text(entry.text)
                Row {
                    TextButton(onClick = { edit = entry }) { Text("Edytuj") }
                    TextButton(onClick = { pending = Change(entry, null) }) { Text("Usuń") }
                }
            }
        }
        val request = pending
        val draft = edit
        when {
            wipe -> Confirm("Usunąć ${rows.size} wpisów (fakty, notatki, dziennik, hobby, rocznice), zgody, " +
                "ustawienia inicjatyw i kontekst rozmowy? Alarmy i dane u dostawców pozostaną.", { wipe = false }) {
                scope.launch {
                    if (access { clear(); this.settings(JSONObject()) } != null) {
                        guest()
                        onForget()
                    }
                }
            }
            request != null -> Confirm(
                "${request.old.title}: ${request.old.text}\n" +
                    (request.replacement?.let { "Zastąpić przez: ${it.text}?" } ?: "Usunąć wpis?"),
                {
                    pending = null
                    request.operation?.let { op ->
                        scope.launch {
                            access<Unit> {
                                val row = checkNotNull(receipt(op.id))
                                if (row.getBoolean("error")) record(op.id, row.put("pending", false).put("result", "Odmowa."))
                            }
                        }
                    }
                }
            ) { commit(request.old, request.replacement, request) }
            draft != null -> Editor(draft, { edit = null }) { next ->
                val old = draft.takeUnless { it.title.isEmpty() }
                val conflict = rows.firstOrNull {
                    next.kind == Kind.FACT && it.kind == Kind.FACT && it.title.equals(next.title, true)
                }
                if (old == null && conflict != null) {
                    edit = null
                    pending = Change(conflict, next.copy(id = conflict.id, created = conflict.created))
                } else commit(old, next)
            }
        }
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change)
        Text(label)
    }
}

@Composable
private fun Step(label: String, value: Int, range: IntRange, change: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$label: $value")
        TextButton({ change(value - 1) }, enabled = value > range.first) { Text("−") }
        TextButton({ change(value + 1) }, enabled = value < range.last) { Text("+") }
    }
}

@Composable
private fun Confirm(message: String, cancel: () -> Unit, accept: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { Button(accept) { Text("Potwierdź") } },
        dismissButton = { TextButton(cancel) { Text("Anuluj") } })
}

@Composable
private fun Editor(entry: Entry, cancel: () -> Unit, save: (Entry) -> Unit) {
    var title by remember(entry) { mutableStateOf(entry.title) }
    var text by remember(entry) { mutableStateOf(entry.text) }
    val kind = entry.kind
    val valid = title.isNotBlank() && when (kind) {
        Kind.EVENT -> validEvent(text)
        Kind.HOBBY -> true
        else -> text.isNotBlank()
    }
    AlertDialog(onDismissRequest = cancel, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (kind != Kind.JOURNAL) OutlinedTextField(title, { title = it.take(160) },
                label = { Text(kind.label) }, singleLine = true)
            if (kind != Kind.HOBBY) OutlinedTextField(text, { text = it.take(32000) },
                label = { Text(if (kind == Kind.EVENT) "MM-DD" else "Treść") })
        }
    }, confirmButton = {
        Button(onClick = {
            save(entry.copy(title = title.trim(), text = text, changed = System.currentTimeMillis(),
                source = if (kind == Kind.JOURNAL) entry.source else "ekran"))
        }, enabled = valid) { Text(if (kind == Kind.FACT) "Zapamiętaj" else "Zapisz") }
    }, dismissButton = { TextButton(cancel) { Text("Anuluj") } })
}
