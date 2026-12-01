package com.dockeep.app.ui.capture

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dockeep.app.ui.LocalAppContainer
import com.dockeep.app.ui.components.launchExternal
import coil.compose.AsyncImage
import com.dockeep.app.data.storage.LocalFileStorage
import com.dockeep.app.util.IdCardImaging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class CaptureStep { FRONT, BACK, REVIEW }

/**
 * In-app camera for ID cards (NIC/CNIC and other ID-1 sized cards). Shows a card-shaped guide,
 * takes the front and then the back, crops each to the guide, and hands back one image with the
 * front above the back. The back can be skipped for single-sided cards.
 */
@Composable
fun IdCardCaptureScreen(
    storage: LocalFileStorage,
    onCancel: () -> Unit,
    onDone: (File) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by rememberSaveable { mutableStateOf(CaptureStep.FRONT) }
    var frontPath by rememberSaveable { mutableStateOf<String?>(null) }
    var backPath by rememberSaveable { mutableStateOf<String?>(null) }
    // When retaking one side from the review screen, go straight back to review afterwards.
    var retaking by rememberSaveable { mutableStateOf(false) }
    var combining by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionAsked by rememberSaveable { mutableStateOf(false) }
    val requestPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
        permissionAsked = true
    }
    LaunchedEffect(Unit) {
        if (!hasPermission && !permissionAsked) requestPermission.launch(Manifest.permission.CAMERA)
    }
    // Pick up a permission granted from system settings when the user comes back.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun discardAll() {
        frontPath?.let { runCatching { File(it).delete() } }
        backPath?.let { runCatching { File(it).delete() } }
    }

    fun cancel() {
        discardAll()
        onCancel()
    }

    BackHandler {
        when {
            step == CaptureStep.BACK && !retaking -> step = CaptureStep.FRONT
            retaking -> {
                retaking = false
                step = CaptureStep.REVIEW
            }
            else -> cancel()
        }
    }

    fun onSideCaptured(file: File) {
        when (step) {
            CaptureStep.FRONT -> {
                frontPath?.let { runCatching { File(it).delete() } }
                frontPath = file.absolutePath
                step = if (retaking) CaptureStep.REVIEW else CaptureStep.BACK
            }
            CaptureStep.BACK -> {
                backPath?.let { runCatching { File(it).delete() } }
                backPath = file.absolutePath
                step = CaptureStep.REVIEW
            }
            CaptureStep.REVIEW -> Unit
        }
        retaking = false
    }

    fun finish() {
        val front = frontPath?.let(::File) ?: return
        combining = true
        scope.launch {
            val dest = runCatching { storage.createEditFile() }.getOrNull()
            val ok = dest != null && withContext(Dispatchers.IO) {
                IdCardImaging.combine(front, backPath?.let(::File), dest)
            }
            combining = false
            if (ok && dest != null) {
                discardAll()
                onDone(dest)
            } else {
                dest?.delete()
                error = "Couldn’t save the photos. Free up some space and try again."
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        when {
            !hasPermission -> PermissionNeeded(
                asked = permissionAsked,
                onAllow = { requestPermission.launch(Manifest.permission.CAMERA) },
                onCancel = ::cancel
            )
            step == CaptureStep.REVIEW -> ReviewSides(
                front = frontPath?.let(::File),
                back = backPath?.let(::File),
                busy = combining,
                error = error,
                onRetakeFront = {
                    retaking = true
                    step = CaptureStep.FRONT
                },
                onRetakeBack = {
                    retaking = true
                    step = CaptureStep.BACK
                },
                onUse = ::finish,
                onCancel = ::cancel
            )
            else -> CardCamera(
                storage = storage,
                isFront = step == CaptureStep.FRONT,
                onCaptured = ::onSideCaptured,
                onSkipBack = {
                    backPath?.let { runCatching { File(it).delete() } }
                    backPath = null
                    retaking = false
                    step = CaptureStep.REVIEW
                },
                onClose = ::cancel
            )
        }
    }
}

@Composable
private fun CardCamera(
    storage: LocalFileStorage,
    isFront: Boolean,
    onCaptured: (File) -> Unit,
    onSkipBack: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val currentOnCaptured by rememberUpdatedState(onCaptured)
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torchOn by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    // Same 4:3 aspect for preview and photo, so the photo shows what the preview showed.
    val resolution = remember {
        ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
    }
    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(resolution)
            .build()
    }

    DisposableEffect(lifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        var disposed = false
        future.addListener({
            if (disposed) return@addListener
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                val preview = Preview.Builder()
                    .setResolutionSelector(resolution)
                    .build()
                preview.setSurfaceProvider(previewView.surfaceProvider)
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture
                )
            } catch (_: Exception) {
                message = "Couldn’t start the camera. Close other camera apps and try again."
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            runCatching { provider?.unbindAll() }
            camera = null
        }
    }

    fun capture() {
        if (busy || viewSize.width == 0) return
        val photo = runCatching { storage.createCaptureFile() }.getOrElse {
            message = "Not enough free space to take a photo."
            return
        }
        busy = true
        message = null
        imageCapture.targetRotation = previewView.display?.rotation ?: Surface.ROTATION_0
        val size = viewSize
        val frame = IdCardImaging.frameFor(size.width.toFloat(), size.height.toFloat())
        imageCapture.takePicture(
            ImageCapture.OutputFileOptions.Builder(photo).build(),
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    scope.launch {
                        val cropped = runCatching { storage.createEditFile() }.getOrNull()
                        val ok = cropped != null && withContext(Dispatchers.IO) {
                            IdCardImaging.cropToFrame(photo, size.width, size.height, frame, cropped)
                        }
                        photo.delete()
                        busy = false
                        if (ok && cropped != null) {
                            currentOnCaptured(cropped)
                        } else {
                            cropped?.delete()
                            message = "Couldn’t read that photo. Try again."
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    photo.delete()
                    busy = false
                    message = "Couldn’t take the photo. Hold steady and try again."
                }
            }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { viewSize = it }
    ) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        CardGuideOverlay(Modifier.fillMaxSize())

        val density = LocalDensity.current
        val frame = IdCardImaging.frameFor(viewSize.width.toFloat(), viewSize.height.toFloat())
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close camera", tint = Color.White)
                }
                Spacer(Modifier.weight(1f))
                if (camera?.cameraInfo?.hasFlashUnit() == true) {
                    IconButton(onClick = {
                        torchOn = !torchOn
                        camera?.cameraControl?.enableTorch(torchOn)
                    }) {
                        Icon(
                            if (torchOn) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                            contentDescription = if (torchOn) "Turn light off" else "Turn light on",
                            tint = Color.White
                        )
                    }
                }
            }
        }

        // Instructions just above the card guide.
        if (viewSize.height > 0) {
            val labelBottom = with(density) { frame.top.toDp() }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .height(labelBottom),
                verticalArrangement = Arrangement.Bottom,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                StepPill(if (isFront) "Step 1 of 2 · Front" else "Step 2 of 2 · Back")
                Spacer(Modifier.height(10.dp))
                Text(
                    text = if (isFront) "Place the front of the card inside the frame"
                    else "Turn the card over and place the back inside the frame",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(16.dp))
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            message?.let {
                Surface(
                    color = Color.Black.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                ) {
                    Text(it, color = Color.White, modifier = Modifier.padding(12.dp), textAlign = TextAlign.Center)
                }
            }
            Text(
                "Use good light and avoid glare",
                color = Color.White.copy(alpha = 0.8f),
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(16.dp))
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                ShutterButton(busy = busy, enabled = camera != null, onClick = ::capture)
                if (!isFront) {
                    TextButton(
                        onClick = onSkipBack,
                        enabled = !busy,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 16.dp)
                    ) {
                        Text("No back side", color = Color.White)
                    }
                }
            }
        }
    }
}

/** Dims everything outside an ID-1 shaped frame and draws the frame with corner marks. */
@Composable
private fun CardGuideOverlay(modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    Canvas(
        modifier = modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    ) {
        val frame = IdCardImaging.frameFor(size.width, size.height)
        val radius = with(density) { 14.dp.toPx() }
        val topLeft = Offset(frame.left, frame.top)
        val frameSize = Size(frame.width(), frame.height())
        drawRect(Color.Black.copy(alpha = 0.55f))
        drawRoundRect(
            color = Color.Transparent,
            topLeft = topLeft,
            size = frameSize,
            cornerRadius = CornerRadius(radius),
            blendMode = BlendMode.Clear
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.7f),
            topLeft = topLeft,
            size = frameSize,
            cornerRadius = CornerRadius(radius),
            style = Stroke(width = with(density) { 1.5.dp.toPx() })
        )
        // Bold corner marks make the frame easy to line up against the card's corners.
        val mark = with(density) { 28.dp.toPx() }
        val stroke = with(density) { 4.dp.toPx() }
        val corners = listOf(
            Offset(frame.left, frame.top) to Offset(1f, 1f),
            Offset(frame.right, frame.top) to Offset(-1f, 1f),
            Offset(frame.left, frame.bottom) to Offset(1f, -1f),
            Offset(frame.right, frame.bottom) to Offset(-1f, -1f)
        )
        corners.forEach { (corner, dir) ->
            val inset = Offset(dir.x * radius * 0.3f, dir.y * radius * 0.3f)
            val start = corner + inset
            drawLine(Color.White, start, start + Offset(dir.x * mark, 0f), stroke)
            drawLine(Color.White, start, start + Offset(0f, dir.y * mark), stroke)
        }
    }
}

@Composable
private fun StepPill(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.primary,
        shape = RoundedCornerShape(50)
    ) {
        Text(
            text,
            color = MaterialTheme.colorScheme.onPrimary,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun ShutterButton(busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val active = enabled && !busy
    Box(
        modifier = Modifier
            .size(76.dp)
            .border(4.dp, Color.White, CircleShape)
            .padding(8.dp)
            .clip(CircleShape)
            .background(if (active) Color.White else Color.White.copy(alpha = 0.5f))
            .clickable(enabled = active, onClick = onClick)
            .semantics { contentDescription = "Take photo" },
        contentAlignment = Alignment.Center
    ) {
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
        }
    }
}

@Composable
private fun ReviewSides(
    front: File?,
    back: File?,
    busy: Boolean,
    error: String?,
    onRetakeFront: () -> Unit,
    onRetakeBack: () -> Unit,
    onUse: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onCancel) {
                    Icon(Icons.Rounded.Close, contentDescription = "Discard photos")
                }
                Text("Check both sides", style = MaterialTheme.typography.titleLarge)
            }
            SidePreview("Front", front, "Retake front", onRetakeFront)
            SidePreview("Back", back, if (back == null) "Add back side" else "Retake back", onRetakeBack)
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Button(
                onClick = onUse,
                enabled = front != null && !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Text("Use these photos")
                }
            }
            Text(
                "Both sides are saved together as one image, front on top.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SidePreview(label: String, file: File?, actionLabel: String, onAction: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(IdCardImaging.CARD_RATIO)
        ) {
            if (file != null) {
                AsyncImage(
                    model = file,
                    contentDescription = "$label of card",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(16.dp))
                )
            } else {
                Box(contentAlignment = Alignment.Center) {
                    Text("No back side", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        OutlinedButton(onClick = onAction, enabled = true) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(actionLabel)
        }
    }
}

@Composable
private fun PermissionNeeded(asked: Boolean, onAllow: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val lock = LocalAppContainer.current.appLockController
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Camera access needed", style = MaterialTheme.typography.headlineSmall)
            Text(
                "DocKeep uses the camera to photograph your ID card inside a card-shaped guide. " +
                    "Photos stay on this phone.",
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(onClick = onAllow) { Text("Allow camera") }
            if (asked) {
                OutlinedButton(onClick = {
                    // Keep the app lock from kicking in while the user is in system settings.
                    lock.launchExternal(onError = {}) {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }) { Text("Open settings") }
            }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}
