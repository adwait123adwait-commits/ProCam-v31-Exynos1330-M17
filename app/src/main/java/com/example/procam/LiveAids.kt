package com.example.procam

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Live focus peaking and brightness histogram, sampled from the preview. */
@Composable
fun LiveAids(frame: () -> Bitmap?) {
    var peaking by remember { mutableStateOf(false) }
    var histogram by remember { mutableStateOf(false) }
    var edges by remember { mutableStateOf<Bitmap?>(null) }
    var bins by remember { mutableStateOf(IntArray(64)) }

    LaunchedEffect(peaking, histogram) {
        while (peaking || histogram) {
            frame()?.let { full ->
                val (mask, counts) = withContext(Dispatchers.Default) { analyse(full) }
                edges = mask
                bins = counts
            }
            delay(150L)
        }
    }

    Box(Modifier.fillMaxSize()) {
        if (peaking) edges?.let {
            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
        if (histogram) Canvas(Modifier.align(Alignment.TopEnd).padding(8.dp).size(96.dp, 48.dp)) {
            val top = bins.maxOrNull()?.coerceAtLeast(1) ?: 1
            val step = size.width / bins.size
            bins.forEachIndexed { i, n ->
                val x = i * step
                drawLine(Color.White, Offset(x, size.height), Offset(x, size.height * (1 - n.toFloat() / top)), step)
            }
        }
        Row(Modifier.align(Alignment.BottomStart)) {
            TextButton(onClick = { peaking = !peaking }) { Text("Peak", color = if (peaking) Color.Yellow else Color.White) }
            TextButton(onClick = { histogram = !histogram }) { Text("Hist", color = if (histogram) Color.Yellow else Color.White) }
        }
    }
}

private fun analyse(full: Bitmap): Pair<Bitmap, IntArray> {
    val w = 240
    val h = (w * full.height / full.width).coerceAtLeast(2)
    val small = Bitmap.createScaledBitmap(full, w, h, true)
    val p = IntArray(w * h)
    small.getPixels(p, 0, w, 0, 0, w, h)
    val luma = IntArray(p.size) { ((p[it] shr 16 and 255) * 3 + (p[it] shr 8 and 255) * 6 + (p[it] and 255)) / 10 }
    val bins = IntArray(64)
    luma.forEach { bins[it / 4]++ }
    val mask = IntArray(p.size)
    for (y in 0 until h - 1) for (x in 0 until w - 1) {
        val i = y * w + x
        if (abs(luma[i] - luma[i + 1]) + abs(luma[i] - luma[i + w]) > 45) mask[i] = 0xFF00FF66.toInt()
    }
    return Bitmap.createBitmap(mask, w, h, Bitmap.Config.ARGB_8888) to bins
}
