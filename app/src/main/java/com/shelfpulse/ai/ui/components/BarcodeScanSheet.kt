package com.shelfpulse.ai.ui.components

import android.Manifest
import android.content.pm.PackageManager

import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.shelfpulse.ai.R
import com.shelfpulse.ai.data.barcode.BarcodeScannerHelper
import com.shelfpulse.ai.data.remote.OpenFoodFactsClient
import com.shelfpulse.ai.data.remote.ProductLookupResult
import com.shelfpulse.ai.domain.model.InventoryNumberInput
import com.shelfpulse.ai.ui.theme.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

private class BarcodeCameraViewLease {
    var token: BarcodeCameraLease.Token? = null
}

@Composable
fun BarcodeScanSheet(
    initialBarcode: String? = null,
    initialProductName: String? = null,
    initialExpectedStock: Int? = null,
    initialUnitPrice: Double? = null,
    onDismiss: () -> Unit,
    onConfirm: (barcode: String, productName: String, brand: String, expectedStock: Int, unitPrice: Double) -> Unit,
    modifier: Modifier = Modifier,
    cameraAllowed: Boolean = true
) {
    BarcodeScanSheetContent(
        initialBarcode = initialBarcode, initialProductName = initialProductName,
        initialExpectedStock = initialExpectedStock, initialUnitPrice = initialUnitPrice,
        onDismiss = onDismiss, onConfirm = onConfirm, modifier = modifier,
        cameraAllowed = cameraAllowed, lookupProduct = OpenFoodFactsClient::lookupProduct
    )
}

/** Single explicit lookup dependency; production wrapper always uses Open Food Facts. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BarcodeScanSheetContent(
    initialBarcode: String? = null,
    initialProductName: String? = null,
    initialExpectedStock: Int? = null,
    initialUnitPrice: Double? = null,
    onDismiss: () -> Unit,
    onConfirm: (barcode: String, productName: String, brand: String, expectedStock: Int, unitPrice: Double) -> Unit,
    modifier: Modifier = Modifier,
    cameraAllowed: Boolean = true,
    lookupProduct: suspend (String) -> Result<ProductLookupResult>
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()

    var lookupDraft by remember { mutableStateOf(BarcodeLookupDraft(initialBarcode ?: "", initialProductName ?: "")) }
    val barcode = lookupDraft.barcode
    val productName = lookupDraft.productName
    val brand = lookupDraft.brand
    var expectedStockStr by remember { mutableStateOf(initialExpectedStock?.toString() ?: "") }
    var unitPriceStr by remember { mutableStateOf(initialUnitPrice?.let(InventoryNumberInput::editablePrice) ?: "") }
    val expectedStock = remember(expectedStockStr) { InventoryNumberInput.parseStock(expectedStockStr) }
    val unitPrice = remember(unitPriceStr) { InventoryNumberInput.parsePrice(unitPriceStr) }

    var isLiveCameraActive by remember { mutableStateOf(false) }
    val latestCameraAllowed by rememberUpdatedState(cameraAllowed)
    fun cameraPermitted(): Boolean = latestCameraAllowed &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    val cameraLease = remember(lifecycleOwner) { BarcodeCameraLease() }
    val latestCameraLease by rememberUpdatedState(cameraLease)
    fun stopCamera() {
        isLiveCameraActive = false
        cameraLease.retireCurrent()
    }
    fun cameraAdmitted(): Boolean = isLiveCameraActive && cameraPermitted() &&
        lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    fun dismissSheet() {
        stopCamera()
        onDismiss()
    }
    LaunchedEffect(cameraAllowed) {
        if (!cameraAllowed) stopCamera()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) stopCamera()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            stopCamera()
        }
    }
    val isLookingUp = lookupDraft.pending != null
    var lookupJob by remember { mutableStateOf<Job?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    // All form transitions happen on Main. An edit invalidates the old
    // ticket before cancellation; an already-returning HTTP request cannot
    // overwrite the new SKU or clear a newer request's progress indicator.
    fun editLookupDraft(next: BarcodeLookupDraft) {
        val previous = lookupDraft
        if (next == previous) return
        lookupDraft = next
        if (previous.pending != null && next.pending == null) {
            lookupJob?.cancel()
            lookupJob = null
        }
        statusMessage = null
        isError = false
    }

    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose {
            latestCameraLease.retireCurrent()
            lookupJob?.cancel()
            cameraExecutor.shutdown()
        }
    }

    ModalBottomSheet(
        onDismissRequest = ::dismissSheet,
        containerColor = Slate900,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Slate600) },
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Reserve a complete touch target before measuring the wrapping title/subtitle.
            // Row start/end follow the current layout direction in both languages.
            val scannerToggleDescription = stringResource(R.string.btn_toggle_camera)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.sheet_barcode_title),
                        color = Slate100,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.sheet_barcode_subtitle),
                        color = Slate400,
                        fontSize = 12.sp
                    )
                }

                // Camera Scan Toggle Button
                IconButton(
                    onClick = {
                        if (isLiveCameraActive) stopCamera()
                        else if (cameraPermitted() && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                            isLiveCameraActive = true
                        }
                    },
                    enabled = cameraAllowed,
                    modifier = Modifier.size(48.dp).semantics {
                        contentDescription = scannerToggleDescription
                    },
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = if (isLiveCameraActive) Emerald500 else Slate800,
                        contentColor = if (isLiveCameraActive) Slate900 else Emerald400
                    )
                ) {
                    Icon(
                        imageVector = if (isLiveCameraActive) Icons.Default.Close else Icons.Default.QrCodeScanner,
                        contentDescription = null // The button owns the localized accessibility label.
                    )
                }
            }

            // Live CameraX Mini Scanner
            if (isLiveCameraActive && cameraAllowed) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .border(1.5.dp, Emerald500, RoundedCornerShape(16.dp))
                ) {
                    key(lifecycleOwner) {
                        // The holder is scoped to this specific AndroidView, not the sheet.
                        // An old view's release can never detach a newer generation.
                        val viewLease = remember { BarcodeCameraViewLease() }
                        DisposableEffect(viewLease) {
                            onDispose { viewLease.token?.let(cameraLease::retire) }
                        }
                        AndroidView(
                            factory = { ctx ->
                                val previewView = PreviewView(ctx).apply {
                                    scaleType = PreviewView.ScaleType.FILL_CENTER
                                }
                                if (cameraAdmitted()) {
                                    val token = cameraLease.begin()
                                    viewLease.token = token
                                    val cameraProviderFuture = runCatching { ProcessCameraProvider.getInstance(ctx) }
                                        .onFailure {
                                            cameraLease.retire(token)
                                            isLiveCameraActive = false
                                            android.util.Log.e("BarcodeScanSheet", "Camera provider error", it)
                                        }.getOrNull()
                                    cameraProviderFuture?.let { future ->
                                        future.addListener({
                                            if (!cameraLease.isCurrent(token)) return@addListener
                                            if (!cameraAdmitted()) {
                                                stopCamera()
                                                return@addListener
                                            }
                                            try {
                                                val cameraProvider = future.get()
                                                val preview = Preview.Builder().build()
                                                val imageAnalysis = ImageAnalysis.Builder()
                                                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                                    .build()

                                                val admitted = cameraLease.admit(
                                                    token,
                                                    permitted = cameraAdmitted(),
                                                    detach = {
                                                        // Never unbind the parent Snap/Live or another owner's use cases.
                                                        runCatching { imageAnalysis.clearAnalyzer() }
                                                            .onFailure { android.util.Log.w("BarcodeScanSheet", "Analyzer retirement failed", it) }
                                                        runCatching { preview.setSurfaceProvider(null) }
                                                            .onFailure { android.util.Log.w("BarcodeScanSheet", "Surface retirement failed", it) }
                                                        runCatching { cameraProvider.unbind(preview, imageAnalysis) }
                                                            .onFailure { android.util.Log.w("BarcodeScanSheet", "Camera retirement failed", it) }
                                                    },
                                                    bind = {
                                                        preview.setSurfaceProvider(previewView.surfaceProvider)
                                                        imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                                                            try {
                                                                if (token.active) {
                                                                    val detected = BarcodeScannerHelper.scanImage(imageProxy)
                                                                    if (!detected.isNullOrBlank() && token.active) {
                                                                        coroutineScope.launch {
                                                                            // Recheck on Main after the asynchronous analysis.
                                                                            // Only the current, permitted scanner can mutate the draft.
                                                                            if (!cameraLease.isCurrent(token)) return@launch
                                                                            if (!cameraAdmitted()) {
                                                                                stopCamera()
                                                                                return@launch
                                                                            }
                                                                            cameraLease.consume(token, permitted = cameraAdmitted()) {
                                                                                isLiveCameraActive = false
                                                                                editLookupDraft(lookupDraft.editBarcode(detected))
                                                                                statusMessage = context.getString(R.string.msg_barcode_detected, detected)
                                                                                isError = false
                                                                            }
                                                                        }
                                                                    }
                                                                }
                                                            } finally {
                                                                imageProxy.close()
                                                            }
                                                        }
                                                        cameraProvider.bindToLifecycle(
                                                            lifecycleOwner,
                                                            CameraSelector.DEFAULT_BACK_CAMERA,
                                                            preview,
                                                            imageAnalysis
                                                        )
                                                    }
                                                )
                                                if (!admitted && !cameraAdmitted()) isLiveCameraActive = false
                                            } catch (e: Exception) {
                                                // The admit guard already retires a failed binding.
                                                // At this point only this Main callback can have failed.
                                                cameraLease.retire(token)
                                                isLiveCameraActive = false
                                                android.util.Log.e("BarcodeScanSheet", "Camera bind error", e)
                                            }
                                        }, ContextCompat.getMainExecutor(ctx))
                                    }
                                }
                                previewView
                            },
                            modifier = Modifier.fillMaxSize(),
                            onReset = null,
                            onRelease = { viewLease.token?.let(cameraLease::retire) }
                        )
                    }

                    // Target scanning reticle
                    Surface(
                        color = Emerald500.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(8.dp),
                        border = androidx.compose.foundation.BorderStroke(2.dp, Emerald400),
                        modifier = Modifier
                            .size(width = 220.dp, height = 100.dp)
                            .align(Alignment.Center)
                    ) {}
                }
            }

            // Barcode Input + Open Food Facts Lookup Button
            OutlinedTextField(
                value = barcode,
                onValueChange = { editLookupDraft(lookupDraft.editBarcode(it)) },
                label = { Text(stringResource(R.string.lbl_barcode_sku)) },
                placeholder = { Text("e.g., 5449000000996") },
                trailingIcon = {
                    IconButton(
                        onClick = {
                            val started = lookupDraft.beginLookup()
                            if (started != null) {
                                val ticket = checkNotNull(started.pending)
                                lookupDraft = started
                                statusMessage = context.getString(R.string.msg_lookup_in_progress)
                                isError = false
                                lookupJob = coroutineScope.launch {
                                    val result = lookupProduct(ticket.barcode)
                                    ensureActive()
                                    val product = result.getOrNull()?.takeIf { it.barcode.trim() == ticket.barcode }
                                    val settled = lookupDraft.finishLookup(ticket, product) ?: return@launch
                                    lookupDraft = settled
                                    lookupJob = null
                                    if (product != null) {
                                        statusMessage = context.getString(R.string.msg_product_found, product.productName)
                                        isError = false
                                    } else {
                                        val message = when (classifyBarcodeLookupFailure(result)) {
                                            BarcodeLookupFailure.NOT_FOUND -> R.string.msg_product_not_found
                                            BarcodeLookupFailure.INVALID_RESPONSE -> R.string.msg_lookup_invalid_response
                                            BarcodeLookupFailure.UNAVAILABLE -> R.string.msg_lookup_unavailable
                                            BarcodeLookupFailure.INVALID_BARCODE -> R.string.msg_lookup_invalid_barcode
                                            BarcodeLookupFailure.BUSY -> R.string.msg_lookup_busy
                                        }
                                        statusMessage = context.getString(message)
                                        isError = true
                                    }
                                }
                            }
                        },
                        enabled = barcode.isNotBlank() && !isLookingUp
                    ) {
                        if (isLookingUp) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Emerald400)
                        } else {
                            Icon(
                                imageVector = Icons.Default.CloudDownload,
                                contentDescription = stringResource(R.string.btn_lookup_online),
                                tint = Emerald400
                            )
                        }
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Emerald500,
                    unfocusedBorderColor = Slate700,
                    focusedTextColor = Slate100,
                    unfocusedTextColor = Slate100
                ),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // Status message
            if (statusMessage != null) {
                Text(
                    text = statusMessage!!,
                    color = if (isError) Rose500 else Emerald400,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            // Product Name & Brand
            OutlinedTextField(
                value = productName,
                onValueChange = { editLookupDraft(lookupDraft.editName(it)) },
                label = { Text(stringResource(R.string.lbl_product_name)) },
                placeholder = { Text("e.g., Coca-Cola 330ml Can") },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Emerald500,
                    unfocusedBorderColor = Slate700,
                    focusedTextColor = Slate100,
                    unfocusedTextColor = Slate100
                ),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = brand,
                onValueChange = { editLookupDraft(lookupDraft.editBrand(it)) },
                label = { Text(stringResource(R.string.lbl_product_brand)) },
                placeholder = { Text("e.g., The Coca-Cola Company") },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Emerald500,
                    unfocusedBorderColor = Slate700,
                    focusedTextColor = Slate100,
                    unfocusedTextColor = Slate100
                ),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // Keep enough width for localized labels and validation at large text sizes.
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = expectedStockStr,
                    onValueChange = { expectedStockStr = it },
                    label = { Text(stringResource(R.string.lbl_expected_stock)) },
                    placeholder = { Text(stringResource(R.string.hint_expected_stock_number)) },
                    isError = expectedStock == null,
                    supportingText = if (expectedStock == null) {
                        { Text(stringResource(R.string.error_expected_stock_number)) }
                    } else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Emerald500,
                        unfocusedBorderColor = Slate700,
                        focusedTextColor = Slate100,
                        unfocusedTextColor = Slate100
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = unitPriceStr,
                    onValueChange = { unitPriceStr = it },
                    label = { Text(stringResource(R.string.lbl_unit_price)) },
                    placeholder = { Text(stringResource(R.string.hint_unit_price_number)) },
                    isError = unitPrice == null,
                    supportingText = if (unitPrice == null) {
                        { Text(stringResource(R.string.error_unit_price_number)) }
                    } else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Emerald500,
                        unfocusedBorderColor = Slate700,
                        focusedTextColor = Slate100,
                        unfocusedTextColor = Slate100
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // Bottom Actions
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = ::dismissSheet,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Slate300),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = stringResource(R.string.btn_cancel))
                }

                Button(
                    onClick = {
                        // Recheck the current form rather than a captured
                        // composition; never save while a lookup is unresolved.
                        val current = lookupDraft
                        if (current.pending == null && (current.barcode.isNotBlank() || current.productName.isNotBlank()) &&
                            expectedStock != null && unitPrice != null) {
                            stopCamera()
                            onConfirm(current.barcode.trim(), current.productName.trim(), current.brand.trim(), expectedStock, unitPrice)
                        }
                    },
                    enabled = !isLookingUp && (barcode.isNotBlank() || productName.isNotBlank()) &&
                        expectedStock != null && unitPrice != null,
                    colors = ButtonDefaults.buttonColors(containerColor = Emerald500),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = stringResource(R.string.btn_link_sku_confirm),
                        color = Slate900,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}
