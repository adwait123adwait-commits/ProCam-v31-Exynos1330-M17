package com.example.procam

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

@Composable
fun SettingsPanel(
    s: Settings, onChange: (Settings) -> Unit,
    grid: Boolean, onGrid: (Boolean) -> Unit,
    timerSec: Int, onTimer: (Int) -> Unit,
    selfTrain: Boolean, onSelfTrain: () -> Unit,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    var ai by remember { mutableStateOf(NanoBananaAi.isAutoEnhanceEnabled(ctx)) }
    val scope = rememberCoroutineScope()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var account by remember { mutableStateOf(CloudAuth.email(ctx)) }
    var message by remember { mutableStateOf("") }
    var sr by remember { mutableStateOf(RealEsrganEngine.isEnabled(ctx)) }
    var fast by remember { mutableStateOf(RealEsrganEngine.isFast(ctx)) }
    var power by remember { mutableStateOf(RealEsrganEngine.strength(ctx)) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFFFD60A))) {
            Surface(Modifier.fillMaxSize()) {
            Column(Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("ProCam Settings", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = onDismiss) { Text("Done") }
                }
                Text(
                    "Galaxy M17 · Exynos 1330 (2×A78 + NPU) · Fixed 4:3 Photo / 16:9 Video · Zero-Crop Lock",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.72f),
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                val extraPrefs = remember { ctx.getSharedPreferences("procam_extra", 0) }
                var zslOn by remember { mutableStateOf(extraPrefs.getBoolean("zsl", true)) }
                Header("Speed & Capture")
                Toggle("Instant ZSL shutter (50MP post-process)", zslOn) {
                    zslOn = it
                    extraPrefs.edit().putBoolean("zsl", it).apply()
                }
                Header("AI enhance (on this phone)")
                Toggle("Enhanced second copy", sr) { sr = it; RealEsrganEngine.setEnabled(ctx, it)
                    if (it && android.os.Build.VERSION.SDK_INT >= 33) (ctx as? android.app.Activity)
                        ?.requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 41)
                 }
                Choice("Speed", if (fast) "Fast" else "Quality") { fast = !fast; RealEsrganEngine.setFast(ctx, fast) }
                Choice("Strength", if (power > 0.9f) "Strong" else if (power > 0.75f) "Balanced" else "Natural") {
                    power = if (power > 0.9f) 0.65f else if (power > 0.75f) 0.95f else 0.85f
                    RealEsrganEngine.setStrength(ctx, power)
                }
                Toggle("Learn from my photos", selfTrain) { onSelfTrain() }
                Header("Photo")
                ExtraSettings()
                Toggle("Grid lines", grid, onGrid)
                Choice("Countdown", if (timerSec == 0) "Off" else "${timerSec}s") {
                    onTimer(when (timerSec) { 0 -> 3; 3 -> 10; else -> 0 })
                }
                Toggle("Ultra HDR", s.ultraHdr) { onChange(s.copy(ultraHdr = it)) }
                Toggle("High resolution", s.ultraHigh) { onChange(s.copy(ultraHigh = it)) }
                Toggle("Live (motion) photo", s.motionPhoto) { onChange(s.copy(motionPhoto = it)) }
                Header("Video")
                Toggle("Zero-Crop Horizon Lock (OIS + Gyro)", s.stabilize) { onChange(s.copy(stabilize = it, horizonLock = it)) }
                Toggle("Lock white balance", s.lockVideoWb) { onChange(s.copy(lockVideoWb = it)) }
                Toggle("High bitrate", s.highBitrateVideo) { onChange(s.copy(highBitrateVideo = it)) }
                Header("Cloud (optional)")
                if (account == null) Button(onClick = {
                    scope.launch {
                        try { account = CloudAuth.signIn(ctx); message = "" }
                        catch (e: Exception) { message = e.message ?: "Sign-in failed" }
                    }
                }) { Text("Sign in with Google") }
                else {
                    Text("Signed in: $account")
                    TextButton(onClick = { CloudAuth.signOut(); account = null }) { Text("Sign out") }
                    TextButton(onClick = {
                        val token = CloudAuth.debugToken(ctx)
                        if (token != null) clipboard.setText(androidx.compose.ui.text.AnnotatedString(token))
                        message = if (token != null) "Token copied" else "No token yet, try again"
                    }) { Text("Copy App Check token") }
                }
                if (message.isNotEmpty()) Text(message)
                Toggle("Cloud AI enhance (uploads photos to Google)", ai) {
                    ai = it; NanoBananaAi.setAutoEnhanceEnabled(ctx, it)
                }
            }
            }
        }
    }
}

@Composable
private fun Header(title: String) {
    Text(title, Modifier.padding(top = 20.dp, bottom = 4.dp), color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Choice(label: String, value: String, next: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        TextButton(onClick = next) { Text(value) }
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = set)
    }
}

@Composable
fun GridLines() {
    Canvas(Modifier.fillMaxSize()) {
        val c = Color.White.copy(alpha = 0.35f)
        for (i in 1..2) {
            val x = size.width * i / 3
            val y = size.height * i / 3
            drawLine(c, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
            drawLine(c, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
    }
}
