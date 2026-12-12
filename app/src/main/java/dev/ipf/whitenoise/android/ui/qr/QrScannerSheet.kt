package dev.ipf.whitenoise.android.ui.qr

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.SensitiveQrKind
import dev.ipf.whitenoise.android.core.SensitiveQrUriGuard
import dev.ipf.whitenoise.android.ui.common.lifecycleOwner
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The QR scanner as a full-screen task with Close (docs/ui-patterns.md, bottom sheets): the camera takes over the
 * display and needs its own controls, so it is a full-screen dialog rather than a sheet. Close, Android Back and an
 * accepted scan all retire camera ingress and the torch before the exit motion starts, then return to the flow that
 * opened the scanner. Permission, lifecycle and torch owners stay in this composable, outside the dialog window, so
 * they keep observing the screen that launched the scan.
 */
@Suppress("FunctionNaming", "LongMethod") // One CameraX/lifecycle owner with declarative Compose content.
@Composable
internal fun QrScannerDialog(
    onDismiss: () -> Unit,
    onScan: (String) -> Unit,
    @StringRes permissionDetailRes: Int = R.string.camera_access_required,
    allowedSensitivePayloads: Set<SensitiveQrKind> = emptySet(),
    cameraContent: @Composable ((String) -> Unit, (String) -> Unit, (Camera?) -> Unit) -> Unit = { scan, error, bound ->
        CameraQrScanner(onScan = scan, onError = error, onCameraBound = bound)
    },
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = remember(context) { context.scannerActivity() }
    var permissionGranted by remember { mutableStateOf(context.scannerCameraPermission()) }
    var permissionFinished by rememberSaveable { mutableStateOf(permissionGranted) }
    var scannerError by remember { mutableStateOf<String?>(null) }
    var blockedSensitivePayload by remember { mutableStateOf<SensitiveQrKind?>(null) }
    var settingsOpenFailed by remember { mutableStateOf(false) }
    val torch = remember(context) { QrScannerTorch(ContextCompat.getMainExecutor(context)) }
    val currentScan by rememberUpdatedState(onScan)
    var active by remember { mutableStateOf(true) }

    // Revoke camera ingress and torch before the decorative exit begins.
    fun retire() {
        active = false
        torch.bind(null)
    }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permissionGranted = granted
            permissionFinished = true
        }
    DisposableEffect(context, lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) permissionGranted = context.scannerCameraPermission()
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(Unit) { onDispose(::retire) }
    LaunchedEffect(active, permissionGranted, permissionFinished) {
        if (active && !permissionGranted && !permissionFinished) launcher.launch(Manifest.permission.CAMERA)
    }
    // The camera owns the whole display: black, edge to edge, with the chrome clearing the system bars itself.
    MeasuredPlaybackDialog(
        origin = null,
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        onDismissStart = ::retire,
        dismissEnabled = { active },
    ) {
        val surface = this

        // Runs [action] once the exit motion ends; the first terminal request wins and later ones are ignored.
        fun finish(action: () -> Unit) {
            if (!active) return
            retire()
            surface.close(action)
        }
        val close = { finish(onDismiss) }
        QrScannerDialogContent(
            permissionGranted = permissionGranted,
            scannerError = scannerError,
            onDismiss = close,
            onRequestPermission = { permissionFinished = false },
            modifier = Modifier.fillMaxSize(),
            permissionPending = !permissionFinished,
            openSettings = activity.shouldOpenCameraSettings(permissionFinished),
            onOpenSettings = { settingsOpenFailed = !context.openScannerAppSettings() },
            permissionDetailRes =
                if (settingsOpenFailed) R.string.android_settings_open_failed else permissionDetailRes,
            hasFlashUnit = torch.available,
            torchEnabled = torch.enabled,
            torchPending = torch.pending,
            onToggleTorch = torch::toggle,
            onRetry = { scannerError = null },
            blockedSensitivePayload = blockedSensitivePayload,
            onScanAgain = { blockedSensitivePayload = null },
            cameraPreview = {
                if (active && blockedSensitivePayload == null) {
                    cameraContent(
                        { raw ->
                            handleScannerIngress(
                                active = active,
                                raw = raw,
                                allowed = allowedSensitivePayloads,
                                onBlocked = { kind ->
                                    torch.bind(null)
                                    blockedSensitivePayload = kind
                                },
                                onAccept = { finish { currentScan(it) } },
                            )
                        },
                        { if (active) scannerError = it },
                        { if (active) torch.bind(it) },
                    )
                }
            },
        )
    }
}

/** Routes a decoded QR frame to the anti-phishing block state or the caller's terminal scan callback. */
private fun handleScannerIngress(
    active: Boolean,
    raw: String,
    allowed: Set<SensitiveQrKind>,
    onBlocked: (SensitiveQrKind) -> Unit,
    onAccept: (String) -> Unit,
) {
    if (!active) return
    val blocked = SensitiveQrUriGuard.classify(raw)?.takeUnless { it in allowed }
    if (blocked != null) onBlocked(blocked) else onAccept(raw)
}

/** True when camera permission was permanently denied and Android Settings is the remaining recovery path. */
private fun Activity?.shouldOpenCameraSettings(permissionFinished: Boolean): Boolean =
    permissionFinished &&
        this?.let { !ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.CAMERA) } == true

/** Opens Android's app details screen for camera-permission recovery; returns true when launched. */
private fun Context.openScannerAppSettings(): Boolean =
    runCatching {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess

/** Read Android's current grant again after returning from application settings. */
private fun Context.scannerCameraPermission(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

/** Find the host only for Android's permission-rationale decision; never substitute a fake grant. */
private tailrec fun Context.scannerActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.scannerActivity()
        else -> null
    }

/** Keep the existing analysis executor and explicit provider/scanner teardown with the scanner lifecycle. */
@Composable
private fun CameraQrScanner(
    onScan: (String) -> Unit,
    onError: (String) -> Unit,
    onCameraBound: (Camera?) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = context.lifecycleOwner()
    val cameraLifecycleUnavailable = stringResource(R.string.camera_lifecycle_unavailable)
    val cameraUnavailable = stringResource(R.string.camera_unavailable_detail)

    if (lifecycleOwner == null) {
        // Emit the error as a post-composition effect, not a side effect during
        // composition (which violates Compose's rules and can fire on every
        // recomposition). See #23.
        LaunchedEffect(cameraLifecycleUnavailable) {
            onError(cameraLifecycleUnavailable)
        }
        return
    }

    // Track the CameraX provider and analysis use case so we can release them when
    // the QR scanner is dismissed. CameraX binds use cases to the host activity's
    // lifecycle, so without an explicit unbind the camera keeps streaming
    // (and the OS in-use indicator stays lit) until the activity stops. The
    // Clearing analysis closes the frame stream before the executor is shut down.
    //
    // `disposedRef` is a separate teardown signal so a late
    // ProcessCameraProvider.getInstance() callback (fired after the scanner
    // dismissed) can bail and clean up instead of binding into refs we just
    // nulled out. Using `null` to mean both "not yet set" and "torn down"
    // would let `compareAndSet(null, …)` succeed after onDispose, leaking the
    // camera again.
    val providerRef = remember { AtomicReference<ProcessCameraProvider?>(null) }
    val analysisRef = remember { AtomicReference<ImageAnalysis?>(null) }
    val disposedRef = remember { AtomicBoolean(false) }
    // Per-frame ZXing analysis runs here, off the main thread, for as long as
    // the scanner is open; shut down on dispose. The provider/bind callbacks
    // still use the main executor (they touch the lifecycle and preview view).
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose {
            disposedRef.set(true)
            onCameraBound(null)
            runCatching { providerRef.getAndSet(null)?.unbindAll() }
            runCatching { analysisRef.getAndSet(null)?.clearAnalyzer() }
            runCatching { analyzerExecutor.shutdown() }
        }
    }

    AndroidView(
        factory = { viewContext ->
            PreviewView(viewContext).also { previewView ->
                previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
                previewView.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                bindQrScannerCamera(
                    context,
                    lifecycleOwner,
                    previewView,
                    cameraUnavailable,
                    providerRef,
                    analysisRef,
                    disposedRef,
                    analyzerExecutor,
                    onScan,
                    onError,
                    onCameraBound,
                )
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

/** Bind the production latest-frame QR analyzer; rotation, one-result and late-disposal guards stay authoritative. */
private fun bindQrScannerCamera(
    context: Context,
    lifecycleOwner: LifecycleOwner,
    previewView: PreviewView,
    cameraUnavailable: String,
    providerRef: AtomicReference<ProcessCameraProvider?>,
    analysisRef: AtomicReference<ImageAnalysis?>,
    disposedRef: AtomicBoolean,
    analyzerExecutor: Executor,
    onScan: (String) -> Unit,
    onError: (String) -> Unit,
    onCameraBound: (Camera?) -> Unit,
) {
    val executor = ContextCompat.getMainExecutor(context)
    val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
    cameraProviderFuture.addListener(
        {
            val provider =
                runCatching { cameraProviderFuture.get() }.getOrElse {
                    if (!disposedRef.get()) onError(cameraUnavailable)
                    return@addListener
                }
            // If the scanner dismissed before this listener fired, the caller's
            // onDispose already ran and nulled the refs. Without disposedRef,
            // compareAndSet(null, provider) would succeed here and bind a
            // camera that nothing will ever unbind. Bail and clean up locally.
            if (disposedRef.get() || !providerRef.compareAndSet(null, provider)) {
                runCatching { provider.unbindAll() }
                return@addListener
            }
            val preview =
                Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
            val analysis = createQrAnalysis(analyzerExecutor, executor, disposedRef, onScan)
            if (disposedRef.get() || !analysisRef.compareAndSet(null, analysis)) {
                runCatching { analysis.clearAnalyzer() }
                runCatching { provider.unbindAll() }
                providerRef.set(null)
                return@addListener
            }

            runCatching {
                provider.unbindAll()
                val camera =
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                onCameraBound(camera)
            }.onFailure {
                // Failed before lifecycle binding could take over — the
                // composable's onDispose has nothing to unbind, so release
                // provider + analysis here instead of leaking them until the
                // scanner dismisses.
                runCatching { analysisRef.getAndSet(null)?.clearAnalyzer() }
                runCatching { providerRef.getAndSet(null)?.unbindAll() }
                onError(cameraUnavailable)
            }
        },
        executor,
    )
}

/** One serial analysis owner closes every frame and delivers at most one live result on the main executor. */
internal fun createQrAnalysis(
    analyzerExecutor: Executor,
    resultExecutor: Executor,
    disposedRef: AtomicBoolean,
    onScan: (String) -> Unit,
): ImageAnalysis {
    val decoder = QrFrameDecoder()
    val didScan = AtomicBoolean(false)
    var scratchLuminance: ByteArray? = null
    var lastDecodeElapsedMs = 0L
    var decodeAttempts = 0
    val analysis =
        ImageAnalysis
            .Builder()
            .setResolutionSelector(
                ResolutionSelector
                    .Builder()
                    .setResolutionFilter { sizes, _ ->
                        sizes.filter { size -> size.width.toLong() * size.height <= QrFrameDecoder.MAX_PIXELS }
                    }.build(),
            ).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

    analysis.setAnalyzer(analyzerExecutor) { imageProxy ->
        try {
            if (disposedRef.get() || didScan.get()) return@setAnalyzer
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (lastDecodeElapsedMs != 0L && nowMs - lastDecodeElapsedMs < QR_DECODE_MIN_INTERVAL_MS) return@setAnalyzer
            lastDecodeElapsedMs = nowMs
            val plane = imageProxy.planes.firstOrNull() ?: return@setAnalyzer
            val crop = imageProxy.cropRect
            val pixels =
                copyQrLuminance(
                    plane.buffer,
                    plane.rowStride,
                    plane.pixelStride,
                    QrLuminanceCrop(crop.left, crop.top, crop.width(), crop.height()),
                    reuse = scratchLuminance,
                )
            scratchLuminance = pixels
            val raw =
                decoder.decode(
                    pixels,
                    crop.width(),
                    crop.height(),
                    imageProxy.imageInfo.rotationDegrees,
                    tryInverted = (decodeAttempts++ % 2 == 1),
                )
            if (raw != null) {
                resultExecutor.execute {
                    if (!disposedRef.get() && didScan.compareAndSet(false, true)) onScan(raw)
                }
            }
        } catch (_: IllegalArgumentException) {
            // An invalid/truncated camera frame does not make the camera unavailable.
        } finally {
            imageProxy.close()
        }
    }
    return analysis
}

private const val QR_DECODE_MIN_INTERVAL_MS = 125L
