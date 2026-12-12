package com.roommapper.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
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
    var items by remember { mutableStateOf(store.list()) }
    var toDelete by remember { mutableStateOf<StructureSummary?>(null) }
    Scaffold(
        topBar = { TopAppBar(title = { Text("RoomMapper") }) },
        floatingActionButton = { ExtendedFloatingActionButton(onClick = onScan, icon = { Icon(Icons.Default.Add, null) }, text = { Text("Scan room") }) },
    ) { pad ->
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad).padding(32.dp), Alignment.Center) {
                Text("No scans yet.\nTap “Scan room”, then walk slowly around the room pointing at walls, floor, ceiling and furniture.", style = MaterialTheme.typography.bodyLarge)
            }
        } else LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(items, key = { it.id }) { s ->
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
    toDelete?.let { s ->
        AlertDialog(onDismissRequest = { toDelete = null }, title = { Text("Delete “${s.name}”?") },
            confirmButton = { TextButton(onClick = { store.delete(s.id); items = store.list(); toDelete = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } })
    }
}
