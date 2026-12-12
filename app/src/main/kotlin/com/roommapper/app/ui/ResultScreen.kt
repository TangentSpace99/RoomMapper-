package com.roommapper.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.roommapper.app.data.KeyframeStore
import com.roommapper.app.ml.AiClient
import com.roommapper.app.ml.AiSettings
import com.roommapper.app.ml.PostProcessor
import com.roommapper.app.data.ExportFormat
import com.roommapper.app.data.RoomStore
import com.roommapper.app.data.ShareHelper
import com.roommapper.core.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultScreen(id: String, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val ctx = LocalContext.current
    val store = remember { RoomStore(ctx) }
    var structure by remember { mutableStateOf(store.load(id)) }
    var tab by remember { mutableIntStateOf(0) }
    var imperial by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val settings = remember { AiSettings(ctx) }
    val kfStore = remember { KeyframeStore(ctx) }
    var more by remember { mutableStateOf(false) }
    var aiDialog by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var mergeDialog by remember { mutableStateOf(false) }
    val s = structure
    if (s == null) { Box(Modifier.fillMaxSize(), Alignment.Center) { Text("Scan not found") }; return }

    fun update(n: CapturedStructure) { structure = n; store.save(n) }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(s.name) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Back") } },
            actions = {
                IconButton(onClick = { rename = true }) { Icon(Icons.Default.Edit, "Rename") }
                IconButton(onClick = { more = true }) { Icon(Icons.Default.MoreVert, "More") }
                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    DropdownMenuItem(text = { Text("Refine with AI (closed doors, windows, appliances)") }, onClick = { more = false; aiDialog = true })
                    DropdownMenuItem(text = { Text("Merge with another scan…") }, onClick = { more = false; mergeDialog = true })
                }
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.Share, "Export") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    ExportFormat.entries.forEach { f ->
                        DropdownMenuItem(text = { Text(f.label) }, onClick = { menu = false; ShareHelper.share(ctx, s.name, s.rooms, f, imperial) })
                    }
                }
            })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            TabRow(selectedTabIndex = tab) {
                listOf("Plan", "3D", "Details").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Imperial units"); Spacer(Modifier.width(8.dp)); Switch(checked = imperial, onCheckedChange = { imperial = it })
                Spacer(Modifier.weight(1f))
                Text("${Units.area(s.rooms.sumOf { it.floorArea }, imperial)} total", style = MaterialTheme.typography.bodyMedium)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    0 -> PlanView(s.rooms, imperial)
                    1 -> Model3DView(s.rooms)
                    else -> Details(s, imperial, ::update)
                }
            }
        }
    }
    if (aiDialog) {
        val n = remember { kfStore.count(id) }
        var key by remember { mutableStateOf(settings.apiKey) }
        AlertDialog(onDismissRequest = { aiDialog = false }, title = { Text("Refine with AI") },
            text = { Column {
                if (n == 0) Text("This scan has no recorded camera frames (merged scans and old scans can't be refined).")
                else Text("This uploads $n photos from this scan to the Anthropic API (model ${settings.model}) to find closed doors, windows with curtains, appliances and stairs. Photos of your home leave the device. Only continue if that's OK.")
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(key, { key = it }, label = { Text("Anthropic API key") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
            } },
            confirmButton = { TextButton(enabled = n > 0 && key.isNotBlank(), onClick = {
                settings.apiKey = key; aiDialog = false; progress = 0 to n
                scope.launch {
                    try {
                        val frames = withContext(Dispatchers.IO) { kfStore.load(id) }
                        val out = withContext(Dispatchers.IO) { PostProcessor(AiClient(settings)).refine(s, frames) { d, t -> progress = d to t } }
                        update(out)
                        message = "Done: ${out.rooms.sumOf { it.doors.size }} doors, ${out.rooms.sumOf { it.windows.size }} windows, ${out.rooms.sumOf { it.objects.size }} objects."
                    } catch (e: Exception) { message = "AI refine failed: ${e.message}" } finally { progress = null }
                }
            }) { Text("Upload & refine") } },
            dismissButton = { TextButton(onClick = { aiDialog = false }) { Text("Cancel") } })
    }
    progress?.let { (d, t) -> AlertDialog(onDismissRequest = {}, confirmButton = {}, title = { Text("Analysing frames…") },
        text = { Column { LinearProgressIndicator(progress = { if (t == 0) 0f else d.toFloat() / t }, modifier = Modifier.fillMaxWidth()); Text("$d / $t") } }) }
    message?.let { m -> AlertDialog(onDismissRequest = { message = null }, confirmButton = { TextButton(onClick = { message = null }) { Text("OK") } }, text = { Text(m) }) }
    if (mergeDialog) {
        val others = remember { store.list().filter { it.id != id } }
        AlertDialog(onDismissRequest = { mergeDialog = false }, title = { Text("Merge with…") },
            text = { if (others.isEmpty()) Text("No other scans.") else LazyColumn { items(others, key = { it.id }) { o ->
                TextButton(onClick = {
                    mergeDialog = false
                    val other = store.load(o.id)
                    val merged = other?.let { StructureMerger.mergeStructures(s, it, java.util.UUID.randomUUID().toString(), "${s.name} + ${it.name}") }
                    if (merged == null) message = "No matching door pair found. Both scans need a detected door in the shared doorway (try “Refine with AI” first); rooms must not overlap."
                    else { store.save(merged); onOpen(merged.id) }
                }) { Text("${o.name} (${o.rooms} room)") } } } },
            confirmButton = {}, dismissButton = { TextButton(onClick = { mergeDialog = false }) { Text("Cancel") } })
    }
    if (rename) {
        var text by remember { mutableStateOf(s.name) }
        AlertDialog(onDismissRequest = { rename = false }, title = { Text("Rename scan") },
            text = { OutlinedTextField(text, { text = it }, singleLine = true) },
            confirmButton = { TextButton(onClick = { update(s.copy(name = text.ifBlank { s.name })); rename = false }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { rename = false }) { Text("Cancel") } })
    }
}

@Composable
private fun Details(s: CapturedStructure, imperial: Boolean, onChange: (CapturedStructure) -> Unit) {
    fun editRoom(ri: Int, f: (CapturedRoom) -> CapturedRoom) = onChange(s.copy(rooms = s.rooms.mapIndexed { i, r -> if (i == ri) f(r) else r }))
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        s.rooms.forEachIndexed { ri, r ->
            item(key = "h$ri") {
                Text(r.name, style = MaterialTheme.typography.titleLarge)
                Text("${Units.area(r.floorArea, imperial)} · ceiling ${Units.format(r.height, imperial)} · ${r.walls.size} walls · ${r.doors.size} doors · ${r.windows.size} windows" + if (!r.closed) " · outline open" else "",
                    style = MaterialTheme.typography.bodyMedium)
                r.walls.forEachIndexed { wi, w ->
                    Text("Wall ${wi + 1}: ${Units.format(w.length, imperial)} · ${(w.coverage * 100).toInt()}% scanned" +
                        w.openings.joinToString("") { " · ${it.kind.name.lowercase()} ${Units.format(it.width, imperial)}×${Units.format(it.height, imperial)}" }, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(4.dp)); Text("Objects", style = MaterialTheme.typography.titleMedium)
            }
            items(r.objects, key = { "$ri-${it.id}" }) { o ->
                var open by remember { mutableStateOf(false) }
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(o.category.label, style = MaterialTheme.typography.titleSmall)
                            Text("${Units.format(o.width, imperial)} × ${Units.format(o.depth, imperial)} × ${Units.format(o.height, imperial)} · ${o.confidence.name.lowercase()}", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { open = true }) { Text("Change") }
                        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                            Category.entries.forEach { c -> DropdownMenuItem(text = { Text(c.label) }, onClick = { open = false; editRoom(ri) { rr -> rr.copy(objects = rr.objects.map { if (it.id == o.id) it.copy(category = c) else it }) } }) }
                        }
                        IconButton(onClick = { editRoom(ri) { rr -> rr.copy(objects = rr.objects.filter { it.id != o.id }) } }) { Icon(Icons.Default.Delete, "Delete object") }
                    }
                }
            }
        }
    }
}
