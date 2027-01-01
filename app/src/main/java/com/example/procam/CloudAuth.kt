package com.example.procam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.*
import com.google.firebase.appcheck.appCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File

/** Google sign-in plus Nano Banana through Firebase AI Logic (no API key in the app). */
object CloudAuth {
    private var appCheckReady = false

    /** False until google-services.json has been added to app/. */
    @Synchronized
    fun ready(ctx: Context): Boolean {
        if (FirebaseApp.initializeApp(ctx.applicationContext) == null) return false
        if (!appCheckReady) {
            // Debug builds use a debug token; release builds use Play Integrity
            val debuggable = ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            Firebase.appCheck.installAppCheckProviderFactory(
                if (debuggable) DebugAppCheckProviderFactory.getInstance()
                else com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory.getInstance()
            )
            appCheckReady = true
        }
        return true
    }

    fun email(ctx: Context): String? = if (ready(ctx)) Firebase.auth.currentUser?.email else null

    suspend fun signIn(activity: Context): String? {
        check(ready(activity)) { "google-services.json is missing" }
        val id = activity.resources.getIdentifier("default_web_client_id", "string", activity.packageName)
        check(id != 0) { "Enable Google sign-in in Firebase, then download google-services.json again" }
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(GetSignInWithGoogleOption.Builder(activity.getString(id)).build())
            .build()
        val cred = CredentialManager.create(activity).getCredential(activity, request).credential
        check(cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) { "Not a Google account" }
        val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
        Firebase.auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
        // Asking for a token also makes the App Check debug secret appear
        runCatching { Firebase.appCheck.getAppCheckToken(false).await() }
        return Firebase.auth.currentUser?.email
    }

    fun signOut() = Firebase.auth.signOut()

    /** Debug secret to register in Firebase console > App Check. */
    fun debugToken(ctx: Context): String? =
        File(ctx.applicationInfo.dataDir, "shared_prefs").listFiles()
            ?.filter { it.name.startsWith("com.google.firebase.appcheck.debug.store") }
            ?.firstNotNullOfOrNull { f ->
                ctx.getSharedPreferences(f.name.removeSuffix(".xml"), Context.MODE_PRIVATE)
                    .getString("com.google.firebase.appcheck.debug.DEBUG_SECRET", null)
            }

    /** Blocking; call from a background thread only. */
    fun edit(jpeg: ByteArray, prompt: String): ByteArray? = runBlocking {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@runBlocking null
        val r = src.width.toFloat() / src.height
        val shape = when {
            r > 1.55f -> AspectRatio.LANDSCAPE_16x9
            r > 1.15f -> AspectRatio.LANDSCAPE_4x3
            r > 0.87f -> AspectRatio.SQUARE_1x1
            r > 0.65f -> AspectRatio.PORTRAIT_3x4
            else -> AspectRatio.PORTRAIT_9x16
        }
        val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
            modelName = NanoBananaAi.MODEL_NANO_BANANA_3,
            generationConfig = generationConfig {
                responseModalities = listOf(ResponseModality.TEXT, ResponseModality.IMAGE)
                imageConfig = imageConfig { aspectRatio = shape; imageSize = ImageSize.SIZE_4K }
            }
        )
        val response = withTimeout(120_000L) {
            model.generateContent(content {
                image(src)
                text("$prompt\nKeep all text, faces and composition unchanged. Do not invent detail.")
            })
        }
        val out = response.candidates.firstOrNull()?.content?.parts
            ?.filterIsInstance<ImagePart>()?.firstOrNull()?.image ?: return@runBlocking null
        ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.JPEG, 97, it) }.toByteArray()
    }
}
