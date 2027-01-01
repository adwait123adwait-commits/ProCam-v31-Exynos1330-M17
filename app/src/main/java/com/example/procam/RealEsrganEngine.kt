package com.example.procam

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.nio.FloatBuffer
import java.util.concurrent.Executors

/** On-phone photo restoration: 4x in tiles, averaged back to the original size. */
object RealEsrganEngine {
    private const val CORE = 240
    private const val PAD = 8
    private const val TILE = CORE + PAD * 2
    private const val OUT = TILE * 4
    private const val MAX_PIXELS = 16_500_000L

    /** Own thread, so the next shots are not held up. */
    val worker = Executors.newSingleThreadExecutor()
    private var session: OrtSession? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("procam_sr", Context.MODE_PRIVATE)
    fun isEnabled(ctx: Context) = prefs(ctx).getBoolean("on", false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("on", on).apply()

    fun isFast(ctx: Context) = prefs(ctx).getBoolean("fast", true)
    fun setFast(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("fast", on).apply()
    /** Higher = more model denoise and sharpness, lower = closer to the original. */
    fun strength(ctx: Context) = prefs(ctx).getFloat("strength", 0.85f)
    fun setStrength(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("strength", v).apply()

    private fun session(ctx: Context): OrtSession = session ?: run {
        val bytes = ctx.assets.open("realesr-general-x4v3.onnx").use { it.readBytes() }
        fun options() = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2)
            setSymbolicDimensionValue("batch_size", 1L)
            setSymbolicDimensionValue("height", TILE.toLong())
            setSymbolicDimensionValue("width", TILE.toLong())
        }
        val env = OrtEnvironment.getEnvironment()
        // Try the phone's accelerator first, fall back to CPU
        val made = try {
            env.createSession(bytes, options().apply { addNnapi(java.util.EnumSet.of(ai.onnxruntime.providers.NNAPIFlags.USE_FP16)) })
        } catch (e: Throwable) {
            env.createSession(bytes, options())
        }
        made.also { session = it }
    }

    /** Returns null if the photo is too large. Run on [worker]. */
    fun enhance(ctx: Context, jpeg: ByteArray, zoom: Float): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) return null
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        // Zoomed shots hold less real detail, and Fast mode shrinks the input: both mean fewer tiles
        val scale = if (isFast(ctx)) { if (zoom >= 3f) 0.25f else 0.5f } else { if (zoom >= 2f) 0.5f else 1f }
        val input0 = if (scale == 1f) src else
            Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true)
        val step = (4 * scale).toInt()        // model pixels averaged into one output pixel
        val w = (input0.width * 4) / step
        val h = (input0.height * 4) / step
        val inW = input0.width
        val inH = input0.height
        val outCore = (CORE * 4) / step
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val env = OrtEnvironment.getEnvironment()
        val model = session(ctx)
        val area = TILE * TILE
        val pixels = IntArray(area)
        val input = FloatArray(area * 3)
        val core = IntArray(outCore * outCore)
        val row = IntArray(TILE)
        val outArea = OUT * OUT

        val power = ctx.getSystemService(android.os.PowerManager::class.java)
        for (ty in 0 until inH step CORE) for (tx in 0 until inW step CORE) {
            var waited = 0
            while (power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE && waited++ < 30) Thread.sleep(2000L)
            // Read the tile a row at a time, repeating edge pixels past the border
            val left = maxOf(tx - PAD, 0)
            val count = minOf(tx - PAD + TILE, inW) - left
            for (y in 0 until TILE) {
                input0.getPixels(row, 0, TILE, left, (ty + y - PAD).coerceIn(0, inH - 1), count, 1)
                for (x in 0 until TILE) {
                    val p = row[(tx + x - PAD - left).coerceIn(0, count - 1)]
                    val i = y * TILE + x
                    pixels[i] = p
                    input[i] = (p shr 16 and 255) / 255f
                    input[area + i] = (p shr 8 and 255) / 255f
                    input[2 * area + i] = (p and 255) / 255f
                }
            }
            val cw = minOf(outCore, w - tx * 4 / step)
            val ch = minOf(outCore, h - ty * 4 / step)
            // Pause while the phone is very hot
            val power = ctx.getSystemService(android.os.PowerManager::class.java)
            while (power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE) Thread.sleep(3000)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, TILE.toLong(), TILE.toLong())).use { tensor ->
                model.run(mapOf("input" to tensor)).use { outputs ->
                    val out = (outputs[0] as OnnxTensor).floatBuffer
                    for (y in 0 until ch) for (x in 0 until cw) {
                        var color = 0xFF shl 24
                        for (c in 0..2) {
                            var sum = 0f
                            for (dy in 0 until step) for (dx in 0 until step) {
                                sum += out.get(c * outArea + (PAD * 4 + y * step + dy) * OUT + PAD * 4 + x * step + dx)
                            }
                            val v = (sum / (step * step) * 255f).toInt().coerceIn(0, 255)
                            color = color or (v shl (16 - c * 8))
                        }
                        core[y * outCore + x] = color
                    }
                }
            }
            result.setPixels(core, 0, outCore, tx * 4 / step, ty * 4 / step, cw, ch)
        }
        // Blend some of the original back over the model's output
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        val keep = 1f - strength(ctx)
        paint.alpha = ((if (scale < 1f && zoom < 2f) maxOf(keep, 0.4f) else keep) * 255).toInt()
        android.graphics.Canvas(result).drawBitmap(src, null, android.graphics.Rect(0, 0, w, h), paint)
        if (input0 !== src) input0.recycle()
        src.recycle()
        return ByteArrayOutputStream().also {
            result.compress(Bitmap.CompressFormat.JPEG, 97, it)
            result.recycle()
        }.toByteArray()
    }
}
