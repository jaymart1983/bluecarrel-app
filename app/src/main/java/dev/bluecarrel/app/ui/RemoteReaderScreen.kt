package dev.bluecarrel.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bluecarrel.app.MainViewModel
import dev.bluecarrel.app.RemoteStreamState
import dev.bluecarrel.app.UiState
import dev.bluecarrel.app.data.AugmentedBookMetadata
import dev.bluecarrel.app.data.CarrelCastCatalogBook
import dev.bluecarrel.app.data.RemoteCachedJobState
import dev.bluecarrel.app.data.RemoteDisplayConfig
import dev.bluecarrel.app.data.RemoteDisplayProfile
import dev.bluecarrel.app.data.RemoteInput
import dev.bluecarrel.app.data.RemoteInputFocus
import dev.bluecarrel.app.data.RemoteReaderProtocol
import dev.bluecarrel.app.data.RemoteReaderSite
import dev.bluecarrel.app.data.SourceBookLink
import dev.bluecarrel.app.data.SourceBookLinkStore
import dev.bluecarrel.app.data.X4ReaderTapAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private val STATUS_GREEN = Color(0xFF2E7D32)
private val STATUS_AMBER = Color(0xFFEF6C00)
private val EINK_PAPER = Color(0xFFF6F5F0)

/**
 * CarrelCast remote admin & preview surface:
 * live touch-interactive preview of a self-hosted CarrelCast server, server-advertised reader
 * sites menu & browser controls, e-ink 1-bit preview toggle, live text-size/DPI/Paired-Reader
 * display profile controls, keyboard input, and device-bound encrypted BCE1 `.bce` capture +
 * phone cache + BLE auto-sync.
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

    var manualKeyboardOpen by remember { mutableStateOf(false) }
    var manualKeyboardSeq by remember { mutableLongStateOf(0L) }
    var showGoToUrlDialog by remember { mutableStateOf(false) }
    var showCaptureDialog by remember { mutableStateOf(false) }
    var confirmDeleteJob by remember { mutableStateOf<RemoteCachedJobState?>(null) }

    val inputFocus = remote.inputFocus
    val keyboardBarOpen = manualKeyboardOpen || (inputFocus?.focused == true)
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(keyboardBarOpen) {
        if (!keyboardBarOpen) {
            keyboardController?.hide()
        }
    }

    // Connect stream while the CarrelCast tab is active; disconnect cleanly when leaving.
    // Background page pulls remain alive in MainViewModel.
    DisposableEffect(
        configured,
        state.effectiveRemoteReaderUrl,
        state.effectiveRemoteReaderToken,
    ) {
        if (configured) {
            vm.refreshRemoteStatus(silent = true)
            if (remote.streamState != RemoteStreamState.PAUSED_FOR_CAPTURE) {
                vm.startRemoteStream()
            }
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
            // 1. Connection & backend status bar
            RemoteStatusStrip(
                streamState = remote.streamState,
                isReady = remote.isBackendReady,
                isChromium = remote.isChromiumBackend,
                serverMode = remote.serverMode,
                streamError = remote.streamError,
                busy = remote.busy,
                onRefresh = { vm.refreshRemoteStatus() },
                onOpenSettings = onOpenSettings,
            )

            // 2. Reader Sites menu bar + browser navigation & subtle current page/URL indicator
            val useBrowserBack = remote.isChromiumBackend || remote.apps.isEmpty()
            RemoteSitesMenuBar(
                sites = remote.sites,
                activeSite = remote.activeSite,
                currentUrl = remote.currentUrl,
                pageTitle = remote.pageTitle,
                onSelectSite = { site -> vm.selectRemoteSite(site) },
                onOpenGoToUrl = { showGoToUrlDialog = true },
                onBack = {
                    if (useBrowserBack) {
                        vm.sendRemoteInput(RemoteInput.Back)
                    } else {
                        vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_BACK))
                    }
                },
                onReload = { vm.sendRemoteInput(RemoteInput.Reload) },
                onPrevPage = { vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_VOL_UP)) },
                onNextPage = { vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_VOL_DOWN)) },
            )

            // 3. Live aspect-ratio-locked viewport with touch pass-through
            RemotePreviewViewport(
                frame = frame,
                display = remote.display,
                streamState = remote.streamState,
                preview1Bit = remote.preview1Bit,
                onInput = { vm.sendRemoteInput(it) },
                onResumePreview = { vm.startRemoteStream() },
            )

            // 3b. Inline docked keyboard bar — auto-pops on remote input focus or Keyboard button tap
            if (keyboardBarOpen) {
                RemoteInlineKeyboardBar(
                    inputFocus = inputFocus,
                    manualOpenSeq = manualKeyboardSeq,
                    keyboardBarOpen = keyboardBarOpen,
                    onSend = { text, submitEnter -> vm.sendRemoteText(text, submitEnter) },
                    onBackspace = { vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_BACKSPACE)) },
                    onClose = {
                        manualKeyboardOpen = false
                        vm.clearRemoteInputFocus()
                        keyboardController?.hide()
                    },
                )
            }

            // 4. Preview utility row: Keyboard pill, 1-bit e-ink toggle, Send BMP frame, Reconnect (+ Home for legacy ADB)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (keyboardBarOpen) {
                    Button(
                        onClick = {
                            manualKeyboardOpen = false
                            vm.clearRemoteInputFocus()
                            keyboardController?.hide()
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Keyboard")
                    }
                } else {
                    FilledTonalButton(
                        onClick = {
                            manualKeyboardOpen = true
                            manualKeyboardSeq++
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Keyboard")
                    }
                }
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
                if (!remote.isChromiumBackend && remote.apps.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_HOME)) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Default.Home, contentDescription = "Home", modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Home")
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

            // 5. Text Sizing, Density (DPI) & Paired Reader Display Profile Controls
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

            // 6. Sync Library to Store + Manual "Send to Reader" CTA
            FilledTonalButton(
                onClick = { vm.syncCarrelCastCatalog() },
                enabled = !remote.catalogSyncing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (remote.catalogSyncing) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Syncing library to Store…")
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Sync Library to Store")
                }
            }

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

        // 8. Cached CarrelCast Books list
        if (remote.jobs.isNotEmpty()) {
            Text(
                "Cached CarrelCast Books (${remote.jobs.size})",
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

    if (showGoToUrlDialog) {
        GoToUrlDialog(
            initialUrl = remote.currentUrl.orEmpty(),
            onNavigate = { url ->
                showGoToUrlDialog = false
                vm.navigateRemoteUrl(url)
            },
            onDismiss = { showGoToUrlDialog = false },
        )
    }

    if (showCaptureDialog) {
        StartCaptureDialog(
            hasDevicePubKey = !state.readerDevicePubKey.isNullOrBlank(),
            defaultTurnMethod = remote.defaultTurnMethod,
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
private fun RemoteUnconfiguredCard(onOpenSettings: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("CarrelCast Server", style = MaterialTheme.typography.titleLarge)
            Text(
                "Add a self-hosted CarrelCast server in Book Sources to stream reading apps remotely, " +
                    "dial in exact font size and 1-bit e-ink contrast live, and pull device-bound encrypted .bce books for your paired reader.",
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
    isReady: Boolean,
    isChromium: Boolean,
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
    val backendStatus = if (isChromium) {
        if (isReady) "Browser ready" else "Browser offline"
    } else {
        if (isReady) "ADB online" else "ADB offline"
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
                    "$label · $backendStatus · $serverMode",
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
private fun RemoteSitesMenuBar(
    sites: List<RemoteReaderSite>,
    activeSite: RemoteReaderSite?,
    currentUrl: String?,
    pageTitle: String?,
    onSelectSite: (RemoteReaderSite) -> Unit,
    onOpenGoToUrl: () -> Unit,
    onBack: () -> Unit,
    onReload: () -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(modifier = Modifier.weight(1f, fill = false)) {
                FilledTonalButton(
                    onClick = { menuExpanded = true },
                    contentPadding = PaddingValues(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    modifier = Modifier.heightIn(min = 36.dp),
                ) {
                    Text(
                        text = activeSite?.label ?: "Sites",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(2.dp))
                    Icon(
                        Icons.Default.ArrowDropDown,
                        contentDescription = "Select reader site",
                        modifier = Modifier.size(18.dp),
                    )
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    for (site in sites) {
                        val selected = activeSite?.id == site.id
                        val subtitle = site.url.trim()
                            .takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                            ?.removePrefix("https://")
                            ?.removePrefix("http://")
                            ?.trimEnd('/')
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        site.label,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (!subtitle.isNullOrBlank()) {
                                        Text(
                                            subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            },
                            leadingIcon = if (selected) {
                                { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                            } else null,
                            onClick = {
                                menuExpanded = false
                                onSelectSite(site)
                            },
                        )
                    }
                    if (sites.isNotEmpty()) {
                        HorizontalDivider()
                    }
                    DropdownMenuItem(
                        text = { Text("Go to URL…") },
                        leadingIcon = {
                            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        onClick = {
                            menuExpanded = false
                            onOpenGoToUrl()
                        },
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onReload, modifier = Modifier.size(34.dp)) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "Reload",
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onPrevPage, modifier = Modifier.size(34.dp)) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = "Previous page",
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(onClick = onNextPage, modifier = Modifier.size(34.dp)) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = "Next page",
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        val cleanUrl = currentUrl?.trim()?.takeIf { it.isNotEmpty() }
        val cleanTitle = pageTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanUrl != null) {
            val shortUrl = cleanUrl
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
            val summary = if (cleanTitle != null && !shortUrl.equals(cleanTitle, ignoreCase = true)) {
                "$cleanTitle · $shortUrl"
            } else {
                shortUrl
            }
            Text(
                text = summary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onOpenGoToUrl)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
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
private fun RemoteInlineKeyboardBar(
    inputFocus: RemoteInputFocus?,
    manualOpenSeq: Long,
    keyboardBarOpen: Boolean,
    onSend: (text: String, submitEnter: Boolean) -> Unit,
    onBackspace: () -> Unit,
    onClose: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var showPassword by remember(inputFocus?.seq) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    val normalizedType = inputFocus?.inputType?.trim()?.lowercase().orEmpty()
    val isPassword = normalizedType == "password"
    val keyboardType = when (normalizedType) {
        "email" -> KeyboardType.Email
        "password" -> KeyboardType.Password
        "number", "tel" -> KeyboardType.Number
        "url" -> KeyboardType.Uri
        else -> KeyboardType.Text
    }
    val hintText = inputFocus?.placeholder?.takeIf { it.isNotBlank() } ?: when (normalizedType) {
        "email" -> "Email address"
        "password" -> "Password"
        "number", "tel" -> "Enter number"
        "url" -> "Enter URL"
        "search" -> "Search…"
        else -> "Type into focused remote field…"
    }
    val headerLabel = when (normalizedType) {
        "email" -> "Email input"
        "password" -> "Password input"
        "number", "tel" -> "Number input"
        "url" -> "URL input"
        "search" -> "Search input"
        else -> "Remote keyboard"
    }

    LaunchedEffect(inputFocus?.seq, manualOpenSeq, keyboardBarOpen) {
        if (keyboardBarOpen) {
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
            keyboardController?.show()
        }
    }

    fun submitText(submitEnter: Boolean) {
        if (text.isEmpty() && !submitEnter) return
        onSend(text, submitEnter)
        text = ""
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        tonalElevation = 4.dp,
        shadowElevation = 2.dp,
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = headerLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Close keyboard",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = {
                    Text(
                        hintText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                visualTransformation = if (isPassword && !showPassword) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                trailingIcon = if (isPassword) {
                    {
                        TextButton(
                            onClick = { showPassword = !showPassword },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text(
                                if (showPassword) "Hide" else "Show",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = keyboardType,
                    imeAction = ImeAction.Send,
                    autoCorrectEnabled = !isPassword && normalizedType != "email" && normalizedType != "url",
                ),
                keyboardActions = KeyboardActions(
                    onSend = { submitText(submitEnter = false) },
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = { submitText(submitEnter = false) },
                    enabled = text.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("Send")
                }
                Button(
                    onClick = { submitText(submitEnter = true) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("Send & Enter ↵")
                }
                OutlinedButton(
                    onClick = onBackspace,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("⌫")
                }
            }
        }
    }
}

@Composable
private fun GoToUrlDialog(
    initialUrl: String,
    onNavigate: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var url by remember(initialUrl) { mutableStateOf(initialUrl) }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        val normalized = RemoteReaderProtocol.normalizeUserUrl(url)
        if (normalized == null) {
            error = "Enter a valid http:// or https:// address"
        } else {
            onNavigate(normalized)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Go to URL") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Open any web reader or page on your CarrelCast server.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        error = null
                    },
                    label = { Text("Web address") },
                    placeholder = { Text("https://...") },
                    isError = error != null,
                    supportingText = error?.let { msg -> { Text(msg) } },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(onClick = { submit() }, enabled = url.trim().isNotEmpty()) {
                Text("Open")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun StartCaptureDialog(
    hasDevicePubKey: Boolean,
    defaultTurnMethod: String,
    onStart: (title: String?, author: String?, paceMs: Int, maxPages: Int, turnMethod: String, renderMode: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var turnMethod by remember(defaultTurnMethod) { mutableStateOf(defaultTurnMethod) }
    var renderMode by remember { mutableStateOf(RemoteReaderProtocol.RENDER_MODE_TEXT) }
    var maxPagesText by remember { mutableStateOf("500") }
    var paceMsText by remember { mutableStateOf("900") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Capture book for reader") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (hasDevicePubKey) {
                        "Open the book to the starting page first. CarrelCast will encrypt the captured pages with BCE1 for your paired reader and sync book.bce automatically."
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = turnMethod == RemoteReaderProtocol.TURN_ARROW_RIGHT,
                        onClick = { turnMethod = RemoteReaderProtocol.TURN_ARROW_RIGHT },
                        label = { Text("Arrow key (web reader)") },
                    )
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

/**
 * Full-screen CarrelCast Remote Auth & Admin surface opened from the top-bar `More` menu
 * or from the Store's "Open CarrelCast to sign in" action.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CarrelCastAdminModal(
    vm: MainViewModel,
    state: UiState,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val title = state.activeCarrelCastSource?.name?.ifBlank { "CarrelCast" } ?: "CarrelCast"
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close CarrelCast")
                        }
                    },
                    title = {
                        Text(
                            title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    actions = {
                        TextButton(
                            onClick = { vm.syncCarrelCastCatalog() },
                            enabled = !state.remote.catalogSyncing,
                        ) {
                            if (state.remote.catalogSyncing) {
                                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text("Sync to Store")
                        }
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Default.Settings, contentDescription = "CarrelCast source settings")
                        }
                    },
                )
            },
        ) { pad ->
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .consumeWindowInsets(pad)
                    .imePadding()
            ) {
                RemoteReaderScreen(
                    vm = vm,
                    state = state,
                    onOpenSettings = onOpenSettings,
                )
            }
        }
    }
}

/**
 * Store view for a configured CarrelCast source: displays books from `GET /api/catalog`,
 * supports pull-to-refresh (`POST /api/catalog/sync`), one-tap `POST /api/catalog/{bookId}/prepare`
 * with paired reader encryption + BLE auto-mirror, and quick access to the CarrelCast Remote Auth
 * screen when the catalog is empty or needs re-authentication.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CarrelCastStorePane(
    vm: MainViewModel,
    state: UiState,
    sourceId: String = UiState.LEGACY_CARRELCAST_SOURCE_ID,
    cwaLinkFor: (CarrelCastCatalogBook) -> SourceBookLink? = { null },
    otherSourcesFor: (CarrelCastCatalogBook) -> List<String> = { emptyList() },
    onLinkToCwa: (CarrelCastCatalogBook) -> Unit = {},
    onOpenCarrelCastAdmin: () -> Unit,
    onOpenSources: () -> Unit,
) {
    val remote = state.remote
    val activeSource = state.activeStoreCarrelCastSource
    var filter by remember(state.activeStoreSourceId) { mutableStateOf("") }
    var readerModalBook by remember(state.activeStoreSourceId) { mutableStateOf<CarrelCastCatalogBook?>(null) }

    LaunchedEffect(state.activeStoreSourceId) {
        if (activeSource != null && remote.catalogBooks.isEmpty() && !remote.catalogLoading) {
            vm.loadCarrelCastCatalog(sync = false)
        }
    }

    val filteredBooks = remember(remote.catalogBooks, filter, state.sourceBookLinks, state.cwaCatalogBooks) {
        val q = filter.trim().lowercase()
        if (q.isEmpty()) {
            remote.catalogBooks
        } else {
            remote.catalogBooks.filter { book ->
                val aug = SourceBookLinkStore.augmentCarrelCast(book, cwaLinkFor(book))
                q in book.title.lowercase() ||
                    q in book.author.lowercase() ||
                    q in aug.title.lowercase() ||
                    q in aug.author.lowercase() ||
                    q in aug.seriesLabel.lowercase() ||
                    q in book.site.lowercase()
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = filter,
                onValueChange = { filter = it },
                singleLine = true,
                placeholder = { Text("Filter ${activeSource?.name ?: "CarrelCast"} books") },
                trailingIcon = if (filter.isNotEmpty()) {
                    {
                        IconButton(onClick = { filter = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear filter")
                        }
                    }
                } else null,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = onOpenCarrelCastAdmin,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            ) { Text("Remote") }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    activeSource?.name ?: "CarrelCast",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = buildList {
                    remote.catalogCurrentSite?.takeIf { it.isNotBlank() }?.let { add(it) }
                    remote.catalogLastSyncedAt?.takeIf { it.isNotBlank() }?.let { add("Synced $it") }
                }.joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TextButton(
                onClick = { vm.syncCarrelCastCatalog() },
                enabled = !remote.catalogSyncing && !remote.catalogLoading,
            ) {
                Text(if (remote.catalogSyncing) "Syncing…" else "Sync Library")
            }
        }

        if (remote.catalogLoading || remote.catalogSyncing) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        val activeJob = remote.jobs.firstOrNull { it.isServerActive || it.pulling }
        if (activeJob != null) {
            CarrelCastActiveCaptureBanner(
                job = activeJob,
                readerConnected = state.connected && state.authorized,
                supportsBceBook = state.readerSupportsBceV1,
                onPause = { vm.pauseRemoteCapture(activeJob.jobId) },
                onResume = { vm.resumeRemoteCapture(activeJob.jobId) },
                onStop = { vm.stopRemoteCapture(activeJob.jobId) },
            )
        }

        PullToRefreshBox(
            isRefreshing = remote.catalogSyncing,
            onRefresh = { vm.syncCarrelCastCatalog() },
            modifier = Modifier.fillMaxSize(),
        ) {
            if (remote.catalogError != null && remote.catalogBooks.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        remote.catalogError,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.loadCarrelCastCatalog(sync = false) }) { Text("Retry") }
                        OutlinedButton(onClick = onOpenCarrelCastAdmin) { Text("Open CarrelCast") }
                        TextButton(onClick = onOpenSources) { Text("Settings") }
                    }
                }
            } else if (remote.catalogBooks.isEmpty() && !remote.catalogLoading && !remote.catalogSyncing) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                "No books in CarrelCast catalog yet",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                "Open CarrelCast to sign in to a reader site and view your library, then tap Sync Library to populate your books right here in Store.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                onClick = onOpenCarrelCastAdmin,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Open CarrelCast to sign in")
                            }
                            OutlinedButton(
                                onClick = { vm.syncCarrelCastCatalog() },
                                enabled = !remote.catalogSyncing,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Sync Library")
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 80.dp),
                ) {
                    if (remote.catalogError != null) {
                        item {
                            Text(
                                remote.catalogError,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    }
                    items(filteredBooks, key = { "${it.site}:${it.id}" }) { book ->
                        val cachedJob = book.jobId?.let { jid ->
                            remote.jobs.firstOrNull { it.jobId == jid }
                        }
                        val cwaLink = cwaLinkFor(book)
                        val augmented = SourceBookLinkStore.augmentCarrelCast(book, cwaLink)
                        CarrelCastCatalogBookRow(
                            book = book,
                            augmented = augmented,
                            cwaConfigured = state.config.serverConfigured,
                            cachedJob = cachedJob,
                            preparing = book.id in remote.preparingBookIds,
                            readerConnected = state.connected && state.authorized,
                            alsoInSources = otherSourcesFor(book),
                            loadCover = {
                                vm.loadAugmentedCover(
                                    cwaCoverUrl = augmented.cwaCoverUrl,
                                    sourceCoverUrl = augmented.sourceCoverUrl,
                                    useCarrelCastClient = true,
                                )
                            },
                            onOpenBook = {
                                readerModalBook = book
                                vm.openCarrelCastBook(book)
                            },
                            onLinkToCwa = { onLinkToCwa(book) },
                            onPrepare = { vm.prepareCarrelCastCatalogBook(book) },
                            onPullCached = { jid -> vm.pullRemoteJob(jid) },
                            onSendBce = { jid -> vm.sendCachedBceToReader(jid) },
                            onStopCapture = { jid -> vm.stopRemoteCapture(jid) },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    readerModalBook?.let { selectedBook ->
        val selectedLink = cwaLinkFor(selectedBook)
        CarrelCastBookReaderModal(
            book = selectedBook,
            sourceId = sourceId,
            augmented = SourceBookLinkStore.augmentCarrelCast(selectedBook, selectedLink),
            vm = vm,
            state = state,
            onLinkToCwa = { onLinkToCwa(selectedBook) },
            onUnlinkFromCwa = if (selectedLink != null && !selectedLink.autoMatched) {
                { vm.unlinkSourceBookFromCwa(sourceId, selectedBook.id) }
            } else null,
            onDismiss = { readerModalBook = null },
        )
    }
}

@Composable
private fun CarrelCastActiveCaptureBanner(
    job: RemoteCachedJobState,
    readerConnected: Boolean,
    supportsBceBook: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        job.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val stageText = when {
                        job.paused -> "Capture paused · ${job.serverPages} pages"
                        !job.complete -> if (job.serverPages > 0) {
                            "Capturing pages on CarrelCast (${job.serverPages} pages)…"
                        } else {
                            "Starting capture on CarrelCast…"
                        }
                        job.pulling -> "Downloading encrypted book (.bce) to phone…"
                        else -> "Syncing ${job.serverPages} pages…"
                    }
                    Text(
                        stageText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!job.complete) {
                        if (job.paused) {
                            TextButton(
                                onClick = onResume,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text("Resume") }
                        } else {
                            TextButton(
                                onClick = onPause,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text("Pause") }
                        }
                        TextButton(
                            onClick = onStop,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("Stop") }
                    }
                }
            }

            if (!job.paused) {
                if (!job.encrypted && job.serverPages > 0 && job.phoneCachedPages > 0 && job.phoneCachedPages < job.serverPages) {
                    LinearProgressIndicator(
                        progress = { (job.phoneCachedPages.toFloat() / job.serverPages.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            val deliveryHint = when {
                !job.error.isNullOrBlank() -> job.error
                readerConnected && supportsBceBook ->
                    "Will transfer automatically to your connected reader when capture finishes."
                readerConnected ->
                    "Update reader firmware (More → Updates) for encrypted .bce transfer."
                else ->
                    "Will cache on your phone and transfer when your reader connects."
            }
            Text(
                deliveryHint,
                style = MaterialTheme.typography.labelSmall,
                color = if (!job.error.isNullOrBlank()) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CarrelCastCatalogBookRow(
    book: CarrelCastCatalogBook,
    augmented: AugmentedBookMetadata = SourceBookLinkStore.augmentCarrelCast(book, null),
    cwaConfigured: Boolean = false,
    cachedJob: RemoteCachedJobState?,
    preparing: Boolean,
    readerConnected: Boolean,
    alsoInSources: List<String> = emptyList(),
    loadCover: suspend () -> Bitmap?,
    onOpenBook: () -> Unit,
    onLinkToCwa: () -> Unit = {},
    onPrepare: () -> Unit,
    onPullCached: (String) -> Unit,
    onSendBce: (String) -> Unit,
    onStopCapture: (String) -> Unit,
) {
    val cover by produceState<Bitmap?>(
        initialValue = null,
        key1 = augmented.cwaCoverUrl,
        key2 = augmented.sourceCoverUrl,
    ) {
        value = if (!augmented.cwaCoverUrl.isNullOrBlank() || !augmented.sourceCoverUrl.isNullOrBlank()) {
            loadCover()
        } else {
            null
        }
    }

    val effectiveJobId = cachedJob?.jobId ?: book.jobId
    val pagesCaptured = maxOf(book.pagesCaptured, cachedJob?.serverPages ?: 0)
    val isCapturing = preparing ||
        (cachedJob?.isServerActive == true && !cachedJob.paused) ||
        book.status.equals("capturing", ignoreCase = true) ||
        book.status.equals("preparing", ignoreCase = true) ||
        book.status.equals("running", ignoreCase = true) ||
        book.status.equals("queued", ignoreCase = true)
    val isPaused = cachedJob?.paused == true && !cachedJob.complete
    val isPulling = cachedJob?.pulling == true && !isCapturing
    val isOnReader = cachedJob?.bceSentToReader == true ||
        (cachedJob != null && cachedJob.complete && cachedJob.phoneCachedPages > 0 &&
            cachedJob.readerSentPages >= cachedJob.phoneCachedPages)
    val isOnPhone = !isOnReader && cachedJob?.hasBceBook == true
    val isCapturedOnServer = !isOnReader && !isOnPhone && effectiveJobId != null &&
        (book.complete || cachedJob?.complete == true)

    val statusText = when {
        isOnReader -> if (pagesCaptured > 0) "On reader ✓ ($pagesCaptured pages)" else "On reader ✓"
        isCapturing -> if (pagesCaptured > 0) "Capturing $pagesCaptured pages…" else "Capturing…"
        isPaused -> "Capture paused ($pagesCaptured pages)"
        isPulling -> "Downloading encrypted book…"
        isOnPhone -> {
            val kb = ((cachedJob?.bceSizeBytes ?: 0L) / 1024L).coerceAtLeast(1L)
            if (pagesCaptured > 0) "On phone ($pagesCaptured pages · $kb KB)" else "On phone ($kb KB)"
        }
        isCapturedOnServer -> if (pagesCaptured > 0) "Captured on server ($pagesCaptured pages)" else "Captured on server"
        else -> "Available"
    }
    val statusColor = when {
        isOnReader -> STATUS_GREEN
        isCapturing || isPulling || isOnPhone -> MaterialTheme.colorScheme.primary
        isPaused -> STATUS_AMBER
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenBook)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(width = 46.dp, height = 68.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(EINK_PAPER)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (cover != null) {
                    Image(
                        bitmap = cover!!.asImageBitmap(),
                        contentDescription = augmented.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        augmented.title.take(2).uppercase(),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.DarkGray,
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    augmented.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val authorLine = listOfNotNull(
                    augmented.author.takeIf { it.isNotBlank() },
                    augmented.seriesLabel.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                if (authorLine.isNotBlank()) {
                    Text(
                        authorLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (book.site.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        ) {
                            Text(
                                book.site,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                maxLines = 1,
                            )
                        }
                    }
                    if (alsoInSources.isNotEmpty()) {
                        CrossSourceBadge(
                            sources = alsoInSources,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                    if (cwaConfigured) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = if (augmented.isManuallyLinked) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier
                                .align(Alignment.CenterVertically)
                                .clip(RoundedCornerShape(4.dp))
                                .clickable(onClick = onLinkToCwa),
                        ) {
                            Text(
                                text = when {
                                    augmented.isManuallyLinked -> "CWA Linked"
                                    augmented.isCwaAugmented -> "CWA Matched"
                                    else -> "+ Link CWA"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (augmented.isManuallyLinked) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                maxLines = 1,
                            )
                        }
                    }
                    Text(
                        statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
                val note = cachedJob?.error?.takeIf { it.isNotBlank() }
                    ?: cachedJob?.readerSyncNote?.takeIf { it.isNotBlank() && !isOnReader }
                if (note != null) {
                    Text(
                        note,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (!cachedJob?.error.isNullOrBlank()) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            when {
                isCapturing -> {
                    if (effectiveJobId != null) {
                        OutlinedButton(
                            onClick = { onStopCapture(effectiveJobId) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text("Stop")
                        }
                    } else {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                }
                isPulling -> {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                isOnPhone || isOnReader -> {
                    val jid = effectiveJobId
                    if (jid != null) {
                        FilledTonalButton(
                            onClick = { onSendBce(jid) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(if (isOnReader) "Resend" else "Send to Reader")
                        }
                    }
                }
                isCapturedOnServer && effectiveJobId != null -> {
                    FilledTonalButton(
                        onClick = { onPullCached(effectiveJobId) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(if (readerConnected) "Send to Reader" else "Download")
                    }
                }
                else -> {
                    FilledTonalButton(
                        onClick = onPrepare,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(if (readerConnected) "Send to Reader" else "Capture")
                    }
                }
            }
        }

        if (isCapturing || isPulling) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * Dedicated full-screen CarrelCast Book Reader modal launched when tapping a book row in
 * [CarrelCastStorePane]. The reading canvas fills the entire window below the compact top
 * menu bar and mirrors the X4 Pro 4×4 tap-zone grid (left column = Prev, right/center = Next,
 * top-center = top menu, bottom-center = Reader Options sheet with Text Size, Preview on
 * Reader, and Send to Reader).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CarrelCastBookReaderModal(
    book: CarrelCastCatalogBook,
    sourceId: String = UiState.LEGACY_CARRELCAST_SOURCE_ID,
    augmented: AugmentedBookMetadata = SourceBookLinkStore.augmentCarrelCast(book, null),
    vm: MainViewModel,
    state: UiState,
    onLinkToCwa: () -> Unit = {},
    onUnlinkFromCwa: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val remote = state.remote
    val frame by vm.remoteFrame.collectAsStateWithLifecycle()
    val liveBook = remote.catalogBooks.firstOrNull { it.id == book.id } ?: book
    val displayTitle = augmented.title.ifBlank { liveBook.title }
    val cachedJob = liveBook.jobId?.let { jid ->
        remote.jobs.firstOrNull { it.jobId == jid }
    }

    var showReaderMenu by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var directTouchMode by remember { mutableStateOf(false) }
    var manualKeyboardOpen by remember { mutableStateOf(false) }
    var manualKeyboardSeq by remember { mutableLongStateOf(0L) }
    val inputFocus = remote.inputFocus
    val keyboardBarOpen = manualKeyboardOpen || (inputFocus?.focused == true)
    val keyboardController = LocalSoftwareKeyboardController.current

    val latestStreamState by rememberUpdatedState(remote.streamState)
    val handleDismiss = {
        if (latestStreamState != RemoteStreamState.PAUSED_FOR_CAPTURE) {
            vm.stopRemoteStream(pausedForCapture = false)
        }
        onDismiss()
    }

    LaunchedEffect(keyboardBarOpen) {
        if (!keyboardBarOpen) {
            keyboardController?.hide()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (latestStreamState != RemoteStreamState.PAUSED_FOR_CAPTURE) {
                vm.stopRemoteStream(pausedForCapture = false)
            }
        }
    }

    val effectiveJobId = cachedJob?.jobId ?: liveBook.jobId
    val preparing = liveBook.id in remote.preparingBookIds
    val pagesCaptured = maxOf(liveBook.pagesCaptured, cachedJob?.serverPages ?: 0)
    val isCapturing = preparing ||
        (cachedJob?.isServerActive == true && !cachedJob.paused) ||
        liveBook.status.equals("capturing", ignoreCase = true) ||
        liveBook.status.equals("preparing", ignoreCase = true) ||
        liveBook.status.equals("running", ignoreCase = true) ||
        liveBook.status.equals("queued", ignoreCase = true)
    val isPulling = cachedJob?.pulling == true && !isCapturing
    val isOnReader = cachedJob?.bceSentToReader == true ||
        (cachedJob != null && cachedJob.complete && cachedJob.phoneCachedPages > 0 &&
            cachedJob.readerSentPages >= cachedJob.phoneCachedPages)
    val isOnPhone = !isOnReader && cachedJob?.hasBceBook == true
    val isCapturedOnServer = !isOnReader && !isOnPhone && effectiveJobId != null &&
        (liveBook.complete || cachedJob?.complete == true)
    val isReadyOnPhone = isOnPhone || isCapturedOnServer
    val readerConnected = state.connected && state.authorized

    val sendToReaderLabel = when {
        isCapturing -> if (pagesCaptured > 0) "Capturing ($pagesCaptured)…" else "Capturing…"
        isPulling -> "Downloading…"
        isOnPhone || isOnReader -> if (isOnReader) "Resend to Reader" else "Send to Reader"
        isCapturedOnServer -> if (readerConnected) "Send to Reader" else "Download"
        else -> if (readerConnected) "Send to Reader" else "Capture"
    }
    val triggerSendToReader: () -> Unit = {
        when {
            isCapturing || isPulling -> Unit
            (isOnPhone || isOnReader) && effectiveJobId != null ->
                vm.sendCachedBceToReader(effectiveJobId)
            isCapturedOnServer && effectiveJobId != null ->
                vm.pullRemoteJob(effectiveJobId)
            else -> vm.prepareCarrelCastCatalogBook(liveBook)
        }
    }

    val progressSubtitle = when {
        isCapturing -> if (pagesCaptured > 0) "Capturing $pagesCaptured pages…" else "Capturing…"
        isPulling -> "Downloading encrypted book…"
        remote.sendingPreviewBmp -> "Sending preview to reader…"
        directTouchMode -> "Direct touch mode"
        augmented.seriesLabel.isNotBlank() -> augmented.seriesLabel
        else -> null
    }

    var sliderScale by remember(remote.display.fontScale) { mutableFloatStateOf(remote.display.fontScale) }
    val scalePercent = (sliderScale * 100f).roundToInt()

    Dialog(
        onDismissRequest = handleDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = handleDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close reader")
                        }
                    },
                    title = {
                        Column {
                            Text(
                                displayTitle,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (progressSubtitle != null) {
                                Text(
                                    progressSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = { showReaderMenu = true },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                "Aa",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Box {
                            IconButton(onClick = { showOverflowMenu = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = "Reader menu")
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Text Size ($scalePercent%)") },
                                    onClick = {
                                        showOverflowMenu = false
                                        showReaderMenu = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (remote.sendingPreviewBmp) "Sending preview…"
                                            else "Preview on Reader"
                                        )
                                    },
                                    enabled = state.canSendPreviewBmp && !remote.sendingPreviewBmp && frame != null,
                                    onClick = {
                                        showOverflowMenu = false
                                        vm.sendCurrentRemoteFrameAsBmp()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(sendToReaderLabel) },
                                    enabled = !isCapturing,
                                    onClick = {
                                        showOverflowMenu = false
                                        triggerSendToReader()
                                    },
                                )
                                if (state.config.serverConfigured) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (augmented.isManuallyLinked) "Change Calibre link…"
                                                else "Link to Calibre metadata…"
                                            )
                                        },
                                        onClick = {
                                            showOverflowMenu = false
                                            onLinkToCwa()
                                        },
                                    )
                                    if (onUnlinkFromCwa != null) {
                                        DropdownMenuItem(
                                            text = { Text("Unlink Calibre metadata") },
                                            onClick = {
                                                showOverflowMenu = false
                                                onUnlinkFromCwa()
                                            },
                                        )
                                    }
                                }
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text("E-Ink 1-Bit Preview") },
                                    trailingIcon = if (remote.preview1Bit) {
                                        { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                                    } else null,
                                    onClick = {
                                        showOverflowMenu = false
                                        vm.setRemotePreview1Bit(!remote.preview1Bit)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Direct Page Touch") },
                                    trailingIcon = if (directTouchMode) {
                                        { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                                    } else null,
                                    onClick = {
                                        showOverflowMenu = false
                                        directTouchMode = !directTouchMode
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(if (keyboardBarOpen) "Hide Keyboard" else "Keyboard") },
                                    onClick = {
                                        showOverflowMenu = false
                                        if (keyboardBarOpen) {
                                            manualKeyboardOpen = false
                                            vm.clearRemoteInputFocus()
                                            keyboardController?.hide()
                                        } else {
                                            manualKeyboardOpen = true
                                            manualKeyboardSeq++
                                        }
                                    },
                                )
                                if (remote.streamState == RemoteStreamState.ERROR ||
                                    remote.streamState == RemoteStreamState.DISCONNECTED
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Reconnect") },
                                        onClick = {
                                            showOverflowMenu = false
                                            vm.startRemoteStream()
                                        },
                                    )
                                }
                            }
                        }
                    },
                )
            },
        ) { pad ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .consumeWindowInsets(pad)
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                CarrelCastFullScreenViewport(
                    frame = frame,
                    display = remote.display,
                    streamState = remote.streamState,
                    preview1Bit = remote.preview1Bit,
                    directTouchMode = directTouchMode,
                    onTapZone = { action ->
                        when (action) {
                            X4ReaderTapAction.PREV_PAGE ->
                                vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_VOL_UP))
                            X4ReaderTapAction.NEXT_PAGE ->
                                vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_VOL_DOWN))
                            X4ReaderTapAction.TOP_MENU ->
                                showOverflowMenu = true
                            X4ReaderTapAction.READER_MENU ->
                                showReaderMenu = true
                        }
                    },
                    onDirectInput = { vm.sendRemoteInput(it) },
                    onResumePreview = { vm.startRemoteStream() },
                    modifier = Modifier.fillMaxSize(),
                )

                if (isCapturing || isPulling || remote.sendingPreviewBmp) {
                    Surface(
                        tonalElevation = 4.dp,
                        shadowElevation = 2.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = when {
                                        isCapturing -> if (pagesCaptured > 0) {
                                            "Capturing pages ($pagesCaptured)…"
                                        } else {
                                            "Starting capture…"
                                        }
                                        isPulling -> "Downloading encrypted book (.bce)…"
                                        else -> "Sending preview to reader…"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isCapturing && effectiveJobId != null) {
                                    TextButton(
                                        onClick = { vm.stopRemoteCapture(effectiveJobId) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) { Text("Stop") }
                                }
                            }
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }

                if (directTouchMode && !isCapturing && !isPulling) {
                    FilledTonalButton(
                        onClick = { directTouchMode = false },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 8.dp),
                    ) {
                        Text("Direct touch · Tap for X4 zones", style = MaterialTheme.typography.labelSmall)
                    }
                }

                if (keyboardBarOpen) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        RemoteInlineKeyboardBar(
                            inputFocus = inputFocus,
                            manualOpenSeq = manualKeyboardSeq,
                            keyboardBarOpen = keyboardBarOpen,
                            onSend = { text, submitEnter -> vm.sendRemoteText(text, submitEnter) },
                            onBackspace = { vm.sendRemoteInput(RemoteInput.Key(RemoteReaderProtocol.KEYCODE_BACKSPACE)) },
                            onClose = {
                                manualKeyboardOpen = false
                                vm.clearRemoteInputFocus()
                                keyboardController?.hide()
                            },
                        )
                    }
                }
            }
        }

        if (showReaderMenu) {
            ModalBottomSheet(
                onDismissRequest = { showReaderMenu = false },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Text Size ($scalePercent%)", style = MaterialTheme.typography.titleMedium)
                        TextButton(
                            onClick = { vm.setRemoteTextSize(action = "reset") },
                            enabled = !remote.busy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) { Text("Reset") }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { vm.setRemoteTextSize(action = "smaller") },
                            enabled = !remote.busy && remote.display.fontScale > RemoteReaderProtocol.MIN_FONT_SCALE,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text("A-", fontWeight = FontWeight.Bold) }

                        Slider(
                            value = sliderScale,
                            onValueChange = { sliderScale = RemoteReaderProtocol.clampFontScale(it) },
                            onValueChangeFinished = { vm.setRemoteTextSize(fontScale = sliderScale) },
                            valueRange = RemoteReaderProtocol.MIN_FONT_SCALE..RemoteReaderProtocol.MAX_FONT_SCALE,
                            steps = 12,
                            enabled = !remote.busy,
                            modifier = Modifier.weight(1f),
                        )

                        OutlinedButton(
                            onClick = { vm.setRemoteTextSize(action = "larger") },
                            enabled = !remote.busy && remote.display.fontScale < RemoteReaderProtocol.MAX_FONT_SCALE,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text("A+", fontWeight = FontWeight.Bold) }
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("E-Ink 1-Bit Preview", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Preview crisp 1-bit contrast as shown on e-ink",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = remote.preview1Bit,
                            onCheckedChange = { vm.setRemotePreview1Bit(it) },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Direct Page Touch", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                if (directTouchMode) "Taps pass directly to the web page"
                                else "X4 tap zones: Left = Prev · Center/Right = Next · Bottom = Menu",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = directTouchMode,
                            onCheckedChange = { directTouchMode = it },
                        )
                    }

                    HorizontalDivider()

                    if (!state.canSendPreviewBmp) {
                        Text(
                            "Connect your paired reader to preview on e-ink or auto-sync.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (isCapturing || isPulling || isReadyOnPhone || isOnReader) {
                        val statusLine = when {
                            isOnReader -> "Synced to reader ✓"
                            isCapturing -> if (pagesCaptured > 0) "Capturing $pagesCaptured pages…" else "Capturing…"
                            isPulling -> "Downloading encrypted book (.bce)…"
                            isOnPhone -> {
                                val kb = ((cachedJob?.bceSizeBytes ?: 0L) / 1024L).coerceAtLeast(1L)
                                "Encrypted .bce on phone ($kb KB) — ready to send"
                            }
                            isCapturedOnServer -> "Captured on CarrelCast ($pagesCaptured pages) — tap below to download & send"
                            else -> ""
                        }
                        if (statusLine.isNotEmpty()) {
                            Text(
                                statusLine,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (isOnReader) STATUS_GREEN else MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (isCapturing || isPulling) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                showReaderMenu = false
                                vm.sendCurrentRemoteFrameAsBmp()
                            },
                            enabled = state.canSendPreviewBmp && !remote.sendingPreviewBmp && frame != null,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (remote.sendingPreviewBmp) {
                                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                "Preview on Reader",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Button(
                            onClick = {
                                showReaderMenu = false
                                triggerSendToReader()
                            },
                            enabled = !isCapturing,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (isCapturing) {
                                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                sendToReaderLabel,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Full-screen reading canvas for [CarrelCastBookReaderModal]. Fills the entire available
 * reader area and dispatches taps via the mirrored X4 Pro 4×4 tap grid (or raw page touch
 * when [directTouchMode] is enabled) plus horizontal page-turn swipes.
 */
@Composable
private fun CarrelCastFullScreenViewport(
    frame: Bitmap?,
    display: RemoteDisplayConfig,
    streamState: RemoteStreamState,
    preview1Bit: Boolean,
    directTouchMode: Boolean,
    onTapZone: (X4ReaderTapAction) -> Unit,
    onDirectInput: (RemoteInput) -> Unit,
    onResumePreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val surfaceColor = if (preview1Bit) EINK_PAPER else Color.White
    val latestDisplay by rememberUpdatedState(display)
    val latestDirectTouch by rememberUpdatedState(directTouchMode)
    val latestOnTapZone by rememberUpdatedState(onTapZone)
    val latestOnDirectInput by rememberUpdatedState(onDirectInput)

    Box(
        modifier = modifier
            .background(surfaceColor)
            .pointerInput(display.width, display.height) {
                val tapSlopPx = maxOf(viewConfiguration.touchSlop * 1.5f, 36f)
                val swipeMinPx = maxOf(viewConfiguration.touchSlop * 2.5f, 64f)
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
                        if (movedDistance > tapSlopPx * 0.5f) {
                            change.consume()
                        }
                        if (!change.pressed) break
                    }

                    val vw = size.width.toFloat()
                    val vh = size.height.toFloat()
                    val disp = latestDisplay

                    if (movedDistance <= tapSlopPx) {
                        if (latestDirectTouch) {
                            val (sx, sy) = RemoteReaderProtocol.mapViewToDevice(
                                startPos.x, startPos.y, vw, vh, disp.width, disp.height
                            )
                            latestOnDirectInput(RemoteInput.Tap(sx, sy))
                        } else {
                            val zone = RemoteReaderProtocol.mapX4ReaderTapZone(
                                x = startPos.x,
                                y = startPos.y,
                                width = vw,
                                height = vh,
                            )
                            latestOnTapZone(zone)
                        }
                    } else {
                        val dx = lastPos.x - startPos.x
                        val dy = lastPos.y - startPos.y
                        if (!latestDirectTouch) {
                            // Paginated book reader mode: horizontal swipes turn pages; never
                            // send vertical scroll wheel events unless Direct Touch is enabled.
                            if (abs(dx) >= swipeMinPx && abs(dx) > abs(dy)) {
                                latestOnTapZone(
                                    if (dx < 0f) X4ReaderTapAction.NEXT_PAGE else X4ReaderTapAction.PREV_PAGE
                                )
                            }
                        } else {
                            val (sx, sy) = RemoteReaderProtocol.mapViewToDevice(
                                startPos.x, startPos.y, vw, vh, disp.width, disp.height
                            )
                            val (ex, ey) = RemoteReaderProtocol.mapViewToDevice(
                                lastPos.x, lastPos.y, vw, vh, disp.width, disp.height
                            )
                            val dur = (lastTimeMs - startTimeMs).toInt().coerceIn(100, 1200)
                            latestOnDirectInput(RemoteInput.Swipe(sx, sy, ex, ey, dur))
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) {
            Image(
                bitmap = frame.asImageBitmap(),
                contentDescription = "CarrelCast reader page",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(24.dp),
            ) {
                if (streamState == RemoteStreamState.CONNECTING) {
                    CircularProgressIndicator(Modifier.size(30.dp), strokeWidth = 2.5.dp)
                }
                Text(
                    when (streamState) {
                        RemoteStreamState.CONNECTING -> "Opening book…"
                        RemoteStreamState.PAUSED_FOR_CAPTURE -> "Capturing pages in background"
                        RemoteStreamState.ERROR -> "Unable to reach CarrelCast server"
                        else -> "Tap Reconnect to view page"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (streamState == RemoteStreamState.ERROR || streamState == RemoteStreamState.DISCONNECTED) {
                    OutlinedButton(onClick = onResumePreview) {
                        Text("Reconnect")
                    }
                }
            }
        }

        if (streamState == RemoteStreamState.PAUSED_FOR_CAPTURE) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.80f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(20.dp),
                ) {
                    Text(
                        "Preview paused while capturing pages",
                        style = MaterialTheme.typography.titleSmall,
                        textAlign = TextAlign.Center,
                    )
                    OutlinedButton(onClick = onResumePreview) {
                        Text("Resume live view")
                    }
                }
            }
        }
    }
}


