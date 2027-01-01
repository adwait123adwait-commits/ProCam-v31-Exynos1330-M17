package com.example.procam

import kotlinx.coroutines.launch
import android.Manifest
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlin.math.abs

private val ZOOM_PRESETS = listOf(0.6f, 1.0f, 2.0f, 3.5f, 5.0f, 10.0f)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EnhanceService.resume(this)  // finish anything left over
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) { ProCamApp(this) }
        }
    }
}

@Composable
fun ProCamApp(activity: ComponentActivity) {
    val orientation = remember { OrientationSensor(activity) }
    val engine = remember { CameraEngine(activity, orientation) }

    var granted by remember { mutableStateOf(false) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var status by remember { mutableStateOf("Starting…") }
    var settings by remember { mutableStateOf(Settings()) }
    var pro by remember { mutableStateOf(ProSettings()) }
    var proOn by remember { mutableStateOf(false) }
    var showAiAsk by remember { mutableStateOf(false) }
    var isLandscape by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            val deg = abs(engine.currentLevelErrorDeg())
            if (!isLandscape && deg > 52f) isLandscape = true
            else if (isLandscape && deg < 38f) isLandscape = false
            delay(120L)
        }
    }
    val isVideoAny = settings.mode == Mode.VIDEO || settings.mode == Mode.PORTRAIT_VIDEO
    val previewAspect = if (isVideoAny) 9f / 16f else 3f / 4f
    var showSettings by remember { mutableStateOf(false) }
    var gridOn by remember { mutableStateOf(false) }
    var timerSec by remember { mutableStateOf(0) }
    var countdown by remember { mutableStateOf(0) }
    val timerScope = androidx.compose.runtime.rememberCoroutineScope()
    var selfTrainOn by remember { mutableStateOf(engine.isSelfTrainEnabled()) }
    var filtersOn by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var latest by remember { mutableStateOf<Uri?>(null) }
    var thumb by remember { mutableStateOf<Bitmap?>(null) }
    var mediaSavedCount by remember { mutableIntStateOf(0) }
    var hwBadge by remember { mutableStateOf(ActiveHardwareBadge()) }

    // Zoom: 0.6x (dedicated UW lens) -> 1x -> 2x (lossless) -> 5x -> 10x (digital)
    var zoom by remember { mutableFloatStateOf(1.0f) }
    var showZoomMeter by remember { mutableStateOf(false) }

    // Draw-phase-only motion state (ZERO full-screen recomposition at 60-120 fps!)
    val liveRollRad = remember { mutableFloatStateOf(0f) }
    val liveShiftX = remember { mutableFloatStateOf(0f) }
    val liveShiftY = remember { mutableFloatStateOf(0f) }
    val liveScale = remember { mutableFloatStateOf(1f) }
    val liveErrorDeg = remember { mutableFloatStateOf(0f) }

    // Tap-to-focus / Subject Lock reticle
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var subjectLocked by remember { mutableStateOf(false) }
    var viewW by remember { mutableFloatStateOf(1f) }
    var viewH by remember { mutableFloatStateOf(1f) }
    val trackNormX = remember { mutableFloatStateOf(0.5f) }
    val trackNormY = remember { mutableFloatStateOf(0.5f) }

    DisposableEffect(Unit) {
        orientation.start()
        onDispose { orientation.stop() }
    }

    // Stabilization (EIS + Horizon Lock 360°) ONLY engages when LOCKED onto a subject via long-press!
    val isHorizonArmed = (settings.mode == Mode.VIDEO || settings.mode == Mode.PORTRAIT_VIDEO) && settings.horizonLock
    val isHorizonActive = isHorizonArmed && subjectLocked
    LaunchedEffect(isHorizonArmed) {
        if (!isHorizonArmed && subjectLocked) {
            subjectLocked = false
            engine.unlockSubject()
        }
    }
    LaunchedEffect(isHorizonActive, hwBadge.hasOis) {
        if (!isHorizonActive) {
            liveRollRad.floatValue = 0f
            liveShiftX.floatValue = 0f
            liveShiftY.floatValue = 0f
            liveScale.floatValue = 1f
            liveErrorDeg.floatValue = 0f
            return@LaunchedEffect
        }
        while (true) {
            withFrameNanos {
                val s = orientation.snapshot()
                val tr = engine.subjectTrackState()
                trackNormX.floatValue = tr.normX
                trackNormY.floatValue = tr.normY
                val t = HorizonLockMath.compute(
                    snap = s,
                    srcAspect = 9f / 16f,
                    outAspect = 9f / 16f,
                    constantScale = true,
                    hasHardwareOis = hwBadge.hasOis,
                    zeroCrop = true
                )
                liveRollRad.floatValue = t.counterRollRad
                liveScale.floatValue = t.safeScale
                liveShiftX.floatValue = (t.shiftNormX + tr.shiftX * 0.85f).coerceIn(-0.18f, 0.18f)
                liveShiftY.floatValue = (t.shiftNormY + tr.shiftY * 0.85f).coerceIn(-0.18f, 0.18f)
                liveErrorDeg.floatValue = s.levelErrorDeg
            }
        }
    }

    // Auto-fade focus ring only when not locked
    LaunchedEffect(focusPoint, subjectLocked) {
        if (focusPoint != null && !subjectLocked) {
            delay(1800L)
            focusPoint = null
        }
    }

    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        granted = result[Manifest.permission.CAMERA] == true
        if (!granted) status = "Camera permission is needed"
    }

    LaunchedEffect(Unit) {
        val list = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.READ_MEDIA_IMAGES
        else list += Manifest.permission.READ_EXTERNAL_STORAGE
        askPermissions.launch(list.toTypedArray())
    }

    LaunchedEffect(granted, previewView) {
        val v = previewView
        if (granted && v != null) {
            engine.start(
                v = v,
                s = settings,
                onZoomBounds = { _, _, cur -> zoom = cur },
                onHardwareBadge = { hwBadge = it },
                onStatus = { status = it }
            )
        }
    }

    LaunchedEffect(settings) { engine.configure(settings) }
    LaunchedEffect(previewView, settings.filter) {
        previewView?.let { settings.filter.applyLiveToView(it) }
    }
    LaunchedEffect(proOn, pro) { engine.applyPro(if (proOn) pro else ProSettings()) }

    // Reload thumbnail ONLY when granted or a new photo/video is actually saved (prevents UI lag!)
    LaunchedEffect(granted, mediaSavedCount) {
        latest = if (granted) latestPhotoUri(activity) else null
        thumb = latest?.let { loadThumb(activity, it) }
    }

    fun updateZoom(newZ: Float) {
        val clamped = newZ.coerceIn(CameraEngine.MIN_UI_ZOOM, CameraEngine.MAX_UI_ZOOM)
        zoom = clamped
        engine.setZoom(clamped)
    }

    fun onShutter() {
        activity.window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        when {
            settings.mode == Mode.VIDEO || settings.mode == Mode.PORTRAIT_VIDEO -> {
                val started = engine.toggleRecording(
                    onSaved = { mediaSavedCount++ },
                    onStatus = { status = it }
                )
                recording = started
                status = if (started) "Recording…" else "Saving video…"
            }
            busy -> Unit
            settings.mode == Mode.HDR -> {
                busy = true
                status = "HDR: hold still"
                engine.takeHdr(onSaved = { mediaSavedCount++ }) { busy = false; status = it }
            }
            else -> {
                busy = true
                status = when (settings.mode) { Mode.NIGHT -> "Night: hold still"; Mode.PORTRAIT -> "Portrait bokeh…"; else -> "Capturing…" }
                engine.takePhoto(
                    onSaved = { mediaSavedCount++ },
                    onCaptured = {
                        busy = false
                        status = if (settings.ultraHigh) "Processing 50MP…" else "Processing…"
                    }
                ) { busy = false; status = it }
            }
        }
    }

    val shutterScale by animateFloatAsState(
        targetValue = if (busy) 0.90f else if (recording) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium),
        label = "shutterScale"
    )
    val shutterCorner by animateDpAsState(
        targetValue = if (recording) 14.dp else 36.dp,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "shutterCorner"
    )

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .systemBarsPadding()
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        // ── Liquid Glass Top Bar ──
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val flashLabel = when (settings.flash) {
                FlashMode.OFF -> "Flash Off"
                FlashMode.AUTO -> "Flash A"
                FlashMode.ON -> if (settings.mode == Mode.VIDEO || settings.mode == Mode.PORTRAIT_VIDEO) "Torch On" else "Flash On"
            }
            GlassPill(text = flashLabel, selected = settings.flash != FlashMode.OFF) {
                val next = when (settings.flash) {
                    FlashMode.OFF -> FlashMode.AUTO
                    FlashMode.AUTO -> FlashMode.ON
                    FlashMode.ON -> FlashMode.OFF
                }
                settings = settings.copy(flash = next)
            }

            GlassPill(
                text = if (settings.filter == PhotoFilter.NATURAL) "Filters" else settings.filter.label,
                selected = filtersOn || settings.filter != PhotoFilter.NATURAL
            ) {
                filtersOn = !filtersOn
                if (filtersOn) proOn = false
            }

            when (settings.mode) {
                Mode.VIDEO -> {
                    GlassPill(
                        text = when {
                            !settings.horizonLock -> "Stab Off"
                            subjectLocked -> "Locked ✓"
                            else -> "Lock Subject"
                        },
                        selected = settings.horizonLock
                    ) {
                        if (settings.horizonLock) {
                            subjectLocked = false
                            focusPoint = null
                            engine.unlockSubject()
                            settings = settings.copy(horizonLock = false, stabilize = false)
                            status = "Stabilization off"
                        } else {
                            settings = settings.copy(horizonLock = true, stabilize = true)
                            status = "Long-press any object to lock EIS + Horizon"
                        }
                    }
                }
                Mode.PORTRAIT, Mode.PORTRAIT_VIDEO -> GlassPill(
                    text = when (settings.portraitBlur) { 1 -> "f/5.6"; 2 -> "f/4.0"; 3 -> "f/2.8"; else -> "f/1.4" },
                    selected = true
                ) {
                    settings = settings.copy(portraitBlur = if (settings.portraitBlur >= 4) 1 else settings.portraitBlur + 1)
                }
                else -> {}
            }
            GlassPill(text = "⚙ Settings", selected = showSettings) { showSettings = true }
        }

        // Hardware + status row
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp, start = 4.dp, end = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(status, color = Color.White.copy(alpha = 0.78f), fontSize = 11.sp, maxLines = 1)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (hwBadge.hasOis) {
                    Text(
                        "OIS",
                        color = GlassActiveGreen,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(GlassActiveGreen.copy(alpha = 0.16f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (hwBadge.usingDedicatedUltraWide) {
                    Text(
                        "UW LENS",
                        color = GlassAccentYellow,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(GlassAccentYellow.copy(alpha = 0.16f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }

        // ── Full Unobstructed GPU Viewfinder ──
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFF0E0E10))
                .onSizeChanged { sz ->
                    viewW = sz.width.toFloat().coerceAtLeast(1f)
                    viewH = sz.height.toFloat().coerceAtLeast(1f)
                }
                .pointerInput(settings.mode) {
                    detectTapGestures(
                        onTap = { offset ->
                            if (subjectLocked) {
                                subjectLocked = false
                                engine.unlockSubject()
                                status = "Unlocked · Long-press object to lock"
                            }
                            focusPoint = offset
                            engine.focusAt(offset.x, offset.y)
                        },
                        onLongPress = { offset ->
                            val nx = (offset.x / viewW).coerceIn(0.08f, 0.92f)
                            val ny = (offset.y / viewH).coerceIn(0.08f, 0.92f)
                            trackNormX.floatValue = nx
                            trackNormY.floatValue = ny
                            focusPoint = offset
                            if (settings.mode == Mode.VIDEO || settings.mode == Mode.PORTRAIT_VIDEO) {
                                settings = settings.copy(horizonLock = true, stabilize = true)
                            }
                            subjectLocked = true
                            engine.lockSubjectAt(nx, ny)
                            engine.focusAt(offset.x, offset.y)
                            status = "Locked · EIS + Horizon 360° active"
                        }
                    )
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, gestureZoom, _ ->
                        if (abs(gestureZoom - 1f) > 0.015f) {
                            updateZoom(zoom * gestureZoom)
                        }
                    }
                }
        ) {
            // Fixed preview frame: 3:4 photo, 9:16 video
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .aspectRatio(previewAspect)
                    .clip(RoundedCornerShape(16.dp))
            ) {
            // Draw-phase-only GPU counter-rotation (ZERO Compose recomposition!)
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        rotationZ = Math.toDegrees(liveRollRad.floatValue.toDouble()).toFloat()
                        scaleX = liveScale.floatValue
                        scaleY = liveScale.floatValue
                        translationX = liveShiftX.floatValue * size.width * 0.5f
                        translationY = liveShiftY.floatValue * size.height * 0.5f
                    },
                factory = { c ->
                    PreviewView(c).apply {
                        // Direct GPU SurfaceView for maximum smoothness on Exynos 1330 / Mali-G68 MP2
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                    }.also { pv ->
                        settings.filter.applyLiveToView(pv)
                        previewView = pv
                    }
                }
            )
                if (isLandscape) {
                    Text(
                        if (isVideoAny) "16:9" else "4:3 · LANDSCAPE",
                        color = GlassAccentYellow,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                if (gridOn) GridLines()
                LiveAids { previewView?.bitmap }
                if (countdown > 0) androidx.compose.material3.Text(
                    "$countdown", color = Color.White,
                    style = androidx.compose.material3.MaterialTheme.typography.displayLarge,
                    modifier = Modifier.align(Alignment.Center)
                )
            }

            // Live hardware ColorMatrix RenderEffect applied directly to PreviewView above

            // Horizon Lock 360° bracket & live level readout
            if (isHorizonActive) {
                HorizonLockOverlay(levelDegProvider = { liveErrorDeg.floatValue })
            }

            // Tap-to-focus / Long-press Subject Lock reticle with padlock icon!
            if (subjectLocked || focusPoint != null) {
                val ringColor = if (subjectLocked) GlassActiveGreen else GlassAccentYellow
                Canvas(Modifier.fillMaxSize()) {
                    val pt = if (subjectLocked) {
                        Offset(trackNormX.floatValue * size.width, trackNormY.floatValue * size.height)
                    } else {
                        focusPoint ?: Offset.Zero
                    }
                    val radius = (if (subjectLocked) 40.dp else 28.dp).toPx()
                    drawCircle(
                        color = ringColor,
                        radius = radius,
                        center = pt,
                        style = Stroke(width = (if (subjectLocked) 2.8.dp else 2.dp).toPx())
                    )
                    if (subjectLocked) {
                        // Draw crisp vector padlock badge directly on top of the lock circle
                        val badgeCenter = Offset(pt.x, pt.y - radius)
                        drawCircle(color = Color(0xCC0A1F12), radius = 12.dp.toPx(), center = badgeCenter)
                        drawCircle(color = ringColor, radius = 12.dp.toPx(), center = badgeCenter, style = Stroke(width = 1.6.dp.toPx()))
                        // Padlock body
                        val bodyW = 10.dp.toPx()
                        val bodyH = 7.5.dp.toPx()
                        drawRoundRect(
                            color = ringColor,
                            topLeft = Offset(badgeCenter.x - bodyW / 2f, badgeCenter.y - 1.dp.toPx()),
                            size = ComposeSize(bodyW, bodyH),
                            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                        )
                        // Padlock shackle arc
                        drawArc(
                            color = ringColor,
                            startAngle = 180f,
                            sweepAngle = 180f,
                            useCenter = false,
                            topLeft = Offset(badgeCenter.x - 3.3.dp.toPx(), badgeCenter.y - 6.dp.toPx()),
                            size = ComposeSize(6.6.dp.toPx(), 7.dp.toPx()),
                            style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
                        )
                        drawCircle(color = ringColor.copy(alpha = 0.85f), radius = 3.5.dp.toPx(), center = pt)
                    }
                }
            }

            // Floating Liquid Glass bottom controls inside viewfinder
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                AnimatedVisibility(
                    visible = proOn,
                    enter = fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) +
                        slideInVertically(spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)) { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 }
                ) {
                    ProPanel(pro) { p -> pro = p }
                }

                AnimatedVisibility(
                    visible = filtersOn,
                    enter = fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) +
                        slideInVertically(spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)) { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 }
                ) {
                    LiquidGlassFilterBox(
                        selected = settings.filter,
                        onSelect = { settings = settings.copy(filter = it) }
                    )
                }

                ZoomMeterControl(
                    zoom = zoom,
                    expanded = showZoomMeter,
                    onToggleExpand = { showZoomMeter = !showZoomMeter },
                    onZoomChange = { updateZoom(it) }
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // ── Sliding Liquid Glass Mode Bar ──
        LiquidGlassModeBar(
            modes = Mode.values().toList(),
            selected = settings.mode,
            onSelect = { settings = settings.copy(mode = it) },
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp)
        )

        Spacer(Modifier.height(10.dp))

        // ── Shutter Deck ──
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp, start = 6.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(54.dp)
                    .liquidGlass(shape = RoundedCornerShape(14.dp), tintAlpha = 0.45f, highlightAlpha = 0.35f)
                    .clickable {
                        val uri = latest
                        if (uri == null || !openPhoto(activity, uri)) status = "No photo to open yet"
                    },
                contentAlignment = Alignment.Center
            ) {
                thumb?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Last photo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp))
                    )
                }
            }

            Spacer(Modifier.weight(1f))

            // Spring-animated shutter button
            Box(
                Modifier
                    .size(76.dp)
                    .graphicsLayer {
                        scaleX = shutterScale
                        scaleY = shutterScale
                    }
                    .border(3.5.dp, Color.White, CircleShape)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(shutterCorner))
                    .background(if (recording) Color(0xFFFF3B30) else if (busy) Color.Gray else Color.White)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        if (countdown > 0) Unit
                        else if (timerSec == 0 || recording || busy) onShutter()
                        else timerScope.launch {
                            countdown = timerSec
                            while (countdown > 0) { delay(1000L); countdown-- }
                            onShutter()
                        }
                    }
            )

            Spacer(Modifier.weight(1f))

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                GlassPill(
                    text = "AI Ask",
                    selected = showAiAsk || NanoBananaAi.isAutoEnhanceEnabled(activity),
                    modifier = Modifier.height(36.dp)
                ) { showAiAsk = true }
                GlassPill(
                    text = "PRO",
                    selected = proOn,
                    modifier = Modifier.size(width = 52.dp, height = 36.dp)
                ) { proOn = !proOn }
            }
        }
    }

    if (showSettings) {
        SettingsPanel(
            s = settings, onChange = { settings = it },
            grid = gridOn, onGrid = { gridOn = it },
            timerSec = timerSec, onTimer = { timerSec = it },
            selfTrain = selfTrainOn, onSelfTrain = { selfTrainOn = engine.toggleSelfTrain { msg -> status = msg } },
            onDismiss = { showSettings = false }
        )
    }

    if (showAiAsk) {
        AiAskDialog(
            hasLatestPhoto = latest != null,
            busy = busy,
            onDismiss = { showAiAsk = false },
            onApplyEdit = { prompt ->
                val uri = latest
                if (uri == null) {
                    status = "No photo to edit yet"
                    showAiAsk = false
                } else {
                    busy = true
                    status = "AI Ask editing…"
                    showAiAsk = false
                    engine.applyAiAskEdit(
                        uri = uri,
                        prompt = prompt,
                        onSaved = { mediaSavedCount++ },
                        onDone = { msg ->
                            busy = false
                            status = msg
                        }
                    )
                }
            }
        )
    }
}

@Composable
private fun ZoomMeterControl(
    zoom: Float,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onZoomChange: (Float) -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .liquidGlassCard(radius = 18.dp)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val lensNote = when {
                    zoom <= 0.72f -> "ULTRA WIDE"
                    zoom in 1.9f..2.1f -> "LOSSLESS"
                    zoom >= 4.5f -> "DIGITAL"
                    else -> "MAIN"
                }
                Text(
                    "%.1f×  ·  %s".format(zoom, lensNote),
                    color = GlassAccentYellow,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Slider(
                    value = zoom,
                    onValueChange = onZoomChange,
                    valueRange = CameraEngine.MIN_UI_ZOOM..CameraEngine.MAX_UI_ZOOM,
                    colors = SliderDefaults.colors(
                        thumbColor = GlassAccentYellow,
                        activeTrackColor = GlassAccentYellow,
                        inactiveTrackColor = Color.White.copy(alpha = 0.22f)
                    ),
                    modifier = Modifier.fillMaxWidth().height(26.dp)
                )
            }
        }

        // Sliding Liquid Glass Zoom Pill Bar (0.6, 1, 2, 5, 10)
        val activeIdx = ZOOM_PRESETS.indices.minByOrNull { abs(ZOOM_PRESETS[it] - zoom) } ?: 1
        val itemSize = 36.dp
        val spacing = 2.dp
        val indicatorOffset by animateDpAsState(
            targetValue = (itemSize + spacing) * activeIdx,
            animationSpec = spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow),
            label = "zoomIndicator"
        )

        Row(
            modifier = Modifier
                .liquidGlass(shape = CircleShape, tintAlpha = 0.48f, highlightAlpha = 0.38f, elevation = 8.dp)
                .padding(horizontal = 5.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box {
                // Smooth sliding glass lens highlight circle
                Box(
                    modifier = Modifier
                        .offset(x = indicatorOffset)
                        .size(itemSize)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f))
                        .border(0.7.dp, Color.White.copy(alpha = 0.42f), CircleShape)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(spacing)) {
                    ZOOM_PRESETS.forEachIndexed { idx, preset ->
                        val isSelected = idx == activeIdx
                        val label = when {
                            preset < 1f -> "0.6"
                            preset == 2f -> if (isSelected) "2×" else "2"
                            isSelected -> "%.0f×".format(preset)
                            else -> "%.0f".format(preset)
                        }
                        Box(
                            modifier = Modifier
                                .size(itemSize)
                                .clip(CircleShape)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    if (isSelected) onToggleExpand() else onZoomChange(preset)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                label,
                                color = if (isSelected) GlassAccentYellow else Color.White.copy(alpha = 0.88f),
                                fontSize = if (isSelected) 12.sp else 11.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }
            Text(
                if (expanded) "−" else "⋯",
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 14.sp,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onToggleExpand
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun HorizonLockOverlay(levelDegProvider: () -> Float) {
    val deg = levelDegProvider()
    val isLevel = abs(deg) < 1.5f
    val color = if (isLevel) GlassActiveGreen else GlassAccentYellow
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().padding(26.dp)) {
            val w = size.width
            val h = size.height
            val arm = 24.dp.toPx()
            val stroke = 2.5.dp.toPx()

            drawLine(color, Offset(0f, 0f), Offset(arm, 0f), stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(0f, 0f), Offset(0f, arm), stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(w - arm, 0f), Offset(w, 0f), stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(w, 0f), Offset(w, arm), stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(0f, h), Offset(arm, h), stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(0f, h - arm), Offset(0f, h), stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(w - arm, h), Offset(w, h), stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(w, h - arm), Offset(w, h), stroke, cap = StrokeCap.Round)

            val cy = h / 2f
            val tickW = 28.dp.toPx()
            drawLine(color.copy(alpha = 0.7f), Offset(w / 2f - tickW - 22.dp.toPx(), cy), Offset(w / 2f - 22.dp.toPx(), cy), 1.5.dp.toPx())
            drawLine(color.copy(alpha = 0.7f), Offset(w / 2f + 22.dp.toPx(), cy), Offset(w / 2f + tickW + 22.dp.toPx(), cy), 1.5.dp.toPx())
        }

        Text(
            text = "LOCK %.1f°".format(abs(deg)),
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 12.dp)
                .liquidGlass(shape = CircleShape, tintAlpha = 0.55f, highlightAlpha = 0.4f, elevation = 6.dp)
                .padding(horizontal = 11.dp, vertical = 4.dp)
        )
    }
}

private fun loadThumb(activity: ComponentActivity, uri: Uri): Bitmap? = try {
    activity.contentResolver.loadThumbnail(uri, Size(192, 192), null)
} catch (e: Exception) {
    null
}
