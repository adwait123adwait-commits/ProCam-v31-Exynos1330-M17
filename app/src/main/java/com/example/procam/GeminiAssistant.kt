package com.example.procam

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.content
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Photo critique, edit tips and caption from Gemini, for signed-in users. */
object GeminiAssistant {
    private var lastCall = 0L

    private fun lastPhoto(ctx: Context): Bitmap? {
        val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        ctx.contentResolver.query(
            images, arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?", arrayOf("ProCam_%"),
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use {
            if (it.moveToFirst()) return ctx.contentResolver.loadThumbnail(
                ContentUris.withAppendedId(images, it.getLong(0)), Size(1024, 1024), null
            )
        }
        return null
    }

    suspend fun critique(ctx: Context): String = withContext(Dispatchers.IO) {
        if (CloudAuth.email(ctx) == null) return@withContext "Sign in with Google first."
        if (SystemClock.elapsedRealtime() - lastCall < 5_000) return@withContext "Wait a few seconds and try again."
        lastCall = SystemClock.elapsedRealtime()
        val photo = lastPhoto(ctx) ?: return@withContext "Take a photo first."
        var wait = 1_000L
        var problem = ""
        repeat(3) {
            try {
                val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(NanoBananaAi.MODEL_FLASH_LITE)
                val reply = model.generateContent(content {
                    image(photo)
                    text("In plain text: a short critique, three edit suggestions, a one-line caption, and one tip for the next shot.")
                })
                return@withContext reply.text ?: "No answer."
            } catch (e: Exception) {
                problem = e.message ?: "unknown error"
                delay(wait)
                wait *= 2
            }
        }
        "Cloud unavailable: $problem"
    }
}

@Composable
fun ExtraSettings() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = ctx.getSharedPreferences("procam_extra", Context.MODE_PRIVATE)
    var zsl by remember { mutableStateOf(prefs.getBoolean("zsl", false)) }
    var answer by remember { mutableStateOf("") }
    TextButton(onClick = { zsl = !zsl; prefs.edit().putBoolean("zsl", zsl).apply() }) {
        Text("Zero shutter lag: ${if (zsl) "On" else "Off"} (reopen app to apply)")
    }
    TextButton(onClick = { answer = "Thinking…"; scope.launch { answer = GeminiAssistant.critique(ctx) } }) {
        Text("Critique my last photo")
    }
    if (answer.isNotEmpty()) Text(answer)
}
