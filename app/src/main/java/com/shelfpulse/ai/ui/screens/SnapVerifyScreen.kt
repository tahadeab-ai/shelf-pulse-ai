package com.shelfpulse.ai.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.shelfpulse.ai.R
import com.shelfpulse.ai.domain.model.ManualMarkerMode
import com.shelfpulse.ai.domain.model.ManualMarkerTap
import com.shelfpulse.ai.domain.model.routeManualMarkerTap
import com.shelfpulse.ai.domain.model.resolveManualMarkerReview
import com.shelfpulse.ai.domain.model.matchesManualMarkerEditSnapshot
import com.shelfpulse.ai.data.sync.SyncAuditWorker
import com.shelfpulse.ai.data.sync.SyncPreferences
import com.shelfpulse.ai.ui.components.BarcodeScanSheet
import com.shelfpulse.ai.ui.components.CompactDepthStepper
import com.shelfpulse.ai.ui.components.ImageImportHelper
import com.shelfpulse.ai.ui.components.InteractiveBoundingBoxCanvas
import com.shelfpulse.ai.ui.components.LanguageSwitcherTopBarButton
import com.shelfpulse.ai.ui.components.ManualMarkerControlsDialog
import com.shelfpulse.ai.ui.theme.*
import com.shelfpulse.ai.ui.viewmodel.PhotoScanStatus
import com.shelfpulse.ai.ui.viewmodel.ScanMode
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private data class BoundSnapCamera(
    val capture: ImageCapture,
    val control: CameraControl,
    val hasFlash: Boolean
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SnapVerifyScreen(
    viewModel: SnapVerifyViewModel,
    photoPicker: SnapPhotoPicker,
    modifier: Modifier = Modifier,
    allowNewScan: Boolean = true,
    cameraAllowed: Boolean = true,
    onRequestCamera: (() -> Unit)? = null
) {
    val palette = currentAdaptivePalette()
    val context = LocalContext.current
    val appContext = context.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsState()
    val manualOnly = viewModel.manualOnly
    val savingDrafts by viewModel.savingDrafts.collectAsState()
    val isSavingDraft = uiState.generation in savingDrafts

    var showSaveDialog by remember(uiState.generation) { mutableStateOf(false) }
    val manualMarkerMode = uiState.manualMarkerMode
    // A token is renewed on each dialog edit; stale callbacks cannot replay an action.
    var markerDialogTicket by remember(uiState.generation) { mutableStateOf<Any?>(null) }
    val renderedMarkerDialogTicket = markerDialogTicket
    // Freeze the exact rendered owner, not a delegated state getter that may advance before recomposition.
    val renderedManualGeneration = uiState.generation
    val renderedManualDetections = if (manualOnly) uiState.visibleDetections else emptyList()
    val renderedManualBitmap = if (manualOnly) uiState.capturedBitmap?.takeUnless { it.isRecycled } else null
    val renderedManualWidth = renderedManualBitmap?.width ?: 0
    val renderedManualHeight = renderedManualBitmap?.height ?: 0
    var showBarcodeSheet by remember { mutableStateOf(false) }
    // Freeze the generation rendered by this dialog. Its fields are owned
    // by the ViewModel draft, not a screen-local remember that outlives photos.
    val renderedMetadataGeneration = uiState.generation

    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val cameraLifetime = remember { CameraScreenLifetime() }
    // Permission changes retire stale asynchronous camera callbacks without
    // retiring the screen lifetime or its independent system Photo Picker.
    val cameraAdmission = remember(cameraAllowed, allowNewScan) { Any() }
    val latestCameraAdmission by rememberUpdatedState(cameraAdmission)
    val latestCameraAllowed by rememberUpdatedState(cameraAllowed)
    val latestAllowNewScan by rememberUpdatedState(allowNewScan)
    fun cameraPermitted(): Boolean = latestCameraAllowed &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var imageCapture: ImageCapture? by remember { mutableStateOf(null) }
    var cameraControl: CameraControl? by remember { mutableStateOf(null) }
    var hasFlashUnit by remember { mutableStateOf(false) }
    // Provider/binding failure and individual photo failure are different states.
    var cameraError by remember { mutableStateOf(false) }
    val captureAttempts = remember { SnapCaptureAttempt() }
    var capturePending by remember { mutableStateOf(false) }
    var captureError by remember { mutableStateOf(false) }
    // Gallery owns a separate one-shot request; it does not require CAMERA.
    val importScope = rememberCoroutineScope()
    val importAttempts = remember { SnapCaptureAttempt() }
    // The Activity owns the physical picker even while this screen is absent.
    val vmPickerId by viewModel.pickerOutstanding.collectAsState()
    val pickerOutstanding = photoPicker.hasLaunch || vmPickerId != null
    fun pickerBusy(): Boolean = photoPicker.busy()
    var importJob by remember { mutableStateOf<Job?>(null) }
    var importPending by remember { mutableStateOf(false) }
    fun saveBlocked(ignoreMarkerDialog: Boolean = false): Boolean = pickerBusy() || importPending ||
        importAttempts.hasPending || (!ignoreMarkerDialog && markerDialogTicket != null)
    // Stale onClick/pointer callbacks must not edit a replaced or committing draft.
    fun canEditManualMarkers(expectedDialogTicket: Any? = null): Boolean {
        val current = viewModel.uiState.value
        return manualOnly && cameraLifetime.active && latestAllowNewScan && !showSaveDialog &&
            (expectedDialogTicket == null || (!showBarcodeSheet &&
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))) &&
            !saveBlocked(ignoreMarkerDialog = expectedDialogTicket != null) && current.generation !in viewModel.savingDrafts.value &&
            current.isManualReview && current.canCommitReview &&
            renderedManualBitmap != null && current.capturedBitmap === renderedManualBitmap &&
            !renderedManualBitmap.isRecycled && renderedManualWidth > 0 && renderedManualHeight > 0 &&
            renderedManualBitmap.width == renderedManualWidth && renderedManualBitmap.height == renderedManualHeight &&
            matchesManualMarkerEditSnapshot(renderedManualGeneration, current.generation,
                renderedManualDetections, current.visibleDetections, expectedDialogTicket, markerDialogTicket,
                manualMarkerMode, current.manualMarkerMode)
    }
    val manualMarkerDialogAvailable = manualOnly && allowNewScan && uiState.isManualReview &&
        uiState.canCommitReview && !isSavingDraft && !pickerOutstanding && !importPending &&
        !showSaveDialog && !showBarcodeSheet && renderedManualBitmap != null &&
        !renderedManualBitmap.isRecycled && renderedManualWidth > 0 && renderedManualHeight > 0
    LaunchedEffect(renderedMarkerDialogTicket, manualMarkerDialogAvailable) {
        if (!manualMarkerDialogAvailable && markerDialogTicket === renderedMarkerDialogTicket) markerDialogTicket = null
    }
    var importErrorGeneration by remember { mutableStateOf<Long?>(null) }
    val pickerRetryNotice = photoPicker.retryNoticeGeneration == uiState.generation
    val importError = importErrorGeneration == uiState.generation

    fun retireImport() {
        importAttempts.retireCurrent()
        importJob?.cancel()
        importJob = null
        importPending = false
        importErrorGeneration = null
        photoPicker.clearRetryNotice()
    }

    fun finishCapture(token: SnapCaptureAttempt.Token, bitmap: Bitmap?) {
        // All terminal results, including callback errors, are serialized on Main.
        if (!cameraLifetime.active) {
            bitmap?.recycle()
            return
        }
        val accepted = captureAttempts.finish(token) {
            if (bitmap == null) {
                captureError = true
                android.util.Log.w("SnapVerify", "Photo capture unavailable")
                true
            } else {
                viewModel.processCapturedBitmap(bitmap, token.ticket)
            }
        }
        capturePending = captureAttempts.hasPending
        if (bitmap != null && !accepted) bitmap.recycle()
    }

    fun retireCapture() {
        captureAttempts.retireCurrent()
        capturePending = false
        captureError = false
    }

    fun receivePhoto(uri: Uri, epoch: Long?) {
        if (cameraLifetime.active && latestAllowNewScan && photoPicker.isDeliveryEligible() && !showSaveDialog) {
            if (epoch == null || epoch != viewModel.captureTicket()) {
                android.widget.Toast.makeText(context, R.string.picker_selection_expired, android.widget.Toast.LENGTH_SHORT).show()
            } else {
                // Capture exact draft ownership after the existing one-shot
                // picker authorization. Edits while a replacement is loading
                // must not be silently replaced by the later photo.
                retireCapture()
                val expected = viewModel.uiState.value
                fun stillEligible(): Boolean =
                    cameraLifetime.active && latestAllowNewScan && photoPicker.isDeliveryEligible() &&
                        !showSaveDialog && !pickerBusy() &&
                        viewModel.captureTicket() == epoch &&
                        viewModel.uiState.value.generation == expected.generation &&
                        viewModel.uiState.value == expected
                val token = importAttempts.begin(epoch, ::stillEligible)
                importPending = importAttempts.hasPending
                if (token != null) {
                    importErrorGeneration = null
                    importJob = importScope.launch {
                        try {
                            snapPhotoImportWorker.decode(
                                load = { ImageImportHelper.loadCappedBitmap(appContext, uri, maxDimension = 2048) },
                                deliver = { bitmap ->
                                    if (!cameraLifetime.active) false else {
                                        val accepted = importAttempts.finish(token) {
                                            completePhotoImport(
                                                photo = bitmap,
                                                isCurrent = ::stillEligible,
                                                accept = { viewModel.processImportedBitmap(it, token.ticket) },
                                                isAlreadyOwned = { viewModel.uiState.value.capturedBitmap === it },
                                                onFailure = { importErrorGeneration = expected.generation }
                                            )
                                        }
                                        importPending = importAttempts.hasPending
                                        accepted
                                    }
                                },
                                isAlreadyOwned = { bitmap -> viewModel.uiState.value.capturedBitmap === bitmap },
                                recycle = Bitmap::recycle
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // An ordinary worker/dispatch failure can report
                            // only for the exact still-current, unconsumed token.
                            importAttempts.finish(token) {
                                importErrorGeneration = expected.generation
                                false
                            }
                        } finally {
                            // Prompt cancellation may suppress delivery. Retire
                            // only this token; never clear another request.
                            if (cameraLifetime.active) {
                                importAttempts.finish(token) { false }
                                importPending = importAttempts.hasPending
                                if (!importPending) importJob = null
                            }
                        }
                    }
                }
            }
        }
    }
    val currentPhotoReceiver by rememberUpdatedState<(Uri, Long?) -> Unit>(::receivePhoto)
    DisposableEffect(photoPicker) {
        val unbind = photoPicker.bind { uri, epoch -> currentPhotoReceiver(uri, epoch) }
        onDispose { unbind() }
    }

    fun launchPhotoPicker() {
        if (!latestAllowNewScan || !cameraLifetime.active || showSaveDialog || saveBlocked() ||
            !photoPicker.isDeliveryEligible()) return
        // Explicit Gallery selection supersedes a pending camera request.
        photoPicker.launch(
            beforeLaunch = {
                retireCapture()
                importErrorGeneration = null
            },
            onLaunchFailure = { importErrorGeneration = viewModel.uiState.value.generation }
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            captureAttempts.retireCurrent()
            importAttempts.retireCurrent()
            importJob?.cancel()
            // The Activity owns and consumes the outstanding picker result.
            cameraLifetime.close()
            cameraExecutor.shutdown()
        }
    }

    LaunchedEffect(uiState.capturedBitmap != null, cameraAllowed, allowNewScan) {
        if (uiState.capturedBitmap != null || !cameraAllowed || !allowNewScan) {
            retireCapture()
            cameraLifetime.clearBinding()
            imageCapture = null
            cameraControl = null
            hasFlashUnit = false
        }
    }

    LaunchedEffect(uiState.generation, cameraAdmission, imageCapture) {
        if (captureAttempts.retireIneligible()) capturePending = captureAttempts.hasPending
    }

    LaunchedEffect(uiState, allowNewScan) {
        if (importAttempts.retireIneligible()) {
            importJob?.cancel()
            importJob = null
            importPending = false
        }
        if (!allowNewScan) importErrorGeneration = null
        if (photoPicker.retryNoticeGeneration != null &&
            photoPicker.retryNoticeGeneration != uiState.generation) photoPicker.clearRetryNotice()
    }

    // Synchronize flash mode & torch assist
    LaunchedEffect(uiState.flashMode) {
        imageCapture?.flashMode = when (uiState.flashMode) {
            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_AUTO
            ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
    }

    LaunchedEffect(uiState.isTorchOn) {
        cameraControl?.enableTorch(uiState.isTorchOn)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(if (uiState.capturedBitmap == null) Slate900 else Color(palette.page.background))
    ) {
        if (uiState.capturedBitmap == null && allowNewScan && manualOnly && !cameraAllowed) {
            // No camera provider or shutter is constructed on this path.
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(stringResource(R.string.manual_photo_title), color = Slate100, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.manual_camera_optional), color = Slate300)
                Spacer(Modifier.height(20.dp))
                Button(onClick = { launchPhotoPicker() }, enabled = !importPending && !pickerOutstanding) {
                    Text(stringResource(R.string.btn_import_photo))
                }
                if (pickerOutstanding || importPending || pickerRetryNotice || importError) {
                    Text(
                        stringResource(when {
                            pickerOutstanding -> R.string.snap_picker_pending
                            importPending -> R.string.snap_import_pending
                            pickerRetryNotice -> R.string.snap_picker_reselect
                            else -> R.string.snap_import_failed
                        }),
                        color = Slate100,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }
                if (onRequestCamera != null) {
                    TextButton(onClick = onRequestCamera) {
                        Text(stringResource(R.string.manual_enable_camera))
                    }
                }
            }
        } else if (uiState.capturedBitmap == null && allowNewScan) {
            // Live Camera Preview for Capture (fixed camera-space controls)
            LegacyShelfPulseContent {
            Box(modifier = Modifier.fillMaxSize()) {
                AndroidView(
                    factory = { ctx ->
                        val previewView = PreviewView(ctx).apply {
                            scaleType = PreviewView.ScaleType.FIT_CENTER
                        }
                        fun permitted(): Boolean = latestAllowNewScan &&
                            viewModel.uiState.value.capturedBitmap == null &&
                            latestCameraAdmission === cameraAdmission && cameraPermitted()
                        if (cameraLifetime.active && permitted()) {
                            // Retire only this screen's old use cases. The new
                            // request owns a pending token before provider setup.
                            var detach: (() -> Unit)? = null
                            val token = cameraLifetime.beginBinding { detach?.invoke() }
                            if (token != null) {
                                retireCapture()
                                imageCapture = null
                                cameraControl = null
                                hasFlashUnit = false
                                cameraError = false
                                val unavailable = {
                                    imageCapture = null
                                    cameraControl = null
                                    hasFlashUnit = false
                                    cameraError = true
                                    android.util.Log.w("SnapVerify", "Camera preview unavailable")
                                    Unit
                                }
                                try {
                                    val future = ProcessCameraProvider.getInstance(ctx)
                                    future.addListener({
                                        cameraLifetime.completeBinding(
                                            token = token,
                                            permitted = ::permitted,
                                            bind = {
                                                val provider = future.get()
                                                val preview = Preview.Builder().build().also {
                                                    it.setSurfaceProvider(previewView.surfaceProvider)
                                                }
                                                val capture = ImageCapture.Builder()
                                                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                                                    .setFlashMode(
                                                        when (viewModel.uiState.value.flashMode) {
                                                            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_AUTO
                                                            ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_ON
                                                            else -> ImageCapture.FLASH_MODE_OFF
                                                        }
                                                    )
                                                    .build()
                                                if (!cameraLifetime.admitBinding(token, ::permitted)) {
                                                    null
                                                } else {
                                                    // Record exactly the use cases we own before binding.
                                                    // Never unbind another screen's active camera.
                                                    detach = {
                                                        try {
                                                            provider.unbind(preview, capture)
                                                        } catch (_: Exception) {
                                                            android.util.Log.w("SnapVerify", "Owned camera detach failed")
                                                        }
                                                    }
                                                    val camera = provider.bindToLifecycle(
                                                        lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA,
                                                        preview, capture
                                                    )
                                                    BoundSnapCamera(capture, camera.cameraControl, camera.cameraInfo.hasFlashUnit())
                                                }
                                            },
                                            publish = { bound ->
                                                imageCapture = bound.capture
                                                cameraControl = bound.control
                                                hasFlashUnit = bound.hasFlash
                                                cameraError = false
                                            },
                                            onUnavailable = unavailable
                                        )
                                    }, ContextCompat.getMainExecutor(ctx))
                                } catch (failure: Exception) {
                                    if (failure is InterruptedException) Thread.currentThread().interrupt()
                                    cameraLifetime.failBinding(token, ::permitted, unavailable)
                                }
                            }
                        }
                        previewView
                    },
                    modifier = Modifier.fillMaxSize()
                )

                if (pickerOutstanding || importPending || pickerRetryNotice || importError || cameraError || captureError) {
                    Text(
                        stringResource(when {
                            pickerOutstanding -> R.string.snap_picker_pending
                            importPending -> R.string.snap_import_pending
                            pickerRetryNotice -> R.string.snap_picker_reselect
                            importError -> R.string.snap_import_failed
                            cameraError -> R.string.snap_camera_unavailable_import
                            else -> R.string.snap_capture_failed_import
                        }), color = Slate100,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp)
                            .background(Slate900.copy(alpha = 0.9f), RoundedCornerShape(8.dp)).padding(16.dp)
                    )
                }

                // Top Controls: Flash Toggle + Mode Selector
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .align(Alignment.TopCenter),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (hasFlashUnit) {
                        IconButton(
                            onClick = { viewModel.cycleFlashMode() },
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(Slate900.copy(alpha = 0.8f))
                                .border(1.5.dp, if (uiState.flashMode != ImageCapture.FLASH_MODE_OFF) Amber500 else Slate600, CircleShape)
                        ) {
                            val (icon, desc) = when (uiState.flashMode) {
                                ImageCapture.FLASH_MODE_AUTO -> Pair(Icons.Default.FlashAuto, stringResource(R.string.flash_auto))
                                ImageCapture.FLASH_MODE_ON -> Pair(Icons.Default.FlashOn, stringResource(R.string.flash_on))
                                else -> Pair(Icons.Default.FlashOff, stringResource(R.string.flash_off))
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = desc,
                                tint = if (uiState.flashMode != ImageCapture.FLASH_MODE_OFF) Amber400 else Slate300,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.size(44.dp))
                    }

                    if (manualOnly) Text(stringResource(R.string.manual_photo_title), color = Slate100,
                        modifier = Modifier.background(Slate900.copy(alpha = 0.9f), RoundedCornerShape(8.dp)).padding(6.dp))
                    else SegmentedModeToggle(
                        currentMode = uiState.scanMode,
                        onModeSelected = { if (allowNewScan) viewModel.setScanMode(it) },
                        enabled = allowNewScan
                    )

                    Spacer(modifier = Modifier.size(44.dp))
                }

                // Bottom Shutter & Import Action Bar
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = 36.dp, start = 24.dp, end = 24.dp),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Import Photo from Gallery Button
                        IconButton(
                            onClick = {
                                launchPhotoPicker()
                            },
                            enabled = !importPending && !pickerOutstanding,
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(Slate900.copy(alpha = 0.8f))
                                .border(2.dp, Slate600, CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AddPhotoAlternate,
                                contentDescription = stringResource(R.string.btn_import_photo),
                                tint = if (importPending || pickerOutstanding) Slate400 else Emerald400,
                                modifier = Modifier.size(28.dp)
                            )
                        }

                        // Camera Shutter Button. The live permission is read
                        // only when composing ready controls, never polled.
                        val captureReady = imageCapture != null && !cameraError && !capturePending &&
                            !importPending && !pickerOutstanding && cameraAllowed && allowNewScan && cameraPermitted()
                        IconButton(
                            enabled = captureReady,
                            onClick = {
                                if (!cameraPermitted() || !latestAllowNewScan || importPending || pickerBusy()) return@IconButton
                                val capture = imageCapture ?: return@IconButton
                                val epoch = viewModel.captureTicket() ?: return@IconButton
                                val generation = viewModel.uiState.value.generation
                                val token = captureAttempts.begin(epoch) {
                                    cameraLifetime.active && imageCapture === capture && latestAllowNewScan &&
                                        !importPending && !pickerBusy() && latestCameraAdmission === cameraAdmission && cameraPermitted() &&
                                        viewModel.uiState.value.capturedBitmap == null &&
                                        viewModel.uiState.value.generation == generation &&
                                        viewModel.captureTicket() == epoch
                                }
                                capturePending = captureAttempts.hasPending
                                if (token == null) return@IconButton
                                captureError = false
                                val mainExecutor = ContextCompat.getMainExecutor(context)
                                submitSnapCapture(submit = {
                                    capture.takePicture(
                                        cameraExecutor,
                                        object : ImageCapture.OnImageCapturedCallback() {
                                            override fun onCaptureSuccess(imageProxy: ImageProxy) {
                                                val finalBitmap = decodeSnapCapture(
                                                    read = {
                                                        val plane = imageProxy.planes[0].buffer
                                                        val bytes = ByteArray(plane.remaining())
                                                        plane.get(bytes)
                                                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                                    },
                                                    transform = { rawBitmap ->
                                                        val rotation = imageProxy.imageInfo.rotationDegrees
                                                        if (rotation == 0) rawBitmap else {
                                                            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                                                            Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
                                                        }
                                                    },
                                                    close = imageProxy::close,
                                                    recycle = Bitmap::recycle
                                                )
                                                try {
                                                    mainExecutor.execute { finishCapture(token, finalBitmap) }
                                                } catch (_: java.util.concurrent.RejectedExecutionException) {
                                                    finalBitmap?.recycle()
                                                }
                                            }

                                            override fun onError(exception: ImageCaptureException) {
                                                try {
                                                    mainExecutor.execute { finishCapture(token, null) }
                                                } catch (_: java.util.concurrent.RejectedExecutionException) {
                                                    // No main-thread terminal effect is possible after executor shutdown.
                                                }
                                            }
                                        }
                                    )
                                }, failed = { finishCapture(token, null) })
                            },
                            modifier = Modifier
                                .size(80.dp)
                                .clip(CircleShape)
                                .background(Slate900.copy(alpha = 0.7f))
                                .border(4.dp, if (captureReady) Emerald500 else Slate600, CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Camera,
                                contentDescription = stringResource(R.string.btn_capture),
                                tint = if (captureReady) Emerald400 else Slate400,
                                modifier = Modifier.size(40.dp)
                            )
                        }

                        // Spacer to keep Shutter centered
                        Spacer(modifier = Modifier.size(56.dp))
                    }
                }
            }
            }
        } else {
            // Captured Freeze Frame: Clean 3-Zone Column Layout
            val bitmap = uiState.capturedBitmap ?: return@Box

            BoxWithConstraints(Modifier.fillMaxSize()) {
            // Keep the normal three-zone layout; only a manual review in a short
            // window or with enlarged text needs an independently scrollable page.
            // A finite image height avoids both a collapsed canvas and weights
            // measured against infinite scroll constraints.
            val expandedManualReview = manualOnly &&
                (maxHeight < 540.dp || LocalDensity.current.fontScale >= 1.5f)
            val manualReviewViewportHeight = (maxHeight * 0.5f).coerceIn(120.dp, 280.dp)
            val manualReviewScroll = rememberScrollState()
            Column(modifier = if (expandedManualReview) Modifier.fillMaxSize()
                .verticalScroll(manualReviewScroll).testTag("manual_review_scroll")
                else Modifier.fillMaxSize()) {
                // ZONE A: DEDICATED RESULT CONTROLS (not drawn over the image)
                Surface(
                    color = Color(palette.page.background),
                    border = androidx.compose.foundation.BorderStroke(0.5.dp, Color(palette.controlOutline)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Expanded manual review has a finite-width, stacked header layout.
                        // A first unweighted title in a narrow Row can starve the language
                        // control when font scale grows. Keep both fully measurable.
                        if (expandedManualReview) {
                            Text(
                                stringResource(R.string.manual_photo_title),
                                modifier = Modifier.fillMaxWidth(),
                                color = Color(palette.page.foreground),
                                fontWeight = FontWeight.Bold
                            )
                            LanguageSwitcherTopBarButton(
                                modifier = Modifier.align(Alignment.Start)
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                useAdaptivePalette = true
                            )
                        } else {
                            // Row 1: Mode Toggle & Language Switcher
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (manualOnly) Text(stringResource(R.string.manual_photo_title),
                                    color = Color(palette.page.foreground), fontWeight = FontWeight.Bold)
                                else SegmentedModeToggle(
                                    currentMode = uiState.scanMode,
                                    onModeSelected = { if (allowNewScan) viewModel.setScanMode(it) },
                                    enabled = allowNewScan,
                                    adaptive = true
                                )

                                LanguageSwitcherTopBarButton(useAdaptivePalette = true)
                            }
                        }

                        if (manualOnly) {
                            Text(stringResource(R.string.manual_photo_instructions),
                                color = Color(palette.page.foreground), fontSize = 12.sp)
                            val markerControlsEnabled = manualMarkerDialogAvailable && markerDialogTicket == null
                            Row(
                                modifier = Modifier.fillMaxWidth().selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                for (mode in ManualMarkerMode.entries) {
                                    val selected = mode == manualMarkerMode
                                    Surface(
                                        color = Color(if (selected) palette.primaryAction.background else palette.surface.background),
                                        contentColor = Color(if (!markerControlsEnabled) palette.mutedText
                                            else if (selected) palette.primaryAction.foreground else palette.surface.foreground),
                                        shape = RoundedCornerShape(12.dp),
                                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline)),
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                            .selectable(
                                                selected = selected,
                                                enabled = markerControlsEnabled,
                                                role = Role.RadioButton,
                                                onClick = { if (canEditManualMarkers()) {
                                                    viewModel.setManualMarkerMode(renderedManualGeneration, manualMarkerMode, mode)
                                                } }
                                            )
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
                                        ) {
                                            if (selected) Icon(Icons.Default.Check, contentDescription = null,
                                                modifier = Modifier.size(16.dp))
                                            Text(stringResource(if (mode == ManualMarkerMode.ADD)
                                                R.string.manual_marker_add else R.string.manual_marker_review),
                                                fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                            val help: @Composable (Modifier) -> Unit = { helpModifier ->
                                Text(stringResource(if (manualMarkerMode == ManualMarkerMode.ADD)
                                    R.string.manual_marker_add_help else R.string.manual_marker_review_help),
                                    modifier = helpModifier,
                                    color = Color(palette.page.foreground), fontSize = 12.sp)
                            }
                            val controls: @Composable (Modifier) -> Unit = { controlModifier ->
                                TextButton(
                                    onClick = { if (canEditManualMarkers()) markerDialogTicket = Any() },
                                    enabled = markerControlsEnabled,
                                    modifier = controlModifier.heightIn(min = 48.dp)
                                ) { Text(stringResource(R.string.manual_marker_controls)) }
                            }
                            if (expandedManualReview) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    help(Modifier.fillMaxWidth())
                                    controls(Modifier.fillMaxWidth())
                                }
                            } else Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                help(Modifier.weight(1f))
                                controls(Modifier)
                            }
                        }

                        // Row 2: Shelf Depth Multiplier Stepper & Live Units Badge
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CompactDepthStepper(
                                depth = uiState.depthMultiplier,
                                onDepthChange = { viewModel.setDepthMultiplier(it) },
                                useAdaptivePalette = true
                            )

                            // A failed or unfinished scan has no count.
                            if (uiState.canSaveResult) Surface(
                                color = Color(palette.success.container),
                                shape = RoundedCornerShape(14.dp),
                                border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(palette.success.foreground))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (uiState.depthMultiplier > 1) {
                                        Text(
                                            text = "${uiState.frontFacings}×${uiState.depthMultiplier} = ${uiState.totalCountWithDepth}",
                                            color = Color(palette.success.foreground),
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = stringResource(R.string.txt_units),
                                            color = Color(palette.success.foreground),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    } else {
                                        Text(
                                            text = "${uiState.visibleCount}",
                                            color = Color(palette.success.foreground),
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = stringResource(if (manualOnly) R.string.manual_products_marked else R.string.txt_products_detected),
                                            color = Color(palette.success.foreground),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }

                        if (uiState.scanStatus == PhotoScanStatus.FAILED) {
                            Text(
                                text = stringResource(R.string.photo_scan_failed),
                                color = Color(palette.danger.foreground),
                                modifier = Modifier.fillMaxWidth().background(Color(palette.danger.container), RoundedCornerShape(8.dp)).padding(4.dp)
                            )
                        }

                        if (uiState.showLowConfidenceReviewHint) {
                            Text(
                                text = stringResource(R.string.photo_low_confidence_review),
                                color = Color(palette.warning.foreground),
                                fontSize = 12.sp,
                                modifier = Modifier.fillMaxWidth().background(Color(palette.warning.container), RoundedCornerShape(8.dp)).padding(4.dp)
                            )
                        }

                        // Row 2: [Labels] Compact Toggle & Confidence Threshold Live Slider
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Compact Labels Toggle Pill
                            Surface(
                                color = Color(if (uiState.showLabels) palette.primaryAction.background else palette.surface.background),
                                shape = RoundedCornerShape(12.dp),
                                border = androidx.compose.foundation.BorderStroke(
                                    1.dp,
                                    Color(palette.controlOutline)
                                ),
                                modifier = Modifier.clickable { viewModel.toggleLabels() }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = if (uiState.showLabels) Icons.Default.Label else Icons.Default.LabelOff,
                                        contentDescription = null,
                                        tint = Color(if (uiState.showLabels) palette.primaryAction.foreground else palette.mutedText),
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = if (uiState.showLabels) {
                                            stringResource(R.string.btn_labels)
                                        } else {
                                            stringResource(R.string.btn_labels_off)
                                        },
                                        color = Color(if (uiState.showLabels) palette.primaryAction.foreground else palette.surface.foreground),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }

                            // Only an actual inference has a confidence threshold.
                            if (!manualOnly) Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.lbl_confidence_filter,
                                        (uiState.liveConfFilter * 100).toInt()
                                    ),
                                    color = Color(palette.mutedText),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Slider(
                                    value = uiState.liveConfFilter,
                                    onValueChange = { viewModel.setLiveConfFilter(it) },
                                    valueRange = 0.25f..0.75f,
                                    steps = 9,
                                    modifier = Modifier.width(130.dp),
                                    colors = SliderDefaults.colors(
                                        thumbColor = Color(palette.primaryAction.background),
                                        activeTrackColor = Color(palette.primaryAction.background),
                                        inactiveTrackColor = Color(palette.controlOutline)
                                    )
                                )
                            }
                        }

                        // Row 3: Barcode / SKU Link Chip & Variance / Value
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (uiState.linkedProductName != null || uiState.linkedBarcode != null) {
                                Surface(
                                    color = Color(palette.surface.background),
                                    shape = RoundedCornerShape(12.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline)),
                                    modifier = Modifier.clickable { showBarcodeSheet = true }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.QrCode,
                                            contentDescription = null,
                                            tint = Color(palette.success.foreground),
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = uiState.linkedProductName ?: uiState.linkedBarcode.orEmpty(),
                                            color = Color(palette.surface.foreground),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        uiState.variance?.let { v ->
                                            val vStatus = when {
                                                v > 0 -> palette.success
                                                v < 0 -> palette.danger
                                                else -> ThemeStatusColors(palette.mutedText, palette.raisedSurface.background)
                                            }
                                            val vText = when {
                                                v > 0 -> "+$v"
                                                v < 0 -> "$v"
                                                else -> "±0"
                                            }
                                            Surface(
                                                color = Color(vStatus.container),
                                                shape = RoundedCornerShape(4.dp)
                                            ) {
                                                Text(
                                                    text = vText,
                                                    color = Color(vStatus.foreground),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                        uiState.totalFinancialValue?.let { fVal ->
                                            Text(
                                                text = "$${"%.2f".format(fVal)}",
                                                color = Color(palette.warning.foreground),
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }

                                IconButton(
                                    onClick = { viewModel.clearLinkedSku() },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = null,
                                        tint = Color(palette.mutedText),
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            } else {
                                Surface(
                                    color = Color(palette.surface.background),
                                    shape = RoundedCornerShape(12.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline)),
                                    modifier = Modifier.clickable { showBarcodeSheet = true }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.QrCodeScanner,
                                            contentDescription = null,
                                            tint = Color(palette.success.foreground),
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.btn_link_barcode_sku),
                                            color = Color(palette.success.foreground),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // ZONE B: CENTRAL ZOOMABLE IMAGE + OVERLAY VIEWPORT
                var scale by remember { mutableFloatStateOf(1f) }
                var offsetX by remember { mutableFloatStateOf(0f) }
                var offsetY by remember { mutableFloatStateOf(0f) }

                LegacyShelfPulseContent {
                val imageGestures = if (expandedManualReview) {
                    // The compact/large-text review lives inside verticalScroll.
                    // Keep a one-finger drag available to that parent at 1x, while
                    // permitting pinch-to-zoom and image panning when enlarged.
                    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
                    fun applyTransform(zoom: Float, panX: Float, panY: Float, viewport: IntSize) {
                        if (viewport.width <= 0 || viewport.height <= 0) return
                        scale = (scale * zoom).coerceIn(1f, 4f)
                        if (scale > 1f) {
                            val maxOffsetX = (viewport.width * (scale - 1f)) / 2f
                            val maxOffsetY = (viewport.height * (scale - 1f)) / 2f
                            offsetX = (offsetX + panX).coerceIn(-maxOffsetX, maxOffsetX)
                            offsetY = (offsetY + panY).coerceIn(-maxOffsetY, maxOffsetY)
                        } else {
                            offsetX = 0f
                            offsetY = 0f
                        }
                    }
                    val transformState = rememberTransformableState { zoom, pan, _ ->
                        applyTransform(zoom, pan.x, pan.y, viewportSize)
                    }
                    Modifier
                        .onSizeChanged { actual ->
                            viewportSize = actual
                            // Keep the existing bounds valid after a viewport resize.
                            applyTransform(1f, 0f, 0f, actual)
                        }
                        .transformable(
                            state = transformState,
                            canPan = { scale > 1f && viewportSize.width > 0 && viewportSize.height > 0 }
                        )
                } else {
                    Modifier.pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 4f)
                            if (scale > 1f) {
                                val maxOffsetX = (size.width * (scale - 1f)) / 2f
                                val maxOffsetY = (size.height * (scale - 1f)) / 2f
                                offsetX = (offsetX + pan.x).coerceIn(-maxOffsetX, maxOffsetX)
                                offsetY = (offsetY + pan.y).coerceIn(-maxOffsetY, maxOffsetY)
                            } else {
                                offsetX = 0f
                                offsetY = 0f
                            }
                        }
                    }
                }
                Box(
                    modifier = (if (expandedManualReview) Modifier.height(manualReviewViewportHeight)
                        else Modifier.weight(1f))
                        .background(Slate900)
                        .fillMaxWidth()
                        .clipToBounds()
                        .then(imageGestures)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offsetX
                                translationY = offsetY
                            }
                    ) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )

                        InteractiveBoundingBoxCanvas(
                            detections = uiState.visibleDetections,
                            frameWidth = bitmap.width,
                            frameHeight = bitmap.height,
                            isInteractive = !manualOnly || (allowNewScan && uiState.isManualReview &&
                                uiState.canCommitReview && !isSavingDraft && !pickerOutstanding &&
                                !importPending && !showSaveDialog && markerDialogTicket == null),
                            showLabels = uiState.showLabels,
                            selectedBoxIndex = uiState.selectedBoxIndex,
                            onTapBox = { index ->
                                if (!manualOnly || (manualMarkerMode == ManualMarkerMode.REVIEW && canEditManualMarkers())) {
                                    viewModel.toggleBoxExclusion(index)
                                }
                            },
                            onTapEmptyArea = { x, y ->
                                if (!manualOnly || (manualMarkerMode == ManualMarkerMode.ADD && canEditManualMarkers())) {
                                    viewModel.addManualMarker(x, y)
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                            manualMarkerMode = if (manualOnly) manualMarkerMode else null,
                            manualDraftIdentity = if (manualOnly) renderedManualGeneration else null,
                            onManualDuplicateTap = {
                                if (manualMarkerMode == ManualMarkerMode.ADD && canEditManualMarkers()) {
                                    android.widget.Toast.makeText(context, R.string.manual_marker_duplicate,
                                        android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                    }

                    // Preserve the existing overlay for the normal review layout.
                    if (!expandedManualReview && scale > 1.05f) {
                        Surface(
                            color = Slate900.copy(alpha = 0.85f),
                            shape = RoundedCornerShape(16.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Slate700),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(12.dp)
                                .clickable {
                                    scale = 1f
                                    offsetX = 0f
                                    offsetY = 0f
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ZoomOutMap,
                                    contentDescription = null,
                                    tint = Emerald400,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = stringResource(R.string.btn_reset_zoom),
                                    color = Slate200,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                }

                // Reserve an adjacent reset control in the scrollable layout without
                // obscuring the evidence image or changing its position when zooming.
                if (expandedManualReview) {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = {
                                scale = 1f
                                offsetX = 0f
                                offsetY = 0f
                            },
                            enabled = scale > 1f,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ZoomOutMap,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.btn_reset_zoom))
                        }
                    }
                }

                if (uiState.committedEarlierSnapshot || uiState.saveFailed || uiState.saveOutcomeUncertain) {
                    Text(
                        text = stringResource(when {
                            uiState.saveOutcomeUncertain -> R.string.manual_save_uncertain
                            uiState.saveFailed -> R.string.review_save_failed
                            else -> R.string.review_previous_snapshot_warning
                        }),
                        color = Color(if (uiState.saveFailed) palette.danger.foreground else palette.warning.foreground),
                        modifier = Modifier.fillMaxWidth()
                            .background(Color(if (uiState.saveFailed) palette.danger.container else palette.warning.container))
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        fontSize = 12.sp
                    )
                }

                if (pickerOutstanding || importPending || pickerRetryNotice || importError) {
                    Text(
                        stringResource(when {
                            pickerOutstanding -> R.string.snap_picker_pending
                            importPending -> R.string.snap_import_pending
                            pickerRetryNotice -> R.string.snap_picker_reselect
                            else -> R.string.snap_import_failed
                        }),
                        color = Color(if (importError) palette.warning.foreground else palette.page.foreground),
                        modifier = Modifier.fillMaxWidth()
                            .background(Color(if (importError) palette.warning.container else palette.page.background))
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        fontSize = 12.sp
                    )
                }

                // ZONE C: BOTTOM DEDICATED ACTION BAR
                Surface(
                    color = Color(palette.page.background),
                    border = androidx.compose.foundation.BorderStroke(0.5.dp, Color(palette.controlOutline)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Retake
                        OutlinedButton(
                            onClick = { if (allowNewScan) {
                                retireImport()
                                viewModel.reset()
                            } },
                            enabled = allowNewScan,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(palette.page.foreground),
                                disabledContentColor = Color(palette.mutedText)),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(text = stringResource(R.string.btn_retake), fontSize = 12.sp)
                        }

                        // Import Photo
                        OutlinedButton(
                            onClick = { launchPhotoPicker() },
                            enabled = allowNewScan && !importPending && !pickerOutstanding,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(palette.primaryAction.background),
                                disabledContentColor = Color(palette.mutedText)),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color(palette.controlOutline)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(text = stringResource(R.string.btn_import_photo), fontSize = 12.sp)
                        }

                        // Save Session
                        Button(
                            onClick = { if (!saveBlocked()) showSaveDialog = true },
                            enabled = uiState.canCommitReview && !isSavingDraft && !importPending && !pickerOutstanding,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(palette.primaryAction.background),
                                contentColor = Color(palette.primaryAction.foreground),
                                disabledContainerColor = Color(palette.raisedSurface.background),
                                disabledContentColor = Color(palette.mutedText)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(when {
                                    uiState.committedEarlierSnapshot -> R.string.review_previous_snapshot_saved
                                    uiState.lastSavedSessionId != null -> R.string.review_already_saved
                                    else -> R.string.btn_save_session
                                }),
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
            }
        }

        // Processing Overlay uses fixed image-space scrim.
        if (uiState.isProcessing) {
            LegacyShelfPulseContent {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Slate900.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = Emerald500)
            }
            }
        }

        if (manualOnly && renderedMarkerDialogTicket != null && manualMarkerDialogAvailable) {
            val renderedMode = manualMarkerMode
            ManualMarkerControlsDialog(
                mode = renderedMode,
                detections = renderedManualDetections,
                enabled = manualMarkerDialogAvailable,
                onDismiss = {
                    if (markerDialogTicket === renderedMarkerDialogTicket) markerDialogTicket = null
                },
                onAdd = { x, y ->
                    if (renderedMode != ManualMarkerMode.ADD ||
                        !canEditManualMarkers(renderedMarkerDialogTicket)) ManualMarkerTap.Ignore
                    else when (val action = routeManualMarkerTap(renderedMode, renderedManualDetections, x, y,
                        renderedManualWidth, renderedManualHeight)) {
                        ManualMarkerTap.Add -> {
                            markerDialogTicket = Any()
                            viewModel.addManualMarker(x, y)
                            action
                        }
                        ManualMarkerTap.AlreadyMarked -> action
                        else -> ManualMarkerTap.Ignore
                    }
                },
                onReview = { markerId, expectedExcluded ->
                    if (renderedMode != ManualMarkerMode.REVIEW ||
                        !canEditManualMarkers(renderedMarkerDialogTicket)) false
                    else {
                        val index = resolveManualMarkerReview(renderedManualDetections, markerId, expectedExcluded)
                        if (index == null) false else {
                            markerDialogTicket = Any()
                            viewModel.toggleBoxExclusion(index)
                            true
                        }
                    }
                }
            )
        }

        // Save Session and Barcode dialogs retain their legacy Material3 theme.
        LegacyShelfPulseContent {
        if (showSaveDialog && uiState.canSaveResult) {
            AlertDialog(
                onDismissRequest = { showSaveDialog = false },
                containerColor = Slate800,
                title = {
                    Text(
                        text = stringResource(if (manualOnly) R.string.manual_confirm_title else R.string.dialog_session_title),
                        color = Slate100,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (manualOnly) Text(stringResource(R.string.manual_confirm_body), color = Slate100)
                        if (uiState.linkedProductName != null || uiState.linkedBarcode != null) {
                            Surface(
                                color = Slate900,
                                shape = RoundedCornerShape(8.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, Emerald500.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = stringResource(R.string.lbl_sku_linked, uiState.linkedProductName ?: uiState.linkedBarcode.orEmpty()),
                                        color = Emerald400,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    uiState.variance?.let { v ->
                                        val vText = when {
                                            v > 0 -> stringResource(R.string.lbl_variance_surplus, v)
                                            v < 0 -> stringResource(R.string.lbl_variance_shortage, v)
                                            else -> stringResource(R.string.lbl_variance_match)
                                        }
                                        Text(text = vText, color = if (v >= 0) Emerald400 else Rose500, fontSize = 11.sp)
                                    }
                                    uiState.totalFinancialValue?.let { v ->
                                        Text(text = "Total Value: $${"%.2f".format(v)}", color = Amber400, fontSize = 11.sp)
                                    }
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = { showBarcodeSheet = true },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Emerald400)
                            ) {
                                Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(text = stringResource(R.string.btn_link_barcode_sku), fontSize = 12.sp)
                            }
                        }

                        // Shelf Depth Multiplier Stepper & Total Units Summary
                        Surface(
                            color = Slate900,
                            shape = RoundedCornerShape(10.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Slate700),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.lbl_shelf_depth),
                                        color = Slate300,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    CompactDepthStepper(
                                        depth = uiState.depthMultiplier,
                                        onDepthChange = { viewModel.setDepthMultiplier(it) }
                                    )
                                }
                                val summaryText = if (uiState.depthMultiplier > 1) {
                                    stringResource(
                                        R.string.calc_summary,
                                        uiState.frontFacings,
                                        uiState.depthMultiplier,
                                        uiState.totalCountWithDepth
                                    )
                                } else {
                                    stringResource(R.string.txt_total_units_simple, uiState.frontFacings)
                                }
                                Text(
                                    text = summaryText,
                                    color = Emerald400,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        OutlinedTextField(
                            value = uiState.reviewShelfLocation,
                            onValueChange = { viewModel.setReviewShelfLocation(renderedMetadataGeneration, it) },
                            label = { Text(stringResource(R.string.lbl_shelf_aisle)) },
                            placeholder = { Text(stringResource(R.string.hint_shelf_aisle)) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Emerald500,
                                unfocusedBorderColor = Slate600,
                                focusedTextColor = Slate100,
                                unfocusedTextColor = Slate100
                            ),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = uiState.reviewOperatorNotes,
                            onValueChange = { viewModel.setReviewOperatorNotes(renderedMetadataGeneration, it) },
                            label = { Text(stringResource(R.string.lbl_notes)) },
                            placeholder = { Text(stringResource(R.string.hint_notes)) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Emerald500,
                                unfocusedBorderColor = Slate600,
                                focusedTextColor = Slate100,
                                unfocusedTextColor = Slate100
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (saveBlocked()) return@Button
                            val syncAdmission = if (manualOnly) null else SyncPreferences(context).captureAutoSave()
                            val initialStatus = syncAdmission?.status ?: "LOCAL_ONLY"

                            val accepted = viewModel.saveSession(
                                expectedGeneration = renderedMetadataGeneration,
                                initialSyncStatus = initialStatus,
                                syncConnectionId = syncAdmission?.connectionId,
                                syncRecipientLabel = syncAdmission?.recipientLabel,
                                context = appContext
                            ) {
                                if (initialStatus == "QUEUED") {
                                    SyncAuditWorker.enqueueOneTimeSync(appContext)
                                }

                            }
                            if (accepted) showSaveDialog = false
                        },
                        enabled = uiState.canCommitReview && !isSavingDraft && !importPending && !pickerOutstanding,
                        colors = ButtonDefaults.buttonColors(containerColor = Emerald500)
                    ) {
                        Text(text = stringResource(R.string.btn_save), color = Slate900)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showSaveDialog = false }) {
                        Text(text = stringResource(R.string.btn_cancel), color = Slate400)
                    }
                }
            )
        }

        // Barcode / SKU Scan & Lookup Sheet
        if (showBarcodeSheet) {
            BarcodeScanSheet(
                initialBarcode = uiState.linkedBarcode,
                initialProductName = uiState.linkedProductName,
                initialExpectedStock = uiState.linkedExpectedStock,
                initialUnitPrice = uiState.linkedUnitPrice,
                cameraAllowed = !manualOnly || cameraAllowed,
                onDismiss = { showBarcodeSheet = false },
                onConfirm = { barcode, productName, brand, stock, price ->
                    viewModel.linkSku(barcode, productName, brand, stock, price)
                    showBarcodeSheet = false
                }
            )
        }
        }
    }
}



@Composable
private fun SegmentedModeToggle(
    currentMode: ScanMode,
    onModeSelected: (ScanMode) -> Unit,
    enabled: Boolean = true,
    adaptive: Boolean = false
) {
    val palette = if (adaptive) currentAdaptivePalette() else null
    Surface(
        color = palette?.let { Color(it.surface.background) } ?: Slate900.copy(alpha = 0.9f),
        shape = RoundedCornerShape(16.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, palette?.let { Color(it.controlOutline) } ?: Slate700)
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Surface(
                color = if (currentMode == ScanMode.SINGLE_640) palette?.let { Color(it.primaryAction.background) } ?: Emerald500 else Color.Transparent,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.clickable(enabled = enabled) { onModeSelected(ScanMode.SINGLE_640) }
            ) {
                Text(
                    text = stringResource(R.string.mode_single_640),
                    color = if (currentMode == ScanMode.SINGLE_640) palette?.let { Color(it.primaryAction.foreground) } ?: Slate900 else palette?.let { Color(it.mutedText) } ?: Slate400,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                )
            }

            Surface(
                color = if (currentMode == ScanMode.SAHI_2X2) palette?.let { Color(it.primaryAction.background) } ?: Emerald500 else Color.Transparent,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.clickable(enabled = enabled) { onModeSelected(ScanMode.SAHI_2X2) }
            ) {
                Text(
                    text = stringResource(R.string.mode_sahi_2x2),
                    color = if (currentMode == ScanMode.SAHI_2X2) palette?.let { Color(it.primaryAction.foreground) } ?: Slate900 else palette?.let { Color(it.mutedText) } ?: Slate400,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                )
            }

            Surface(
                color = if (currentMode == ScanMode.SAHI_3X3) palette?.let { Color(it.primaryAction.background) } ?: Emerald500 else Color.Transparent,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.clickable(enabled = enabled) { onModeSelected(ScanMode.SAHI_3X3) }
            ) {
                Text(
                    text = stringResource(R.string.mode_sahi_3x3),
                    color = if (currentMode == ScanMode.SAHI_3X3) palette?.let { Color(it.primaryAction.foreground) } ?: Slate900 else palette?.let { Color(it.mutedText) } ?: Slate400,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                )
            }
        }
    }
}
