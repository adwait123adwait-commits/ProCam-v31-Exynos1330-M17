package com.example.procam

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val GlassAccentYellow = Color(0xFFFFD60A)
val GlassActiveGreen = Color(0xFF30D158)

/**
 * iOS-26-inspired Liquid Glass modifier (adapted from Stable Action LiquidGlassActionToggle).
 * Uses translucent dark frost fill + specular diagonal rim highlight + subtle outer elevation
 * with zero expensive RenderEffect blur per frame so animations stay silky smooth at 60-120 fps.
 */
fun Modifier.liquidGlass(
    shape: Shape = CircleShape,
    tintAlpha: Float = 0.42f,
    highlightAlpha: Float = 0.34f,
    elevation: Dp = 8.dp
): Modifier = this
    .shadow(elevation = elevation, shape = shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
    .clip(shape)
    .background(
        Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.14f),
                Color(0xFF141418).copy(alpha = tintAlpha),
                Color.Black.copy(alpha = tintAlpha + 0.14f)
            )
        )
    )
    .border(
        width = 0.85.dp,
        brush = Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = highlightAlpha),
                Color.White.copy(alpha = 0.08f),
                Color.White.copy(alpha = highlightAlpha * 0.45f)
            )
        ),
        shape = shape
    )

/** Spring-animated Liquid Glass pill button. */
@Composable
fun GlassPill(
    text: String,
    selected: Boolean = false,
    accent: Color = GlassAccentYellow,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.03f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "pillScale"
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) accent else Color.White.copy(alpha = 0.92f),
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "pillText"
    )
    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .liquidGlass(
                shape = CircleShape,
                tintAlpha = if (selected) 0.56f else 0.36f,
                highlightAlpha = if (selected) 0.52f else 0.28f,
                elevation = if (selected) 10.dp else 4.dp
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 11.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1
        )
    }
}

/**
 * Sliding Liquid Glass mode switcher: a glowing frosted capsule glides smoothly
 * underneath the active mode with spring physics.
 */
@Composable
fun LiquidGlassModeBar(
    modes: List<Mode>,
    selected: Mode,
    onSelect: (Mode) -> Unit,
    modifier: Modifier = Modifier
) {
    val idx = modes.indexOf(selected).coerceAtLeast(0)
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(38.dp)
            .liquidGlass(shape = CircleShape, tintAlpha = 0.44f, highlightAlpha = 0.36f, elevation = 6.dp)
            .padding(3.dp)
    ) {
        val segW = maxWidth / modes.size.coerceAtLeast(1)
        val indicatorOffset by animateDpAsState(
            targetValue = segW * idx,
            animationSpec = spring(dampingRatio = 0.70f, stiffness = Spring.StiffnessMediumLow),
            label = "modeIndicator"
        )

        // Sliding white/amber glass capsule
        Box(
            modifier = Modifier
                .offset(x = indicatorOffset)
                .width(segW)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.28f),
                            Color.White.copy(alpha = 0.14f)
                        )
                    )
                )
                .border(
                    0.7.dp,
                    Color.White.copy(alpha = 0.45f),
                    CircleShape
                )
        )

        Row(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            modes.forEach { m ->
                val active = m == selected
                val labelColor by animateColorAsState(
                    targetValue = if (active) GlassAccentYellow else Color.White.copy(alpha = 0.76f),
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    label = "modeText"
                )
                Box(
                    modifier = Modifier
                        .width(segW)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(m) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when (m) {
                            Mode.PHOTO -> "Photo"
                            Mode.PORTRAIT -> "Portrait"
                            Mode.PORTRAIT_VIDEO -> "Portrait Vid"
                            Mode.NIGHT -> "Night"
                            Mode.HDR -> "HDR"
                            Mode.VIDEO -> "Video"
                        },
                        color = labelColor,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
    }
}

/** Frosted container card shape used for floating Pro Controls & Zoom Ruler. */
fun Modifier.liquidGlassCard(radius: Dp = 18.dp): Modifier =
    liquidGlass(shape = RoundedCornerShape(radius), tintAlpha = 0.56f, highlightAlpha = 0.36f, elevation = 10.dp)
