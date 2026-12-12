package com.roommapper.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.roommapper.app.ui.*

sealed interface Screen {
    data object Home : Screen
    data object Scan : Screen
    data class Result(val id: String) : Screen
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            RoomMapperTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
                    var hasCamera by remember { mutableStateOf(ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
                    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCamera = it }
                    BackHandler(screen != Screen.Home) { screen = Screen.Home }
                    when (val s = screen) {
                        Screen.Home -> HomeScreen(
                            onScan = { if (hasCamera) screen = Screen.Scan else launcher.launch(Manifest.permission.CAMERA) },
                            onOpen = { screen = Screen.Result(it) })
                        Screen.Scan -> if (hasCamera) ScanScreen(onDone = { id -> screen = if (id != null) Screen.Result(id) else Screen.Home })
                        else Box(Modifier.fillMaxSize(), Alignment.Center) { Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Grant camera permission") } }
                        is Screen.Result -> ResultScreen(s.id, onBack = { screen = Screen.Home }, onOpen = { screen = Screen.Result(it) })
                    }
                }
            }
        }
    }
}
