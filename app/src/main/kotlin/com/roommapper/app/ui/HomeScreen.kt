package com.roommapper.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.roommapper.app.ml.AiSettings
import com.roommapper.app.ml.MonoDepthModel
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.roommapper.app.data.RoomStore
import com.roommapper.app.data.StructureSummary
import com.roommapper.core.Units
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(onScan: () -> Unit, onOpen: (String) -> Unit) {
    val ctx = LocalContext.current
    val store = remember { RoomStore(ctx) }
    var scans by remember { mutableStateOf(store.list()) }
    var toDelete by remember { mutableStateOf<StructureSummary?>(null) }
    var settings by remember { mutableStateOf(false) }
    val ai = remember { AiSettings(ctx) }
    var monoOn by remember { mutableStateOf(ai.monoDepth) }
    var modelReady by remember { mutableStateOf(MonoDepthModel.isReady(ctx)) }
    var dl by remember { mutableStateOf<Float?>(null) }
    var dlError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Scaffold(
        topBar = { TopAppBar(title = { Text("RoomMapper") }, actions = { IconButton(onClick = { settings = true }) { Icon(Icons.Default.Settings, "Settings") } }) },
        floatingActionButton = { ExtendedFloatingActionButton(onClick = onScan, icon = { Icon(Icons.Default.Add, null) }, text = { Text("Scan room") }) },
    ) { pad ->
        if (scans.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad).padding(32.dp), Alignment.Center) {
                Text("No scans yet.\nTap “Scan room”, then walk slowly around the room pointing at walls, floor, ceiling and furniture.", style = MaterialTheme.typography.bodyLarge)
            }
        } else LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(scans, key = { it.id }) { s ->
                Card(Modifier.fillMaxWidth().clickable { onOpen(s.id) }) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.name, style = MaterialTheme.typography.titleMedium)
                            Text("${s.rooms} room(s) · ${Units.area(s.area, false)} · ${s.objects} objects", style = MaterialTheme.typography.bodyMedium)
                            Text(DateFormat.getDateTimeInstance().format(Date(s.modified)), style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton(onClick = { toDelete = s }) { Icon(Icons.Default.Delete, "Delete") }
                    }
                }
            }
        }
    }
    if (settings) AlertDialog(onDismissRequest = { settings = false }, title = { Text("Learned depth (beta)") },
        text = { Column {
            Text("Fills holes in ARCore depth (blank walls, floors) with a neural depth estimate (MiDaS small, MIT licence, ${MonoDepthModel.SIZE_MB} MB, runs on-device, scaled per frame to ARCore's metric depth and rejected when it doesn't fit).")
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Use during scans"); Spacer(Modifier.weight(1f)); Switch(monoOn, { monoOn = it; ai.monoDepth = it }) }
            Spacer(Modifier.height(8.dp))
            when {
                dl != null -> LinearProgressIndicator(progress = { dl ?: 0f }, modifier = Modifier.fillMaxWidth())
                modelReady -> Text("Model installed.")
                else -> Button(onClick = {
                    dl = 0f; dlError = null
                    scope.launch { try { withContext(Dispatchers.IO) { MonoDepthModel.download(ctx) { dl = it } }; modelReady = true } catch (e: Exception) { dlError = e.message } finally { dl = null } }
                }) { Text("Download model (${MonoDepthModel.SIZE_MB} MB)") }
            }
            dlError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(onClick = { settings = false }) { Text("Close") } })
    toDelete?.let { s ->
        AlertDialog(onDismissRequest = { toDelete = null }, title = { Text("Delete “${s.name}”?") },
            confirmButton = { TextButton(onClick = { store.delete(s.id); scans = store.list(); toDelete = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } })
    }
}
