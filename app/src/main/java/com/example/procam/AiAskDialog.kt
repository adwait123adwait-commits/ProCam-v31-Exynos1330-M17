package com.example.procam

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

/**
 * ProCam v22.0 — AI Ask Photo Editor & Gemini 3.5 Flash-Lite + Nano Banana 3 Settings Dialog.
 */
@Composable
fun AiAskDialog(
    hasLatestPhoto: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onApplyEdit: (prompt: String) -> Unit
) {
    val ctx = LocalContext.current
    var askText by remember { mutableStateOf("") }
    var basePrompt by remember { mutableStateOf(NanoBananaAi.getBasePrompt(ctx)) }
    var apiKey by remember { mutableStateOf(NanoBananaAi.getApiKey(ctx)) }
    var autoEnhance by remember { mutableStateOf(NanoBananaAi.isAutoEnhanceEnabled(ctx)) }
    var preAnalyze by remember { mutableStateOf(NanoBananaAi.isPreAnalyzeEnabled(ctx)) }
    var selectedModel by remember { mutableStateOf(NanoBananaAi.getImageModelName(ctx)) }
    var showSettings by remember { mutableStateOf(false) }

    val quickChips = listOf(
        "Sharp + Text",
        "Denoise",
        "Accurate Color",
        "Warm Golden",
        "Cool Crisp",
        "B&W Noir"
    )

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xF2121318))
                .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(22.dp))
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "AI Ask · 3.5 Lite + NB3",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                GlassPill(
                    text = if (showSettings) "Hide Key" else "API / Base",
                    selected = showSettings
                ) { showSettings = !showSettings }
            }

            // Image model picker (Nano Banana 3 default)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                NanoBananaAi.AVAILABLE_IMAGE_MODELS.forEach { (id, label) ->
                    val active = selectedModel == id
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (active) GlassAccentYellow else Color.White.copy(alpha = 0.10f))
                            .border(
                                1.dp,
                                if (active) GlassAccentYellow else Color.White.copy(alpha = 0.18f),
                                CircleShape
                            )
                            .clickable {
                                selectedModel = id
                                NanoBananaAi.setImageModelName(ctx, id)
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            label,
                            color = if (active) Color.Black else Color.White,
                            fontSize = 10.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }

            Text(
                if (hasLatestPhoto) "Ask AI to edit your latest photo (base quality prompt is auto-included)."
                else "Take a photo first, then use AI Ask to edit or enhance it.",
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 11.sp
            )

            // Quick edit chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                quickChips.forEach { chip ->
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.12f))
                            .border(1.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                            .clickable {
                                askText = if (askText.isBlank()) chip else "$askText, $chip"
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(chip, color = Color.White, fontSize = 11.sp)
                    }
                }
            }

            // Custom AI Ask input
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(74.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(14.dp))
                    .padding(10.dp)
            ) {
                if (askText.isEmpty()) {
                    Text(
                        "e.g. make the signboard text crystal clear, reduce noise, natural colors…",
                        color = Color.White.copy(alpha = 0.38f),
                        fontSize = 12.sp
                    )
                }
                BasicTextField(
                    value = askText,
                    onValueChange = { askText = it },
                    textStyle = TextStyle(color = Color.White, fontSize = 12.sp),
                    cursorBrush = SolidColor(GlassAccentYellow),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // Toggles
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.06f))
                    .clickable {
                        autoEnhance = !autoEnhance
                        NanoBananaAi.setAutoEnhanceEnabled(ctx, autoEnhance)
                    }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Auto-enhance every photo", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Text(
                    if (autoEnhance) "ON" else "OFF",
                    color = if (autoEnhance) GlassActiveGreen else Color.White.copy(alpha = 0.5f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.06f))
                    .clickable {
                        preAnalyze = !preAnalyze
                        NanoBananaAi.setPreAnalyzeEnabled(ctx, preAnalyze)
                    }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("3.5 Flash-Lite pre-analysis", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Text(
                    if (preAnalyze) "ON" else "OFF",
                    color = if (preAnalyze) GlassActiveGreen else Color.White.copy(alpha = 0.5f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            if (showSettings) {
                Text(
                    "Gemini API Key (saved locally; leave empty for offline enhancement)",
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 10.sp
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    if (apiKey.isEmpty()) {
                        Text("AIza…", color = Color.White.copy(alpha = 0.35f), fontSize = 11.sp)
                    }
                    BasicTextField(
                        value = apiKey,
                        onValueChange = {
                            apiKey = it
                            NanoBananaAi.setApiKey(ctx, it)
                        },
                        singleLine = true,
                        textStyle = TextStyle(color = Color.White, fontSize = 11.sp),
                        cursorBrush = SolidColor(GlassAccentYellow),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Spacer(Modifier.height(2.dp))
                Text(
                    "Base Prompt (sent on every photo)",
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 10.sp
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(74.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(10.dp))
                        .padding(8.dp)
                ) {
                    BasicTextField(
                        value = basePrompt,
                        onValueChange = {
                            basePrompt = it
                            NanoBananaAi.setBasePrompt(ctx, it)
                        },
                        textStyle = TextStyle(color = Color.White.copy(alpha = 0.9f), fontSize = 11.sp),
                        cursorBrush = SolidColor(GlassAccentYellow),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.10f))
                        .clickable { onDismiss() }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Close", color = Color.White, fontSize = 12.sp)
                }
                Box(
                    modifier = Modifier
                        .weight(1.4f)
                        .clip(CircleShape)
                        .background(
                            if (hasLatestPhoto && !busy) GlassAccentYellow
                            else Color.White.copy(alpha = 0.18f)
                        )
                        .clickable(enabled = hasLatestPhoto && !busy) {
                            NanoBananaAi.setBasePrompt(ctx, basePrompt)
                            NanoBananaAi.setApiKey(ctx, apiKey)
                            onApplyEdit(askText.trim())
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (busy) "Working…" else "Apply AI Edit",
                        color = if (hasLatestPhoto && !busy) Color.Black else Color.White.copy(alpha = 0.5f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}
