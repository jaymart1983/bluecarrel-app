package dev.bluecarrel.app.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bluecarrel.app.MainViewModel
import dev.bluecarrel.app.RemoteStreamState
import dev.bluecarrel.app.UiState
import dev.bluecarrel.app.cast.LocalReadingApp
import dev.bluecarrel.app.cast.PhoneCastAccessibilityService
import dev.bluecarrel.app.cast.PhoneCastService
import dev.bluecarrel.app.data.RemoteAppEntry
import dev.bluecarrel.app.data.RemoteCachedJobState
import dev.bluecarrel.app.data.RemoteDisplayConfig
import dev.bluecarrel.app.data.RemoteDisplayProfile
import dev.bluecarrel.app.data.RemoteInput
import dev.bluecarrel.app.data.RemoteReaderProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt

private val STATUS_GREEN = Color(0xFF2E7D32)
private val STATUS_AMBER = Color(0xFFEF6C00)
private val EINK_PAPER = Color(0xFFF6F5F0)

private enum class RemoteSubTab(val label: String) {
    CARRELCAST("CarrelCast Server"),
    PHONE_CAST("Phone Cast (Local Apps)"),
}

/**
 * Remote & Cast surface:
 *  - **CarrelCast Server**: live touch-interactive preview of a self-hosted CarrelCast server,
 *    e-ink 1-bit preview toggle, live text-size/DPI/profile controls, and encrypted BCE1 `.bce`
 *    capture + phone cache + BLE auto-sync.
 *  - **Phone Cast (Local Apps)**: casts Kindle / Kobo / Libby installed right on this phone
 *    using MediaProjection + AccessibilityService + OLED Black Curtain into live BMP or `.bce` books.
 */
@Composable
fun RemoteReaderScreen(
    vm: MainViewModel,
    state: UiState,
    onOpenSettings: () -> Unit,
) {
    val remote = state.remote
    val configured = state.effectiveRemoteReaderConfigured
    val frame by vm.remoteFrame.collectAsStateWithLifecycle()

    var subTab by remember { mutableStateOf(RemoteSubTab.CARRELCAST) }
    var showKeyboardDialog by remember { mutableStateOf(false) }
    var showCaptureDialog by remember { mutableStateOf(false) }
    var confirmDeleteJob by remember { mutableStateOf<RemoteCachedJobState?>(null) }

    // Connect stream while CarrelCast sub-tab is active; disconnect cleanly when switching away.
    // Background page pulls remain alive in MainViewModel.
    DisposableEffect(
        subTab,
        configured,
        state.effectiveRemoteReaderUrl,
        state.effectiveRemoteReaderToken,
    ) {
        if (subTab == RemoteSubTab.CARRELCAST && configured) {
            vm.refreshRemoteStatus(silent = true)
            if (remote.streamState != RemoteStreamState.PAUSED_FOR_CAPTURE) {
                vm.startRemoteStream()
            }
        } else if (subTab != RemoteSubTab.CARRELCAST &&
            remote.streamState != RemoteStreamState.PAUSED_FOR_CAPTURE
        ) {
            vm.stopRemoteStream(pausedForCapture = false)
        }
        onDispose {
            if (state.remote.streamState != RemoteStreamState.PAUSED_FOR_CAPTURE) {
                vm.stopRemoteStream(pausedForCapture = false)
            }
        }
    }

    val scroll = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Mode switcher: CarrelCast Server vs Phone Cast (Local Apps)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (tab in RemoteSubTab.entries) {
                FilterChip(
                    selected = subTab == tab,
                    onClick = { subTab = tab },
                    label = { Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (subTab == RemoteSubTab.PHONE_CAST) {
            PhoneCastLocalSection(vm = vm, state = state)
        } else {
            // Optional multi-server CarrelCast switcher when > 1 CarrelCast sources exist.
            if (state.carrelCastSources.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val activeId = state.activeCarrelCastSource?.id
                    for (src in state.carrelCastSources) {
                        FilterChip(
                            selected = src.id == activeId,
                            onClick = { vm.selectCarrelCastSource(src.id) },
                            label = { Text(src.name) },
                        )
                    }
                }
            }

            if (!configured) {
                RemoteUnconfiguredCard(onOpenSettings = onOpenSettings)
            } else {
                // 1. Connection & ADB status bar
                RemoteStatusStrip(
                    streamState = remote.streamState,
                    adbConnected = remote.adbConnected,
                    serverMode = remote.serverMode,
                    streamError = remote.streamError,
                    busy = remote.busy,
                    onRefresh = { vm.refreshRemoteStatus() },
                    onOpenSettings = onOpenSettings,
                )

                // 2. Live aspect-ratio-locked viewport with touch pass-through
                RemotePreviewViewport(
                    frame = frame,
                    display = remote.display,
                    streamState = remote.streamState,
                    preview1Bit = remote.preview1Bit,
                    onInput = { vm.sendRemoteInput(it) },
                    onResumePreview = { vm.startRemoteStream() },
                )

                // 3. Preview utility row: 1-bit e-ink toggle, Send BMP frame, Reconnect
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterChip(
                        selected = remote.preview1Bit,
                        onClick = { vm.setRemotePreview1Bit(!remote.preview1Bit) },
                        label = { Text("E-Ink 1-Bit") },
                        leadingIcon = if (remote.preview1Bit) {
                            { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else null,
                    )
                    if (state.canSendPreviewBmp) {
                        OutlinedButton(
                            onClick = { vm.sendCurrentRemoteFrameAsBmp() },
                            enabled = !remote.sendingPreviewBmp && frame != null,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            if (remote.sendingPreviewBmp) {
                                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text("Send frame BMP")
                        }
                    }
                    if (remote.streamState == RemoteStreamState.ERROR ||
                        remote.streamState == RemoteStreamState.DISCONNECTED ||
                        remote.streamState == RemoteStreamState.PAUSED_FOR_CAPTURE
                    ) {
                        OutlinedButton(
                            onClick = { vm.startRemoteStream() },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (remote.streamState == RemoteStreamState.PAUSED_FOR_CAPTURE) "Preview again" else "Reconnect")
                        }
                    }
                }

                // 4. Quick Action Strip: dynamic server apps (Kindle, Kobo, Libby, Aurora, …), Home, Back, Keyboard
                RemoteQuickActionStrip(
                    apps = remote.apps,
                    onLaunch = { pkg -> vm.sendRemoteInput(RemoteInput.Launch(pkg)) },
                    onHome = { vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_HOME)) },
                    onBack = { vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_BACK)) },
                    onKeyboard = { showKeyboardDialog = true },
                )

                // 5. Text Sizing, Density (DPI) & Reader Profile Controls
                TextSizingControlsCard(
                    display = remote.display,
                    profiles = state.remoteDisplayProfiles,
                    busy = remote.busy,
                    onSmaller = { vm.setRemoteTextSize(action = "smaller") },
                    onLarger = { vm.setRemoteTextSize(action = "larger") },
                    onReset = { vm.setRemoteTextSize(action = "reset") },
                    onFontScaleCommit = { scale -> vm.setRemoteTextSize(fontScale = scale) },
                    onDpiChange = { dpi -> vm.setRemoteTextSize(dpi = dpi) },
                    onSelectProfile = { profile -> vm.setRemoteDisplayProfile(profile) },
                )

                // 6. Primary "Send to Reader" CTA
                val capturing = remote.activeJob?.let { !it.complete && it.isServerActive } == true
                Button(
                    onClick = { showCaptureDialog = true },
                    enabled = !remote.busy && !capturing,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            capturing -> "Capture in progress…"
                            !state.readerDevicePubKey.isNullOrBlank() -> "Capture & Send to Reader (.bce)"
                            else -> "Send to Reader"
                        }
                    )
                }

                // 7. Live Capture & Background Cache Progress Card
                remote.activeJob?.let { activeJob ->
                    CaptureProgressCard(
                        job = activeJob,
                        readerConnected = state.connected && state.authorized,
                        supportsPagePack = "remote_pages" in state.readerFeatures,
                        supportsBceBook = state.readerSupportsBceV1,
                        streamPaused = remote.streamState == RemoteStreamState.PAUSED_FOR_CAPTURE,
                        onPause = { vm.pauseRemoteCapture(activeJob.jobId) },
                        onResume = { vm.resumeRemoteCapture(activeJob.jobId) },
                        onStop = { vm.stopRemoteCapture(activeJob.jobId) },
                        onPreviewAgain = { vm.startRemoteStream() },
                    )
                }
            }
        }

        // 8. Cached Books list (shared across CarrelCast & Phone Cast captures)
        if (remote.jobs.isNotEmpty()) {
            Text(
                "Cached Cast Books (${remote.jobs.size})",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 4.dp),
            )
            for (job in remote.jobs) {
                CachedRemoteJobCard(
                    job = job,
                    thumbnailFile = vm.remoteThumbnailFile(job.jobId),
                    readerConnected = state.connected && state.authorized,
                    supportsPagePack = "remote_pages" in state.readerFeatures,
                    supportsBceBook = state.readerSupportsBceV1,
                    canPullFromServer = configured && job.needsPhonePull && !job.pulling,
                    onPull = { vm.pullRemoteJob(job.jobId) },
                    onSendBce = { vm.sendCachedBceToReader(job.jobId) },
                    onDelete = { confirmDeleteJob = job },
                )
            }
        }
    }

    if (showKeyboardDialog) {
        RemoteKeyboardDialog(
            onSend = { text ->
                if (text.isNotEmpty()) vm.sendRemoteInput(RemoteInput.Text(text))
                showKeyboardDialog = false
            },
            onDismiss = { showKeyboardDialog = false },
        )
    }

    if (showCaptureDialog) {
        StartCaptureDialog(
            hasDevicePubKey = !state.readerDevicePubKey.isNullOrBlank(),
            onStart = { title, author, paceMs, maxPages, turnMethod, renderMode ->
                showCaptureDialog = false
                vm.startRemoteCapture(
                    title = title,
                    author = author,
                    paceMs = paceMs,
                    maxPages = maxPages,
                    turnMethod = turnMethod,
                    renderMode = renderMode,
                )
            },
            onDismiss = { showCaptureDialog = false },
        )
    }

    confirmDeleteJob?.let { job ->
        AlertDialog(
            onDismissRequest = { confirmDeleteJob = null },
            icon = { Icon(Icons.Default.Delete, contentDescription = null) },
            title = { Text("Delete cached book?") },
            text = {
                Text(
                    "Remove \"${job.title}\" (${job.phoneCachedPages} cached pages) from this phone" +
                        if (job.onServer && configured) " and the CarrelCast server?" else "?",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteJob = null
                        vm.deleteRemoteJob(job.jobId, alsoDeleteOnServer = job.onServer && configured)
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteJob = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun PhoneCastLocalSection(
    vm: MainViewModel,
    state: UiState,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val castState by PhoneCastService.state.collectAsStateWithLifecycle()
    val previewBitmap by PhoneCastService.latestPreviewFrame.collectAsStateWithLifecycle()
    val accConnected by PhoneCastAccessibilityService.connected.collectAsStateWithLifecycle()

    var installedApps by remember { mutableStateOf(LocalReadingApp.detectInstalled(context)) }
    var accEnabled by remember { mutableStateOf(PhoneCastAccessibilityService.isEnabled(context)) }
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }

    var selectedPkg by remember {
        mutableStateOf(
            installedApps.firstOrNull { it.installed }?.packageName
                ?: castState.targetPackage
        )
    }
    var bookTitle by remember { mutableStateOf("") }
    var maxPagesText by remember { mutableStateOf("200") }
    var paceMsText by remember { mutableStateOf("1200") }

    // Refresh installed apps & system permissions whenever returning from Android Settings.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                installedApps = LocalReadingApp.detectInstalled(context)
                accEnabled = PhoneCastAccessibilityService.isEnabled(context)
                overlayGranted = Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            PhoneCastService.startWithProjection(context, result.resultCode, data)
        }
    }

    val targetW = state.readerScreenWidth
    val targetH = state.readerScreenHeight

    // 1. Reading apps installed on this phone
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Local Reading Apps on This Phone", style = MaterialTheme.typography.titleSmall)
            Text(
                "Cast directly from apps already signed in on your phone. Bluecarrel crops system bars, " +
                    "aspect-fits cleanly into ${targetW}×${targetH}, and auto-reopens the app on page turn.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (app in installedApps) {
                    val isSelected = selectedPkg == app.packageName
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            selectedPkg = app.packageName
                            PhoneCastService.setTargetPackage(app.packageName)
                        },
                        enabled = app.installed,
                        label = {
                            Text(if (app.installed) "${app.label} ✓" else "${app.label} (not installed)")
                        },
                    )
                }
            }
        }
    }

    // 2. Permission status chips
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Permissions & Blackout Curtain", style = MaterialTheme.typography.titleSmall)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = castState.projectionActive,
                    onClick = {
                        if (castState.projectionActive) {
                            PhoneCastService.stop(context)
                        } else {
                            val mgr = context.getSystemService(MediaProjectionManager::class.java)
                            runCatching { mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent()) }
                        }
                    },
                    label = { Text(if (castState.projectionActive) "Screen Capture ✓" else "Screen Capture") },
                )
                val accessibilityReady = accConnected || accEnabled
                FilterChip(
                    selected = accessibilityReady,
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    },
                    label = { Text(if (accessibilityReady) "Accessibility ✓" else "Accessibility") },
                )
                FilterChip(
                    selected = overlayGranted,
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}"),
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    },
                    label = { Text(if (overlayGranted) "Overlay Curtain ✓" else "Overlay Curtain") },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("OLED Blackout Curtain", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Pure #000000 overlay at min brightness during capture; tap phone anywhere to wake instantly (~100ms blink per page).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = castState.curtainEnabled,
                    onCheckedChange = { PhoneCastService.setCurtainEnabled(it) },
                )
            }

            castState.statusNote?.let { note ->
                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            castState.error?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }

    // 3. Single Frame Preview & Live Page Turn Controls
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Single Frame Preview / Live Cast", style = MaterialTheme.typography.titleSmall)
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .heightIn(min = 180.dp, max = 300.dp)
                        .aspectRatio((targetW.toFloat() / targetH.toFloat()).coerceIn(0.45f, 1.5f))
                        .clip(RoundedCornerShape(10.dp))
                        .background(EINK_PAPER)
                        .border(1.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (previewBitmap != null) {
                        Image(
                            bitmap = previewBitmap!!.asImageBitmap(),
                            contentDescription = "Phone Cast 1-bit preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Text(
                            "${targetW}×${targetH} 1-bit preview\nTap Capture Frame",
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                            color = Color.DarkGray,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = { vm.capturePhoneCastSingleFrame(selectedPkg, direction = 0) },
                    enabled = castState.projectionActive && !castState.capturing,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("Capture Frame") }
                OutlinedButton(
                    onClick = { vm.capturePhoneCastSingleFrame(selectedPkg, direction = -1) },
                    enabled = castState.projectionActive && (accConnected || accEnabled) && !castState.capturing,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("Prev Page") }
                OutlinedButton(
                    onClick = { vm.capturePhoneCastSingleFrame(selectedPkg, direction = +1) },
                    enabled = castState.projectionActive && (accConnected || accEnabled) && !castState.capturing,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("Next Page") }
                if (state.canSendPreviewBmp) {
                    OutlinedButton(
                        onClick = { vm.sendPhoneCastFrameAsBmp() },
                        enabled = previewBitmap != null && !state.remote.sendingPhoneCastBmp,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        if (state.remote.sendingPhoneCastBmp) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text("Send BMP")
                    }
                }
            }
        }
    }

    // 4. Batch Capture into Device-Bound Encrypted .bce Book
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Capture & Send to Reader (.bce)", style = MaterialTheme.typography.titleMedium)
            val hasKey = !state.readerDevicePubKey.isNullOrBlank()
            Text(
                if (hasKey) {
                    "Encrypts captured pages on-device with BCE1 bound to your paired X4 Pro, then sends /Books/<title>.bce over BLE."
                } else {
                    "Connect your X4 Pro once so its BCE1 device_pubkey is stored before batch capturing."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (hasKey) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
            OutlinedTextField(
                value = bookTitle,
                onValueChange = { bookTitle = it },
                label = { Text("Book title") },
                placeholder = { Text("My Reading Book") },
                singleLine = true,
                enabled = !castState.capturing,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = maxPagesText,
                    onValueChange = { maxPagesText = it.filter(Char::isDigit).take(4) },
                    label = { Text("Max pages") },
                    singleLine = true,
                    enabled = !castState.capturing,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = paceMsText,
                    onValueChange = { paceMsText = it.filter(Char::isDigit).take(5) },
                    label = { Text("Gentle pace (ms)") },
                    singleLine = true,
                    enabled = !castState.capturing,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }

            if (castState.capturing) {
                val progress = if (castState.captureMaxPages > 0) {
                    (castState.capturePages.toFloat() / castState.captureMaxPages.toFloat()).coerceIn(0f, 1f)
                } else 0f
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text(
                    "Capturing \"${castState.captureTitle}\": ${castState.capturePages} / ${castState.captureMaxPages} pages",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = { vm.stopPhoneCastBatchCapture() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Stop & Encrypt Captured Pages")
                }
            } else {
                Button(
                    onClick = {
                        val maxP = (maxPagesText.toIntOrNull() ?: 200).coerceIn(1, 2000)
                        val pace = (paceMsText.toLongOrNull() ?: 1_200L).coerceIn(450L, 10_000L)
                        vm.startPhoneCastBatchCapture(
                            targetPackage = selectedPkg,
                            title = bookTitle.trim().ifBlank { "Phone Cast Book" },
                            maxPages = maxP,
                            paceMs = pace,
                            useCurtain = castState.curtainEnabled,
                        )
                    },
                    enabled = hasKey && castState.projectionActive && (accConnected || accEnabled),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Capture & Send to Reader (.bce)")
                }
            }
        }
    }
}

@Composable
private fun RemoteUnconfiguredCard(onOpenSettings: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("CarrelCast Server", style = MaterialTheme.typography.titleLarge)
            Text(
                "Add a self-hosted CarrelCast server in Book Sources to stream reading apps remotely, " +
                    "dial in exact font size and 1-bit e-ink contrast live, and pull device-bound encrypted .bce books for your X4 Pro.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Add CarrelCast in Book Sources")
            }
        }
    }
}

@Composable
private fun RemoteStatusStrip(
    streamState: RemoteStreamState,
    adbConnected: Boolean,
    serverMode: String,
    streamError: String?,
    busy: Boolean,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val (label, dotColor) = when (streamState) {
        RemoteStreamState.LIVE -> "Live" to STATUS_GREEN
        RemoteStreamState.HTTP_FALLBACK -> "Snapshot mode" to STATUS_AMBER
        RemoteStreamState.CONNECTING -> "Connecting…" to STATUS_AMBER
        RemoteStreamState.PAUSED_FOR_CAPTURE -> "Capturing" to MaterialTheme.colorScheme.primary
        RemoteStreamState.ERROR -> "Offline" to MaterialTheme.colorScheme.error
        RemoteStreamState.DISCONNECTED -> "Idle" to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    "$label · ${if (adbConnected) "ADB online" else "ADB offline"} · $serverMode",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .size(16.dp),
                        strokeWidth = 2.dp,
                    )
                }
                IconButton(onClick = onRefresh, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh remote status", modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Settings, contentDescription = "Book Sources settings", modifier = Modifier.size(20.dp))
                }
            }
        }
        if (!streamError.isNullOrBlank()) {
            Text(
                streamError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RemotePreviewViewport(
    frame: Bitmap?,
    display: RemoteDisplayConfig,
    streamState: RemoteStreamState,
    preview1Bit: Boolean,
    onInput: (RemoteInput) -> Unit,
    onResumePreview: () -> Unit,
) {
    val ratio = display.aspectRatio.coerceIn(0.45f, 1.5f)
    val bezelColor = if (preview1Bit) EINK_PAPER else MaterialTheme.colorScheme.surfaceVariant
    val latestDisplay by rememberUpdatedState(display)
    val latestOnInput by rememberUpdatedState(onInput)

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .heightIn(min = 240.dp, max = 440.dp)
                .aspectRatio(ratio)
                .clip(RoundedCornerShape(14.dp))
                .background(bezelColor)
                .border(
                    width = 2.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(14.dp),
                )
                .pointerInput(display.width, display.height) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startPos: Offset = down.position
                        val startTimeMs = down.uptimeMillis
                        var lastPos: Offset = startPos
                        var lastTimeMs = startTimeMs
                        var movedDistance = 0f

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            lastPos = change.position
                            lastTimeMs = change.uptimeMillis
                            val dist = hypot(
                                (lastPos.x - startPos.x).toDouble(),
                                (lastPos.y - startPos.y).toDouble(),
                            ).toFloat()
                            if (dist > movedDistance) movedDistance = dist
                            if (movedDistance > 12f) {
                                change.consume()
                            }
                            if (!change.pressed) break
                        }

                        val vw = size.width.toFloat()
                        val vh = size.height.toFloat()
                        val disp = latestDisplay
                        val (sx, sy) = RemoteReaderProtocol.mapViewToDevice(
                            startPos.x, startPos.y, vw, vh, disp.width, disp.height
                        )
                        if (movedDistance < 18f) {
                            latestOnInput(RemoteInput.Tap(sx, sy))
                        } else {
                            val (ex, ey) = RemoteReaderProtocol.mapViewToDevice(
                                lastPos.x, lastPos.y, vw, vh, disp.width, disp.height
                            )
                            val dur = (lastTimeMs - startTimeMs).toInt().coerceIn(100, 1200)
                            latestOnInput(RemoteInput.Swipe(sx, sy, ex, ey, dur))
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (frame != null) {
                Image(
                    bitmap = frame.asImageBitmap(),
                    contentDescription = "CarrelCast live screen",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(16.dp),
                ) {
                    if (streamState == RemoteStreamState.CONNECTING) {
                        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
                    }
                    Text(
                        when (streamState) {
                            RemoteStreamState.CONNECTING -> "Connecting to remote screen…"
                            RemoteStreamState.PAUSED_FOR_CAPTURE -> "Capturing pages in background"
                            RemoteStreamState.ERROR -> "Unable to reach CarrelCast server"
                            else -> "Tap Reconnect to view remote screen"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (streamState == RemoteStreamState.PAUSED_FOR_CAPTURE) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.78f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(16.dp),
                    ) {
                        Text(
                            "Preview paused during capture",
                            style = MaterialTheme.typography.titleSmall,
                            textAlign = TextAlign.Center,
                        )
                        OutlinedButton(onClick = onResumePreview) {
                            Text("Preview again")
                        }
                    }
                }
            }

            // Corner resolution badge
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp),
            ) {
                Text(
                    "${display.width}×${display.height} · ${display.dpi}dpi",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun RemoteQuickActionStrip(
    apps: List<RemoteAppEntry>,
    onLaunch: (String) -> Unit,
    onHome: () -> Unit,
    onBack: () -> Unit,
    onKeyboard: () -> Unit,
) {
    val shownApps = remember(apps) {
        if (apps.isNotEmpty()) {
            apps.filter { it.packageName.isNotBlank() }
        } else {
            listOf(
                RemoteAppEntry("kindle", "Kindle", RemoteReaderProtocol.DEFAULT_KINDLE_PACKAGE, true),
                RemoteAppEntry("kobo", "Kobo", RemoteReaderProtocol.DEFAULT_KOBO_PACKAGE, true),
                RemoteAppEntry("libby", "Libby", RemoteReaderProtocol.DEFAULT_LIBBY_PACKAGE, true),
            )
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (app in shownApps) {
            FilledTonalButton(
                onClick = { onLaunch(app.packageName) },
                enabled = app.installed || apps.isEmpty(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) { Text(app.label) }
        }
        OutlinedButton(
            onClick = onHome,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Icon(Icons.Default.Home, contentDescription = "Home", modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("Home")
        }
        OutlinedButton(
            onClick = onBack,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("Back")
        }
        OutlinedButton(
            onClick = onKeyboard,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Icon(Icons.Default.Edit, contentDescription = "Keyboard", modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("Keyboard")
        }
    }
}

@Composable
private fun TextSizingControlsCard(
    display: RemoteDisplayConfig,
    profiles: List<RemoteDisplayProfile>,
    busy: Boolean,
    onSmaller: () -> Unit,
    onLarger: () -> Unit,
    onReset: () -> Unit,
    onFontScaleCommit: (Float) -> Unit,
    onDpiChange: (Int) -> Unit,
    onSelectProfile: (RemoteDisplayProfile) -> Unit,
) {
    var sliderScale by remember(display.fontScale) { mutableFloatStateOf(display.fontScale) }
    val scalePercent = (sliderScale * 100f).roundToInt()

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Text Size ($scalePercent%)", style = MaterialTheme.typography.titleSmall)
                TextButton(
                    onClick = onReset,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text("Reset") }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onSmaller,
                    enabled = !busy && display.fontScale > RemoteReaderProtocol.MIN_FONT_SCALE,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text("A-", fontWeight = FontWeight.Bold) }

                Slider(
                    value = sliderScale,
                    onValueChange = { sliderScale = RemoteReaderProtocol.clampFontScale(it) },
                    onValueChangeFinished = { onFontScaleCommit(sliderScale) },
                    valueRange = RemoteReaderProtocol.MIN_FONT_SCALE..RemoteReaderProtocol.MAX_FONT_SCALE,
                    steps = 12,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                )

                OutlinedButton(
                    onClick = onLarger,
                    enabled = !busy && display.fontScale < RemoteReaderProtocol.MAX_FONT_SCALE,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text("A+", fontWeight = FontWeight.Bold) }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Display Density (Zoom)", style = MaterialTheme.typography.labelLarge)
                    Text(
                        "${display.dpi} dpi (higher = larger UI)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = { onDpiChange(RemoteReaderProtocol.clampDpi(display.dpi - RemoteReaderProtocol.DPI_STEP)) },
                        enabled = !busy && display.dpi > RemoteReaderProtocol.MIN_DPI,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text("−") }
                    OutlinedButton(
                        onClick = { onDpiChange(RemoteReaderProtocol.clampDpi(display.dpi + RemoteReaderProtocol.DPI_STEP)) },
                        enabled = !busy && display.dpi < RemoteReaderProtocol.MAX_DPI,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text("+") }
                }
            }

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Reader Profile", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (profile in profiles) {
                        val active = display.width == profile.width && display.height == profile.height
                        FilterChip(
                            selected = active,
                            onClick = { onSelectProfile(profile) },
                            enabled = !busy,
                            label = { Text(profile.label) },
                            leadingIcon = if (active) {
                                { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptureProgressCard(
    job: RemoteCachedJobState,
    readerConnected: Boolean,
    supportsPagePack: Boolean,
    supportsBceBook: Boolean,
    streamPaused: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onPreviewAgain: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val serverHeadline = when {
                job.complete -> "Complete · ${job.serverPages} pages"
                job.paused -> "Paused · ${job.serverPages} pages"
                else -> "Capturing… ${job.serverPages} pages"
            }
            Text(job.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Server: $serverHeadline", style = MaterialTheme.typography.bodyMedium)
            Text(
                "Pulled to phone: ${job.phoneCachedPages} pages" +
                    (if (job.hasBceBook) " · BCE1 (.bce)" else "") +
                    if (job.pulling) " (syncing…)" else "",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                job.readerStatusSummary(readerConnected, supportsPagePack, supportsBceBook),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!job.complete && (job.pulling || job.isServerActive)) {
                if (job.serverPages > 0 && job.phoneCachedPages < job.serverPages) {
                    LinearProgressIndicator(
                        progress = { (job.phoneCachedPages.toFloat() / job.serverPages.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (!job.paused) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            job.error?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!job.complete) {
                    if (job.paused) {
                        Button(
                            onClick = onResume,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text("Resume") }
                    } else {
                        OutlinedButton(
                            onClick = onPause,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text("Pause") }
                    }
                    OutlinedButton(
                        onClick = onStop,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Stop")
                    }
                }
                if (streamPaused) {
                    TextButton(
                        onClick = onPreviewAgain,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) { Text("Preview again") }
                }
            }
        }
    }
}

@Composable
private fun CachedRemoteJobCard(
    job: RemoteCachedJobState,
    thumbnailFile: File?,
    readerConnected: Boolean,
    supportsPagePack: Boolean,
    supportsBceBook: Boolean,
    canPullFromServer: Boolean,
    onPull: () -> Unit,
    onSendBce: () -> Unit,
    onDelete: () -> Unit,
) {
    val thumb by produceState<Bitmap?>(initialValue = null, key1 = thumbnailFile?.absolutePath, key2 = job.hasThumbnail) {
        value = withContext(Dispatchers.IO) {
            thumbnailFile?.takeIf { it.isFile }?.let { f ->
                runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            }
        }
    }

    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(width = 48.dp, height = 72.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(EINK_PAPER)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb!!.asImageBitmap(),
                        contentDescription = job.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        "${job.phoneCachedPages}p",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.DarkGray,
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    job.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val statusTag = when {
                    job.pulling -> "Pulling…"
                    job.hasBceBook && job.bceSentToReader -> "BCE1 Sent ✓"
                    job.hasBceBook -> "BCE1 (.bce)"
                    job.complete -> "Complete"
                    job.paused -> "Paused"
                    !job.onServer -> "Phone cache"
                    else -> job.serverStatus
                }
                Text(
                    "$statusTag · ${job.phoneCachedPages}p · ${job.width}×${job.height}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    job.readerStatusSummary(readerConnected, supportsPagePack, supportsBceBook),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Column(horizontalAlignment = Alignment.End) {
                if (job.hasBceBook && readerConnected && supportsBceBook) {
                    TextButton(
                        onClick = onSendBce,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text(if (job.bceSentToReader) "Resend" else "Send .bce") }
                }
                if (canPullFromServer) {
                    TextButton(
                        onClick = onPull,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("Pull") }
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete cached capture",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteKeyboardDialog(
    onSend: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send text to remote device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Type into the currently focused field on the remote Android (login, search, passphrase).",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Text") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSend(text) }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSend(text) }, enabled = text.isNotEmpty()) { Text("Send") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun StartCaptureDialog(
    hasDevicePubKey: Boolean,
    onStart: (title: String?, author: String?, paceMs: Int, maxPages: Int, turnMethod: String, renderMode: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var turnMethod by remember { mutableStateOf(RemoteReaderProtocol.TURN_TAP_RIGHT) }
    var renderMode by remember { mutableStateOf(RemoteReaderProtocol.RENDER_MODE_TEXT) }
    var maxPagesText by remember { mutableStateOf("500") }
    var paceMsText by remember { mutableStateOf("900") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Capture book for reader") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (hasDevicePubKey) {
                        "Open the book to the starting page first. CarrelCast will encrypt the captured pages with BCE1 for your paired X4 Pro and sync book.bce automatically."
                    } else {
                        "Open the book to the starting page first. Starting capture pauses the live preview and pulls 1-bit pages to this phone in the background."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Book title (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = author,
                    onValueChange = { author = it },
                    label = { Text("Author (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Render mode", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = renderMode == RemoteReaderProtocol.RENDER_MODE_TEXT,
                        onClick = { renderMode = RemoteReaderProtocol.RENDER_MODE_TEXT },
                        label = { Text("Text (sharp)") },
                    )
                    FilterChip(
                        selected = renderMode == RemoteReaderProtocol.RENDER_MODE_DITHER,
                        onClick = { renderMode = RemoteReaderProtocol.RENDER_MODE_DITHER },
                        label = { Text("Dither (images)") },
                    )
                }
                Text("Page turn method", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = turnMethod == RemoteReaderProtocol.TURN_TAP_RIGHT,
                        onClick = { turnMethod = RemoteReaderProtocol.TURN_TAP_RIGHT },
                        label = { Text("Tap right") },
                    )
                    FilterChip(
                        selected = turnMethod == RemoteReaderProtocol.TURN_VOLUME_DOWN,
                        onClick = { turnMethod = RemoteReaderProtocol.TURN_VOLUME_DOWN },
                        label = { Text("Volume down") },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = maxPagesText,
                        onValueChange = { maxPagesText = it.filter(Char::isDigit).take(4) },
                        label = { Text("Max pages") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = paceMsText,
                        onValueChange = { paceMsText = it.filter(Char::isDigit).take(5) },
                        label = { Text("Pace (ms)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val pace = (paceMsText.toIntOrNull() ?: 900).coerceIn(250, 10_000)
                    val maxP = (maxPagesText.toIntOrNull() ?: 500).coerceIn(1, 5000)
                    onStart(
                        title.trim().ifBlank { null },
                        author.trim().ifBlank { null },
                        pace,
                        maxP,
                        turnMethod,
                        renderMode,
                    )
                }
            ) { Text("Start capture") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
