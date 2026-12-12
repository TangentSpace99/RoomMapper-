package com.roommapper.app.ui

import android.app.Activity
import android.app.Application
import android.opengl.GLSurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.roommapper.app.ar.ArScanner
import com.roommapper.app.ar.ArStatus
import com.roommapper.app.ar.ScanController
import com.roommapper.core.Instruction
import com.roommapper.core.Units

@Composable
fun ScanScreen(onDone: (String?) -> Unit) {
    val activity = LocalContext.current as Activity
    val vm: ScanController = viewModel()
    val st by vm.state.collectAsStateWithLifecycle()
    val scanner = remember { ArScanner(vm, vm.profile) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var glView by remember { mutableStateOf<GLSurfaceView?>(null) }

    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> { scanner.resume(activity); glView?.onResume() }
                Lifecycle.Event.ON_PAUSE -> { glView?.onPause(); scanner.pause() }
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) { scanner.resume(activity) }
        onDispose { lifecycle.removeObserver(obs); scanner.close(); vm.reset() }
    }
    LaunchedEffect(st.savedId) { st.savedId?.let { vm.consumeSaved(); onDone(it) } }

    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { ctx ->
            GLSurfaceView(ctx).apply {
                preserveEGLContextOnPause = true
                setEGLContextClientVersion(3)
                setEGLConfigChooser(8, 8, 8, 8, 16, 0)
                setRenderer(scanner)
                renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
                setWillNotDraw(false)
                glView = this
            }
        }, modifier = Modifier.fillMaxSize())

        // status / instruction
        Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val msg = when {
                st.arStatus == ArStatus.UNSUPPORTED -> "This device does not support ARCore"
                st.arStatus == ArStatus.INSTALL_REQUESTED -> "Installing Google Play Services for AR…"
                st.arStatus == ArStatus.CAMERA_UNAVAILABLE -> "Camera unavailable"
                st.arStatus == ArStatus.ERROR -> "AR error: ${st.arMessage}"
                st.instruction != Instruction.NORMAL -> st.instruction.text
                st.points < 300 -> "Slowly move the phone to start scanning"
                else -> null
            }
            if (msg != null) Pill(msg, if (st.instruction != Instruction.NORMAL) Color(0xCCB3261E) else Color(0xCC1A5FB4))
            if (!st.depthSupported && st.arStatus == ArStatus.READY) Pill("No depth sensor/API: reduced accuracy", Color(0xCC6B5B00))
            st.hints.firstOrNull()?.let { Spacer(Modifier.height(6.dp)); Pill(it, Color(0x99000000)) }
        }

        // bottom panel
        Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp).background(Color(0xB3000000), RoundedCornerShape(16.dp)).padding(12.dp)) {
            val r = st.room
            val rooms = st.completedRooms.size
            Text(
                buildString {
                    append(if (rooms > 0) "Room ${rooms + 1} · " else "")
                    if (r == null) append("${st.points} samples") else {
                        append("${r.walls.size} walls · ${r.doors.size} doors · ${r.windows.size} windows · ${r.objects.size} objects")
                        if (r.floorArea > 0) append(" · ${Units.area(r.floorArea, false)}")
                        append(if (r.closed) " · closed" else " · open")
                    }
                }, color = Color.White, style = MaterialTheme.typography.bodyMedium)
            Text(when (st.monoState) { "gpu", "cpu" -> "AI depth active (${st.monoState.uppercase()}), filling ${st.monoFill}% of pixels"; "no model" -> "AI depth: model not downloaded (Home → settings)"; "off" -> "AI depth: off"; "error" -> "AI depth: failed to start"; else -> "AI depth: waiting for a reliable fit…" },
                color = Color(0xFFB0BEC5), style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { vm.reset() }, enabled = !st.busy) { Text("Reset") }
                OutlinedButton(onClick = { vm.nextRoom() }, enabled = !st.busy && st.room != null) { Text("Next room") }
                Spacer(Modifier.weight(1f))
                Button(onClick = { vm.finish() }, enabled = !st.busy && (st.room != null || rooms > 0)) {
                    if (st.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Done")
                }
            }
        }
    }
    st.error?.let { e -> AlertDialog(onDismissRequest = { vm.clearError() }, confirmButton = { TextButton(onClick = { vm.clearError() }) { Text("OK") } }, text = { Text(e) }) }
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(text, color = Color.White, style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.background(color, RoundedCornerShape(50)).padding(horizontal = 16.dp, vertical = 8.dp))
}
