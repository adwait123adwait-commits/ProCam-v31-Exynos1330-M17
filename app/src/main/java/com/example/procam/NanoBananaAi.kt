package com.example.procam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * ProCam v22.0 — Gemini 3.5 Flash-Lite + Nano Banana 3 AI Enhancement & AI Ask Editor.
 *
 * Cloud pipeline (when the user enters their Gemini API key in AI Ask -> API / Base):
 *  1. Optional fast pre-analysis using `gemini-3.5-flash-lite` (analyzes visible text,
 *     white-balance drift, exposure, and noise hotspots — strictly omits custom
 *     temperature/topK/topP per Gemini 3.5 Flash-Lite API requirements).
 *  2. Image enhancement / editing using `gemini-nano-banana-3` (default; selectable with
 *     `gemini-nano-banana-2.1` and legacy `gemini-2.5-flash-image`).
 *
 * Offline / no-key fallback:
 *  Runs a fast on-device pipeline with gentle grey-world white balance damping,
 *  accurate midtone color grading, flat-region denoise, and edge/text sharpening.
 */
object NanoBananaAi {
    private const val TAG = "ProCam-NanoBanana"
    private const val PREFS = "procam_nano_banana"
    private const val KEY_API = "gemini_api_key"
    private const val KEY_ENABLED = "auto_enhance_enabled"
    private const val KEY_PRE_ANALYZE = "flash_lite_pre_analyze"
    private const val KEY_PROMPT = "base_prompt"
    private const val KEY_IMAGE_MODEL = "image_model_name"

    const val MODEL_FLASH_LITE = "gemini-3.5-flash-lite"
    const val MODEL_NANO_BANANA_3 = "gemini-nano-banana-3"
    const val MODEL_NANO_BANANA_21 = "gemini-nano-banana-2.1"
    const val MODEL_NANO_BANANA_LEGACY = "gemini-2.5-flash-image"

    val AVAILABLE_IMAGE_MODELS = listOf(
        MODEL_NANO_BANANA_3 to "Nano Banana 3",
        MODEL_NANO_BANANA_21 to "Nano Banana 2.1",
        MODEL_NANO_BANANA_LEGACY to "Nano Banana (2.5)"
    )

    const val DEFAULT_BASE_PROMPT =
        "improve the photo quality decrease noise analyse the text in photos and make the text clear and make the image have accurate colour and very high like very high sharpness and quality"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getApiKey(ctx: Context): String = prefs(ctx).getString(KEY_API, "")?.trim() ?: ""
    fun setApiKey(ctx: Context, key: String) {
        prefs(ctx).edit().putString(KEY_API, key.trim()).apply()
    }

    fun isAutoEnhanceEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)
    fun setAutoEnhanceEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isPreAnalyzeEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PRE_ANALYZE, true)
    fun setPreAnalyzeEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PRE_ANALYZE, enabled).apply()
    }

    fun getBasePrompt(ctx: Context): String =
        prefs(ctx).getString(KEY_PROMPT, DEFAULT_BASE_PROMPT)?.trim()
            ?.takeIf { it.isNotEmpty() } ?: DEFAULT_BASE_PROMPT

    fun setBasePrompt(ctx: Context, prompt: String) {
        val clean = prompt.trim().ifEmpty { DEFAULT_BASE_PROMPT }
        prefs(ctx).edit().putString(KEY_PROMPT, clean).apply()
    }

    fun getImageModelName(ctx: Context): String =
        prefs(ctx).getString(KEY_IMAGE_MODEL, MODEL_NANO_BANANA_3)?.trim()
            ?.takeIf { it.isNotEmpty() } ?: MODEL_NANO_BANANA_3

    fun setImageModelName(ctx: Context, model: String) {
        prefs(ctx).edit().putString(KEY_IMAGE_MODEL, model.trim().ifEmpty { MODEL_NANO_BANANA_3 }).apply()
    }

    data class Result(
        val jpegBytes: ByteArray,
        val usedCloud: Boolean,
        val statusMessage: String
    )

    fun enhanceOrEdit(
        ctx: Context,
        jpegBytes: ByteArray,
        userAsk: String = "",
        forceLocal: Boolean = false
    ): Result {
        val basePrompt = getBasePrompt(ctx)
        val imageModel = getImageModelName(ctx)
        val apiKey = getApiKey(ctx)

        val signedIn = CloudAuth.email(ctx) != null
        if (!forceLocal && (apiKey.isNotEmpty() || signedIn)) {
            try {
                // Step 1: Fast Gemini 3.5 Flash-Lite scene/text/color analysis
                var analysisNote = ""
                if (apiKey.isNotEmpty() && isPreAnalyzeEnabled(ctx)) {
                    analysisNote = runCatching {
                        analyzeWithFlashLite(apiKey, jpegBytes)
                    }.getOrDefault("")
                }

                // Step 2: Nano Banana 3 image generation/editing
                val combinedPrompt = buildString {
                    append(basePrompt)
                    if (analysisNote.isNotEmpty()) {
                        append(". Scene analysis from vision check: ")
                        append(analysisNote)
                    }
                    val ask = userAsk.trim()
                    if (ask.isNotEmpty()) {
                        append(". Additional edit instruction: ")
                        append(ask)
                    }
                }

                val cloudBytes = if (signedIn) CloudAuth.edit(jpegBytes, combinedPrompt) else callGeminiImageEdit(
                    apiKey = apiKey,
                    model = imageModel,
                    jpegBytes = jpegBytes,
                    prompt = combinedPrompt
                )
                if (cloudBytes != null && cloudBytes.isNotEmpty()) {
                    val label = if (imageModel == MODEL_NANO_BANANA_3) "Nano Banana 3" else imageModel
                    val via = if (analysisNote.isNotEmpty()) "3.5 Flash-Lite + $label" else label
                    return Result(cloudBytes, true, "$via enhanced")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Cloud AI failed, falling back to local: ${e.message}")
                val localBytes = enhanceLocally(jpegBytes, userAsk)
                return Result(localBytes, false, "Cloud unavailable (${e.message?.take(36)}) · local enhanced")
            }
        }

        val localBytes = enhanceLocally(jpegBytes, userAsk)
        val msg = if (apiKey.isEmpty()) {
            "Local enhanced (add Gemini API key for 3.5 Flash-Lite + Nano Banana 3)"
        } else {
            "Local enhanced"
        }
        return Result(localBytes, false, msg)
    }

    /**
     * Uses `gemini-3.5-flash-lite` to inspect visible text, color cast, and noise areas.
     * Note: Gemini 3.5 Flash-Lite does not support custom temperature/topK/topP parameters.
     */
    private fun analyzeWithFlashLite(apiKey: String, jpegBytes: ByteArray): String {
        val previewBytes = downscaleForUpload(jpegBytes, maxLongEdge = 1024, quality = 82)
        val b64 = Base64.encodeToString(previewBytes, Base64.NO_WRAP)

        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$MODEL_FLASH_LITE:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        val ask = "In 2 short sentences, list: (1) any visible text that should be kept crystal clear and accurately spelled, (2) any noise, blur, or white-balance color cast to fix."
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", ask))
                            .put(
                                JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", "image/jpeg")
                                        .put("data", b64)
                                )
                            )
                    )
                )
            )
        }

        BufferedOutputStream(conn.outputStream).use { out ->
            out.write(payload.toString().toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) return ""

        val root = JSONObject(body)
        val candidates = root.optJSONArray("candidates") ?: return ""
        val parts = candidates.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val t = parts.optJSONObject(i)?.optString("text", "") ?: ""
            if (t.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(t.trim())
            }
        }
        return sb.toString().replace('\n', ' ').take(320)
    }

    private fun callGeminiImageEdit(
        apiKey: String,
        model: String,
        jpegBytes: ByteArray,
        prompt: String
    ): ByteArray? {
        val uploadBytes = downscaleForUpload(jpegBytes, maxLongEdge = 4096, quality = 95)
        val b64 = Base64.encodeToString(uploadBytes, Base64.NO_WRAP)

        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", "$prompt\nKeep all text, faces and composition unchanged. Do not invent detail."))
                            .put(
                                JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", "image/jpeg")
                                        .put("data", b64)
                                )
                            )
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject().put("responseModalities", JSONArray().put("IMAGE").put("TEXT")).apply {
                    // Without this the model returns about 1 MP
                    if (model != MODEL_NANO_BANANA_LEGACY) {
                        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        android.graphics.BitmapFactory.decodeByteArray(uploadBytes, 0, uploadBytes.size, o)
                        val r = if (o.outHeight > 0) o.outWidth.toFloat() / o.outHeight else 1.33f
                        val shape = if (r > 1.55f) "16:9" else if (r > 1.15f) "4:3" else if (r > 0.87f) "1:1" else if (r > 0.65f) "3:4" else "9:16"
                        put("imageConfig", JSONObject().put("imageSize", "4K").put("aspectRatio", shape))
                    }
                }
            )
        }

        BufferedOutputStream(conn.outputStream).use { out ->
            out.write(payload.toString().toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()

        if (code !in 200..299) {
            throw RuntimeException("HTTP $code")
        }

        val root = JSONObject(body)
        val candidates = root.optJSONArray("candidates") ?: return null
        for (i in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(i)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: continue
            for (j in 0 until parts.length()) {
                val part = parts.optJSONObject(j) ?: continue
                val inline = part.optJSONObject("inlineData")
                    ?: part.optJSONObject("inline_data")
                    ?: continue
                val data = inline.optString("data", "")
                if (data.isNotEmpty()) {
                    return Base64.decode(data, Base64.DEFAULT)
                }
            }
        }
        return null
    }

    private fun downscaleForUpload(jpegBytes: ByteArray, maxLongEdge: Int, quality: Int): ByteArray {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        val longEdge = maxOf(opts.outWidth, opts.outHeight)
        if (longEdge <= maxLongEdge) return jpegBytes
        val sample = (longEdge.toFloat() / maxLongEdge).roundToInt().coerceAtLeast(1)
        val decoded = BitmapFactory.decodeByteArray(
            jpegBytes, 0, jpegBytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return jpegBytes
        val out = ByteArrayOutputStream()
        decoded.compress(Bitmap.CompressFormat.JPEG, quality, out)
        decoded.recycle()
        return out.toByteArray()
    }

    /**
     * Upgraded on-device fallback:
     * 1. Mild grey-world auto white-balance damping (22% strength, neutralizes harsh color casts).
     * 2. Accurate balanced ColorMatrix + optional user-requested mood.
     * 3. Adaptive flat-region denoise + capped fine edge/text peaking.
     */
    fun enhanceLocally(jpegBytes: ByteArray, userAsk: String = ""): ByteArray {
        val src = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
        val w = src.width
        val h = src.height
        val lower = userAsk.lowercase()

        val wantBw = lower.contains("b&w") || lower.contains("black and white") || lower.contains("noir") || lower.contains("mono")
        val wantWarm = lower.contains("warm") || lower.contains("amber") || lower.contains("golden") || lower.contains("sunset")
        val wantCool = lower.contains("cool") || lower.contains("crisp") || lower.contains("porcelain")
        val extraSharp = lower.contains("sharp") || lower.contains("text") || lower.contains("clear") || lower.contains("detail")

        // Measure sampled RGB means for gentle auto white balance
        val pixelsRaw = IntArray(w * h)
        src.getPixels(pixelsRaw, 0, w, 0, 0, w, h)
        src.recycle()

        var rSum = 0.0
        var gSum = 0.0
        var bSum = 0.0
        var count = 0
        val step = maxOf(1, (w * h) / 40_000)
        var i = 0
        while (i < pixelsRaw.size) {
            val c = pixelsRaw[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val l = 0.299 * r + 0.587 * g + 0.114 * b
            if (l in 28.0..235.0) {
                rSum += r
                gSum += g
                bSum += b
                count++
            }
            i += step
        }

        var rGain = 1f
        var gGain = 1f
        var bGain = 1f
        if (!wantBw && !wantWarm && !wantCool && count > 100) {
            val rMean = (rSum / count).toFloat().coerceAtLeast(1f)
            val gMean = (gSum / count).toFloat().coerceAtLeast(1f)
            val bMean = (bSum / count).toFloat().coerceAtLeast(1f)
            val gray = (rMean + gMean + bMean) / 3f
            // 22% damped correction so warm sunsets stay natural while indoor yellow/blue casts clear up
            rGain = (1f + ((gray / rMean) - 1f) * 0.22f).coerceIn(0.92f, 1.09f)
            gGain = (1f + ((gray / gMean) - 1f) * 0.22f).coerceIn(0.94f, 1.06f)
            bGain = (1f + ((gray / bMean) - 1f) * 0.22f).coerceIn(0.92f, 1.10f)
        }

        val graded = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        graded.setPixels(pixelsRaw, 0, w, 0, 0, w, h)

        val cm = ColorMatrix()
        when {
            wantBw -> cm.setSaturation(0f)
            wantWarm -> {
                cm.setSaturation(1.08f)
                cm.postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            1.06f, 0f, 0f, 0f, 4f,
                            0f, 1.02f, 0f, 0f, 1f,
                            0f, 0f, 0.92f, 0f, -3f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            wantCool -> {
                cm.setSaturation(1.04f)
                cm.postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            0.97f, 0f, 0f, 0f, 0f,
                            0f, 1.01f, 0f, 0f, 2f,
                            0f, 0f, 1.06f, 0f, 4f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            else -> {
                cm.setSaturation(1.06f)
                cm.postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            rGain * 1.03f, 0f, 0f, 0f, -2f,
                            0f, gGain * 1.03f, 0f, 0f, -2f,
                            0f, 0f, bGain * 1.03f, 0f, -2f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
        }

        val tmpBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(tmpBmp).drawBitmap(graded, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        })
        graded.recycle()

        val pixels = IntArray(w * h)
        tmpBmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = pixels.copyOf()
        val sharpGain = if (extraSharp) 0.58f else 0.42f
        val edgeGate = 14f

        for (py in 1 until h - 1) {
            val row = py * w
            for (px in 1 until w - 1) {
                val idx = row + px
                val c = pixels[idx]
                val l = pixels[idx - 1]
                val r = pixels[idx + 1]
                val u = pixels[idx - w]
                val d = pixels[idx + w]

                val cLum = lum(c)
                val avgLum = (lum(l) + lum(r) + lum(u) + lum(d)) * 0.25f
                val grad = abs(lum(r) - lum(l)) + abs(lum(d) - lum(u))

                val delta = if (grad < edgeGate) {
                    (avgLum - cLum) * 0.22f
                } else {
                    ((cLum - avgLum) * sharpGain).coerceIn(-18f, 18f)
                }

                val nr = (((c shr 16) and 0xFF) + delta).roundToInt().coerceIn(0, 255)
                val ng = (((c shr 8) and 0xFF) + delta).roundToInt().coerceIn(0, 255)
                val nb = ((c and 0xFF) + delta).roundToInt().coerceIn(0, 255)
                out[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }

        tmpBmp.setPixels(out, 0, w, 0, 0, w, h)
        val baos = ByteArrayOutputStream()
        tmpBmp.compress(Bitmap.CompressFormat.JPEG, 96, baos)
        tmpBmp.recycle()
        return baos.toByteArray()
    }

    private fun lum(argb: Int): Float {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }
}
