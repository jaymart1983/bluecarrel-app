package dev.bluecarrel.app.ui

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.bluecarrel.app.data.Book
import dev.bluecarrel.app.data.Config
import dev.bluecarrel.app.data.EpubBook
import dev.bluecarrel.app.data.PositionSyncPlanner
import dev.bluecarrel.app.data.Progress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private const val EPUB_HOST = "epub.local"
private const val EPUB_ORIGIN = "https://$EPUB_HOST/"

private val LightPaperBg = Color(0xFFFAF9F6)
private val LightPaperText = Color(0xFF1C1B1F)
private val DarkPaperBg = Color(0xFF121212)
private val DarkPaperText = Color(0xFFE0E0E0)

/**
 * Built-in EPUB reader with Light/Dark mode, text resizing, TOC navigation,
 * tap-zone page turns, and forward-only progress sync with kosync & X4 Pro.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookReaderScreen(
    book: Book,
    epubFile: File,
    initialLocal: PositionSyncPlanner.LocalAppPosition?,
    syncedProgress: Progress?,
    darkMode: Boolean,
    fontSizeSp: Int,
    lcpContentKey: ByteArray? = null,
    onToggleDarkMode: (Boolean) -> Unit,
    onFontSizeChange: (Int) -> Unit,
    onProgressChanged: (spine: Int, spineCount: Int, spineFrac: Float, overallPercent: Float, immediate: Boolean) -> Unit,
    onClose: () -> Unit,
) {
    var epub by remember(epubFile.absolutePath) { mutableStateOf<EpubBook?>(null) }
    var loadError by remember(epubFile.absolutePath) { mutableStateOf<String?>(null) }

    var spineIndex by remember(epubFile.absolutePath) { mutableIntStateOf(0) }
    var spineFrac by remember(epubFile.absolutePath) { mutableFloatStateOf(0f) }
    var pendingTargetFrac by remember(epubFile.absolutePath) { mutableFloatStateOf(0f) }
    var pendingAnchor by remember(epubFile.absolutePath) { mutableStateOf<String?>(null) }
    var chapterReloadToken by remember(epubFile.absolutePath) { mutableIntStateOf(0) }

    var showControls by remember { mutableStateOf(false) }
    var showToc by remember { mutableStateOf(false) }
    var showDisplaySheet by remember { mutableStateOf(false) }
    var forwardPrompt by remember(epubFile.absolutePath) { mutableStateOf<Progress?>(null) }
    var positionInitialized by remember(epubFile.absolutePath) { mutableStateOf(false) }

    LaunchedEffect(epubFile.absolutePath) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { EpubBook.open(epubFile, lcpContentKey = lcpContentKey) }
        }
        loaded.onSuccess { opened ->
            epub = opened
            val localSpine = initialLocal?.spine?.coerceIn(0, (opened.spineCount - 1).coerceAtLeast(0)) ?: 0
            val localFrac = initialLocal?.spineFrac?.coerceIn(0f, 1f) ?: 0f
            spineIndex = localSpine
            spineFrac = localFrac
            pendingTargetFrac = localFrac

            val localPct = initialLocal?.percent
                ?: opened.calculateProgress(localSpine, localFrac)
            val remote = syncedProgress
            if (remote != null && remote.percentage > 0f &&
                PositionSyncPlanner.quantize(remote.percentage) > PositionSyncPlanner.quantize(localPct)
            ) {
                forwardPrompt = remote
            }
            positionInitialized = true
        }.onFailure { e ->
            loadError = e.message ?: "Could not open this EPUB"
        }
    }

    var promptedSyncedPercentBp by remember(epubFile.absolutePath) { mutableIntStateOf(0) }
    LaunchedEffect(syncedProgress, positionInitialized) {
        val opened = epub ?: return@LaunchedEffect
        val remote = syncedProgress ?: return@LaunchedEffect
        if (!positionInitialized || remote.percentage <= 0f) return@LaunchedEffect
        val remoteBp = PositionSyncPlanner.quantize(remote.percentage)
        val curBp = PositionSyncPlanner.quantize(opened.calculateProgress(spineIndex, spineFrac))
        if (remoteBp > curBp && remoteBp > promptedSyncedPercentBp) {
            promptedSyncedPercentBp = remoteBp
            forwardPrompt = remote
        }
    }

    DisposableEffect(epub) {
        val current = epub
        onDispose { current?.close() }
    }

    val saveAndClose = {
        epub?.let { opened ->
            if (opened.spineCount > 0) {
                val pct = opened.calculateProgress(spineIndex, spineFrac)
                onProgressChanged(spineIndex, opened.spineCount, spineFrac, pct, true)
            }
        }
        onClose()
    }

    BackHandler {
        when {
            showToc -> showToc = false
            showDisplaySheet -> showDisplaySheet = false
            else -> saveAndClose()
        }
    }

    val colorScheme = if (darkMode) darkColorScheme() else lightColorScheme()
    val paperBg = if (darkMode) DarkPaperBg else LightPaperBg
    val paperText = if (darkMode) DarkPaperText else LightPaperText

    MaterialTheme(colorScheme = colorScheme) {
        Surface(color = paperBg, contentColor = paperText, modifier = Modifier.fillMaxSize()) {
            when {
                loadError != null -> {
                    Column(
                        Modifier.fillMaxSize().padding(32.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("Unable to open book", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        Text(loadError!!, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = onClose) { Text("Back to Library") }
                    }
                }

                epub == null || !positionInitialized -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }

                else -> {
                    val opened = epub!!
                    val overallPct = opened.calculateProgress(spineIndex, spineFrac)
                    val chapterTitle = opened.chapterTitleFor(spineIndex)

                    fun navigateTo(targetSpine: Int, targetFrac: Float, anchor: String? = null) {
                        if (opened.spineCount == 0) return
                        val clampedSpine = targetSpine.coerceIn(0, opened.spineCount - 1)
                        val clampedFrac = targetFrac.coerceIn(0f, 1f)
                        spineIndex = clampedSpine
                        spineFrac = clampedFrac
                        pendingTargetFrac = clampedFrac
                        pendingAnchor = anchor
                        chapterReloadToken++
                        val newPct = opened.calculateProgress(clampedSpine, clampedFrac)
                        onProgressChanged(clampedSpine, opened.spineCount, clampedFrac, newPct, true)
                    }

                    Box(Modifier.fillMaxSize().systemBarsPadding()) {
                        EpubChapterWebView(
                            epub = opened,
                            spineIndex = spineIndex,
                            reloadToken = chapterReloadToken,
                            targetFrac = pendingTargetFrac,
                            targetAnchor = pendingAnchor,
                            darkMode = darkMode,
                            fontSizeSp = fontSizeSp,
                            onScrollFraction = { frac ->
                                spineFrac = frac
                                val pct = opened.calculateProgress(spineIndex, frac)
                                onProgressChanged(spineIndex, opened.spineCount, frac, pct, false)
                            },
                            onToggleControls = { showControls = !showControls },
                            onPreviousChapter = {
                                if (spineIndex > 0) navigateTo(spineIndex - 1, 0.98f)
                            },
                            onNextChapter = {
                                if (spineIndex + 1 < opened.spineCount) navigateTo(spineIndex + 1, 0f)
                            },
                            onInternalLink = { zipPath, frag ->
                                val idx = opened.spineIndexForPath(zipPath)
                                if (idx >= 0) navigateTo(idx, 0f, frag)
                            },
                            modifier = Modifier.fillMaxSize(),
                        )

                        // Subtle persistent footer showing progress even when controls are hidden.
                        if (!showControls) {
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .background(paperBg.copy(alpha = 0.92f))
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    chapterTitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = paperText.copy(alpha = 0.55f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    String.format(Locale.getDefault(), "%.1f%%", overallPct * 100f),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = paperText.copy(alpha = 0.65f),
                                )
                            }
                        }

                        // Top chrome bar.
                        AnimatedVisibility(
                            visible = showControls,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier.align(Alignment.TopCenter),
                        ) {
                            Surface(tonalElevation = 4.dp, shadowElevation = 4.dp) {
                                TopAppBar(
                                    title = {
                                        Text(
                                            book.title,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    navigationIcon = {
                                        IconButton(onClick = saveAndClose) {
                                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                                        }
                                    },
                                    actions = {
                                        IconButton(onClick = { showToc = true }) {
                                            Icon(
                                                Icons.AutoMirrored.Filled.List,
                                                contentDescription = "Table of contents",
                                            )
                                        }
                                        IconButton(onClick = { showDisplaySheet = true }) {
                                            Icon(
                                                Icons.Default.Settings,
                                                contentDescription = "Display settings",
                                            )
                                        }
                                    },
                                )
                            }
                        }

                        // Bottom chrome bar.
                        AnimatedVisibility(
                            visible = showControls,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier.align(Alignment.BottomCenter),
                        ) {
                            Surface(tonalElevation = 4.dp, shadowElevation = 4.dp) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            chapterTitle,
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            String.format(Locale.getDefault(), "%.1f%%", overallPct * 100f),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        IconButton(
                                            onClick = { if (spineIndex > 0) navigateTo(spineIndex - 1, 0f) },
                                            enabled = spineIndex > 0,
                                        ) {
                                            Icon(
                                                Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                                contentDescription = "Previous chapter",
                                            )
                                        }
                                        Slider(
                                            value = overallPct,
                                            onValueChange = { targetPct ->
                                                val (sp, fr) = opened.positionForPercent(targetPct)
                                                navigateTo(sp, fr)
                                            },
                                            valueRange = 0f..1f,
                                            modifier = Modifier.weight(1f),
                                        )
                                        IconButton(
                                            onClick = {
                                                if (spineIndex + 1 < opened.spineCount) navigateTo(spineIndex + 1, 0f)
                                            },
                                            enabled = spineIndex + 1 < opened.spineCount,
                                        ) {
                                            Icon(
                                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                                contentDescription = "Next chapter",
                                            )
                                        }
                                    }
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        // Quick text-size & theme controls right on the bottom bar for 1-tap access.
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            OutlinedButton(
                                                onClick = {
                                                    onFontSizeChange((fontSizeSp - 2).coerceAtLeast(Config.MIN_READER_FONT_SP))
                                                },
                                                enabled = fontSizeSp > Config.MIN_READER_FONT_SP,
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                            ) { Text("A-") }
                                            Spacer(Modifier.width(6.dp))
                                            Text("${fontSizeSp}sp", style = MaterialTheme.typography.labelMedium)
                                            Spacer(Modifier.width(6.dp))
                                            OutlinedButton(
                                                onClick = {
                                                    onFontSizeChange((fontSizeSp + 2).coerceAtMost(Config.MAX_READER_FONT_SP))
                                                },
                                                enabled = fontSizeSp < Config.MAX_READER_FONT_SP,
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                            ) { Text("A+") }
                                        }
                                        FilterChip(
                                            selected = darkMode,
                                            onClick = { onToggleDarkMode(!darkMode) },
                                            label = { Text(if (darkMode) "Dark" else "Light") },
                                        )
                                    }
                                }
                            }
                        }

                        // Table of Contents sheet.
                        if (showToc) {
                            ModalBottomSheet(onDismissRequest = { showToc = false }) {
                                Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                                    Text(
                                        "Contents",
                                        style = MaterialTheme.typography.titleLarge,
                                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                                    )
                                    HorizontalDivider()
                                    LazyColumn(Modifier.heightIn(max = 440.dp)) {
                                        items(opened.toc) { entry ->
                                            val current = entry.spineIndex == spineIndex
                                            ListItem(
                                                headlineContent = {
                                                    Text(
                                                        entry.title,
                                                        fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                                                        color = if (current) MaterialTheme.colorScheme.primary
                                                        else MaterialTheme.colorScheme.onSurface,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.padding(start = (entry.depth * 14).dp),
                                                    )
                                                },
                                                modifier = Modifier.clickable {
                                                    showToc = false
                                                    showControls = false
                                                    navigateTo(entry.spineIndex, 0f, entry.fragment)
                                                },
                                            )
                                            HorizontalDivider()
                                        }
                                    }
                                }
                            }
                        }

                        // Display settings sheet (Light/Dark + Text size slider).
                        if (showDisplaySheet) {
                            ModalBottomSheet(onDismissRequest = { showDisplaySheet = false }) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 20.dp)
                                        .padding(bottom = 32.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    Text("Reading display", style = MaterialTheme.typography.titleLarge)
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        FilterChip(
                                            selected = !darkMode,
                                            onClick = { onToggleDarkMode(false) },
                                            label = { Text("Light mode") },
                                            modifier = Modifier.weight(1f),
                                        )
                                        FilterChip(
                                            selected = darkMode,
                                            onClick = { onToggleDarkMode(true) },
                                            label = { Text("Dark mode") },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    Column {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text("Text size", style = MaterialTheme.typography.titleSmall)
                                            Text("${fontSizeSp} sp", style = MaterialTheme.typography.bodyMedium)
                                        }
                                        Slider(
                                            value = fontSizeSp.toFloat(),
                                            onValueChange = { onFontSizeChange(it.roundToInt()) },
                                            valueRange = Config.MIN_READER_FONT_SP.toFloat()..Config.MAX_READER_FONT_SP.toFloat(),
                                            steps = ((Config.MAX_READER_FONT_SP - Config.MIN_READER_FONT_SP) / 2 - 1).coerceAtLeast(0),
                                        )
                                    }
                                }
                            }
                        }

                        // Forward-only sync prompt (never offers to go backwards).
                        forwardPrompt?.let { remote ->
                            AlertDialog(
                                onDismissRequest = { forwardPrompt = null },
                                title = { Text("Jump ahead to ${remote.percentLabel}?") },
                                text = {
                                    Text(
                                        "A more recent reading position (${remote.percentLabel}) was synced from " +
                                            "${remote.device.ifBlank { "another device" }}. Jump forward to that spot?"
                                    )
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        forwardPrompt = null
                                        val payload = remote.payloadJson()
                                        val sIdx = payload?.optInt("spine", -1) ?: -1
                                        val sCnt = payload?.optInt("spine_n", 0) ?: 0
                                        val sFrac = payload?.optDouble("spine_frac", 0.0)?.toFloat() ?: 0f
                                        if (sIdx >= 0 && sCnt == opened.spineCount && sIdx < opened.spineCount) {
                                            navigateTo(sIdx, sFrac)
                                        } else {
                                            val (sp, fr) = opened.positionForPercent(remote.percentage)
                                            navigateTo(sp, fr)
                                        }
                                    }) { Text("Jump forward") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { forwardPrompt = null }) { Text("Stay here") }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun EpubChapterWebView(
    epub: EpubBook,
    spineIndex: Int,
    reloadToken: Int,
    targetFrac: Float,
    targetAnchor: String?,
    darkMode: Boolean,
    fontSizeSp: Int,
    onScrollFraction: (Float) -> Unit,
    onToggleControls: () -> Unit,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onInternalLink: (String, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestDark by rememberUpdatedState(darkMode)
    val latestFontSize by rememberUpdatedState(fontSizeSp)
    val latestTargetFrac by rememberUpdatedState(targetFrac)
    val latestTargetAnchor by rememberUpdatedState(targetAnchor)
    val latestOnScroll by rememberUpdatedState(onScrollFraction)
    val latestOnToggle by rememberUpdatedState(onToggleControls)
    val latestOnPrev by rememberUpdatedState(onPreviousChapter)
    val latestOnNext by rememberUpdatedState(onNextChapter)
    val latestOnLink by rememberUpdatedState(onInternalLink)

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadedKey by remember { mutableStateOf("") }

    // Apply live theme and font size changes without reloading the chapter.
    LaunchedEffect(darkMode, fontSizeSp, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        wv.setBackgroundColor(if (darkMode) AndroidColor.parseColor("#121212") else AndroidColor.parseColor("#FAF9F6"))
        wv.evaluateJavascript(buildStyleJs(darkMode, fontSizeSp), null)
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                setBackgroundColor(if (latestDark) AndroidColor.parseColor("#121212") else AndroidColor.parseColor("#FAF9F6"))
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    loadWithOverviewMode = true
                    useWideViewPort = false
                    builtInZoomControls = false
                    displayZoomControls = false
                }
                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onScroll(fraction: Float) {
                            post { latestOnScroll(fraction.coerceIn(0f, 1f)) }
                        }

                        @JavascriptInterface
                        fun onTap(zone: String) {
                            post {
                                when (zone) {
                                    "center" -> latestOnToggle()
                                    "prev" -> latestOnPrev()
                                    "next" -> latestOnNext()
                                }
                            }
                        }
                    },
                    "Bluecarrel",
                )
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse {
                        val url = request.url
                        if (url.host != EPUB_HOST) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        val zipPath = url.path.orEmpty().trimStart('/')
                        val bytes = epub.readEntry(zipPath)
                            ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        val rawMime = EpubBook.mimeTypeFor(zipPath)
                        val mime = if (rawMime == "application/xhtml+xml") "text/html" else rawMime
                        val encoding = if (mime.startsWith("text/") || mime.contains("xml")) "utf-8" else null
                        return WebResourceResponse(mime, encoding, ByteArrayInputStream(bytes))
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url
                        if (url.host == EPUB_HOST) {
                            val path = url.path.orEmpty().trimStart('/')
                            val frag = url.fragment?.ifBlank { null }
                            latestOnLink(path, frag)
                            return true
                        }
                        // Block external navigations inside the reader sandbox.
                        return true
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        view.evaluateJavascript(
                            buildBootstrapJs(
                                darkMode = latestDark,
                                fontSizeSp = latestFontSize,
                                targetFrac = latestTargetFrac,
                                targetAnchor = latestTargetAnchor,
                            ),
                            null,
                        )
                    }
                }
                webViewRef = this
            }
        },
        update = { wv ->
            val item = epub.spine.getOrNull(spineIndex) ?: return@AndroidView
            val key = "$spineIndex:$reloadToken:${item.zipPath}"
            if (loadedKey != key) {
                loadedKey = key
                wv.loadUrl(EPUB_ORIGIN + Uri.encode(item.zipPath, "/"))
            }
        },
    )
}

private fun buildStyleJs(darkMode: Boolean, fontSizeSp: Int): String {
    val bg = if (darkMode) "#121212" else "#FAF9F6"
    val fg = if (darkMode) "#E0E0E0" else "#1C1B1F"
    val link = if (darkMode) "#8AB4F8" else "#1A5FB4"
    val darkOverrides = if (darkMode) {
        "body, body * { color: $fg !important; background-color: transparent !important; } " +
            "a, a * { color: $link !important; } " +
            "img, svg { opacity: 0.9; }"
    } else {
        "body { color: $fg !important; } a { color: $link !important; }"
    }
    val css = (
        "html, body { background: $bg !important; color: $fg !important; " +
            "font-size: ${fontSizeSp}px !important; line-height: 1.65 !important; " +
            "margin: 0 !important; padding: 18px 20px 64px 20px !important; " +
            "box-sizing: border-box !important; word-wrap: break-word !important; } " +
            "img, svg { max-width: 100% !important; height: auto !important; } " +
            "p { margin: 0.7em 0 !important; } " +
            darkOverrides
        ).replace("\\", "\\\\").replace("'", "\\'")
    return """
        (function() {
            var frac = 0;
            var maxBefore = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
            if (window.scrollY > 0) frac = window.scrollY / maxBefore;
            var el = document.getElementById('bluecarrel-style');
            if (!el) {
                el = document.createElement('style');
                el.id = 'bluecarrel-style';
                (document.head || document.documentElement).appendChild(el);
            }
            el.textContent = '$css';
            if (frac > 0) {
                requestAnimationFrame(function() {
                    var maxAfter = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
                    window.scrollTo(0, Math.round(frac * maxAfter));
                });
            }
        })();
    """.trimIndent()
}

private fun buildBootstrapJs(
    darkMode: Boolean,
    fontSizeSp: Int,
    targetFrac: Float,
    targetAnchor: String?,
): String {
    val safeAnchor = targetAnchor?.replace("\\", "\\\\")?.replace("'", "\\'") ?: ""
    val styleJs = buildStyleJs(darkMode, fontSizeSp)
    return """
        $styleJs
        (function() {
            if (window.__bluecarrelBound) return;
            window.__bluecarrelBound = true;
            var timer = null;
            function reportScroll() {
                var max = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
                var frac = Math.min(1, Math.max(0, window.scrollY / max));
                if (window.Bluecarrel) window.Bluecarrel.onScroll(frac);
            }
            window.addEventListener('scroll', function() {
                if (timer) clearTimeout(timer);
                timer = setTimeout(reportScroll, 180);
            }, { passive: true });

            var sx = 0, sy = 0, st = 0;
            document.addEventListener('touchstart', function(e) {
                if (e.touches.length !== 1) return;
                sx = e.touches[0].clientX;
                sy = e.touches[0].clientY;
                st = Date.now();
            }, { passive: true });
            document.addEventListener('touchend', function(e) {
                if (!e.changedTouches.length) return;
                var dx = Math.abs(e.changedTouches[0].clientX - sx);
                var dy = Math.abs(e.changedTouches[0].clientY - sy);
                if (dx > 18 || dy > 18 || Date.now() - st > 350) return;
                var target = e.target;
                while (target && target !== document.body) {
                    if (target.tagName && target.tagName.toLowerCase() === 'a') return;
                    target = target.parentNode;
                }
                var w = window.innerWidth || 1;
                var x = e.changedTouches[0].clientX / w;
                if (x < 0.25) {
                    if (window.scrollY <= 8) {
                        if (window.Bluecarrel) window.Bluecarrel.onTap('prev');
                    } else {
                        window.scrollBy({ top: -Math.round(window.innerHeight * 0.88), behavior: 'smooth' });
                    }
                } else if (x > 0.75) {
                    var atBottom = (window.scrollY + window.innerHeight) >= (document.documentElement.scrollHeight - 8);
                    if (atBottom) {
                        if (window.Bluecarrel) window.Bluecarrel.onTap('next');
                    } else {
                        window.scrollBy({ top: Math.round(window.innerHeight * 0.88), behavior: 'smooth' });
                    }
                } else {
                    if (window.Bluecarrel) window.Bluecarrel.onTap('center');
                }
            }, { passive: true });

            requestAnimationFrame(function() {
                var anchor = '$safeAnchor';
                if (anchor) {
                    var node = document.getElementById(anchor);
                    if (node) { node.scrollIntoView(); reportScroll(); return; }
                }
                var frac = ${targetFrac.coerceIn(0f, 1f)};
                if (frac > 0) {
                    var max = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
                    window.scrollTo(0, Math.round(frac * max));
                }
                reportScroll();
            });
        })();
    """.trimIndent()
}
