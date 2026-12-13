package dev.bluecarrel.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.bluecarrel.app.PendingLcpUnlock
import dev.bluecarrel.app.PendingOpdsAuthPrompt
import dev.bluecarrel.app.UiState
import dev.bluecarrel.app.data.*

/**
 * Compact pill denoting that a Store book is already present in one or more
 * other configured Store sources (e.g. `"In Calibre"`, `"In Calibre, Kobo +1"`).
 */
@Composable
internal fun CrossSourceBadge(
    sources: List<String>,
    modifier: Modifier = Modifier,
) {
    val label = CrossSourceBookIndex.formatOtherSourcesLabel(sources) ?: return
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

/**
 * Horizontal source switcher bar shown at the top of the Store tab whenever
 * external sources exist or CWA is not configured.
 */
@Composable
fun StoreSourceBar(
    cwaConfigured: Boolean,
    sources: List<BookSourceConfig>,
    activeSourceId: String,
    onSelectSource: (String) -> Unit,
    onOpenSources: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (cwaConfigured || sources.isEmpty()) {
            FilterChip(
                selected = activeSourceId == "cwa",
                onClick = { onSelectSource("cwa") },
                label = { Text(if (cwaConfigured) "Calibre (CWA)" else "Calibre") },
            )
        }
        for (src in sources) {
            FilterChip(
                selected = activeSourceId == src.id,
                onClick = { onSelectSource(src.id) },
                label = { Text(src.name) },
            )
        }
        AssistChip(
            onClick = onOpenSources,
            label = { Text("+ Sources") },
        )
    }
}

/**
 * Store view for non-CWA sources (Generic OPDS 1.2/2.0, Dropbox, OneDrive,
 * Google Drive, SAF local folders, and Kobo).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExternalStorePane(
    state: UiState,
    cachedFilenames: Set<String>,
    cwaLinkFor: (Book) -> SourceBookLink? = { null },
    otherSourcesFor: (Book) -> List<String> = { emptyList() },
    loadCover: suspend (String?, String?) -> Bitmap? = { _, _ -> null },
    onLinkToCwa: (Book) -> Unit = {},
    onSearch: (String) -> Unit,
    onNavigate: (String) -> Unit,
    onNavigateBack: () -> Unit,
    onRefresh: () -> Unit,
    onNextPage: (String) -> Unit,
    onDownloadBook: (Book) -> Unit,
    onAddToCwa: (Book) -> Unit,
    onOpdsSignIn: () -> Unit,
    onOpdsSignOut: () -> Unit,
    onOpenSources: () -> Unit,
) {
    var query by remember(state.activeStoreSourceId) { mutableStateOf("") }
    val activeSource = state.bookSources.firstOrNull { it.id == state.activeStoreSourceId }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.externalNavStack.size > 1) {
                TextButton(onClick = onNavigateBack) { Text("Back") }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = {
                    Text(
                        if (state.externalSearchTemplate != null) "Search ${activeSource?.name ?: "catalog"}"
                        else "Filter ${activeSource?.name ?: "books"}"
                    )
                },
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { onSearch(query) }, enabled = !state.externalLoading) {
                Text("Go")
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                state.externalFeedTitle.ifBlank { activeSource?.name ?: "Book source" },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                val isOpds = activeSource?.type == BookSourceType.OPDS
                val opdsSignedIn = isOpds && activeSource?.auth == BookSourceAuth.OPDS_OAUTH && activeSource.secret.isNotBlank()
                val canOpdsSignIn = isOpds && !opdsSignedIn && (
                    state.externalAuthDocUrl != null ||
                        activeSource?.auth == BookSourceAuth.OPDS_OAUTH ||
                        !activeSource?.authDocUrl.isNullOrBlank()
                    )
                if (canOpdsSignIn) {
                    TextButton(onClick = onOpdsSignIn, enabled = !state.externalLoading) {
                        Text("Sign in")
                    }
                } else if (opdsSignedIn) {
                    TextButton(onClick = onOpdsSignOut, enabled = !state.externalLoading) {
                        Text("Sign out")
                    }
                }
                TextButton(onClick = onRefresh, enabled = !state.externalLoading) {
                    Text("Refresh")
                }
            }
        }

        if (state.externalLoading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        state.externalError?.let { err ->
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onRefresh) { Text("Retry") }
                    TextButton(onClick = onOpenSources) { Text("Configure source") }
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 80.dp),
        ) {
            if (state.externalNav.isNotEmpty()) {
                item {
                    Text(
                        "Categories",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
                items(state.externalNav, key = { it.href }) { nav ->
                    ListItem(
                        headlineContent = { Text(nav.title, fontWeight = FontWeight.Medium) },
                        supportingContent = nav.subtitle.takeIf { it.isNotBlank() }?.let { { Text(it) } },
                        trailingContent = { Text("Open", color = MaterialTheme.colorScheme.primary) },
                        modifier = Modifier.clickable { onNavigate(nav.href) },
                    )
                    HorizontalDivider()
                }
            }

            if (state.externalBooks.isNotEmpty()) {
                item {
                    Text(
                        "Books (${state.externalBooks.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
                items(state.externalBooks, key = { "${it.sourceId}:${it.id}:${it.filename}" }) { book ->
                    val inLibrary = book.filename in cachedFilenames
                    val unsupportedDrm = book.drmLabel.startsWith("Kobo DRM") || book.drmLabel.startsWith("Adobe DRM")
                    val isBuyOnly = book.downloadUrl == null && !book.buyUrl.isNullOrBlank()
                    val alsoInSources = otherSourcesFor(book)
                    val augmented = SourceBookLinkStore.augmentExternalBook(book, cwaLinkFor(book))
                    val cover by produceState<Bitmap?>(
                        initialValue = null,
                        key1 = augmented.cwaCoverUrl,
                        key2 = augmented.sourceCoverUrl,
                    ) {
                        value = if (!augmented.cwaCoverUrl.isNullOrBlank() || !augmented.sourceCoverUrl.isNullOrBlank()) {
                            loadCover(augmented.cwaCoverUrl, augmented.sourceCoverUrl)
                        } else {
                            null
                        }
                    }
                    ListItem(
                        leadingContent = {
                            Box(
                                modifier = Modifier
                                    .size(width = 42.dp, height = 62.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xFFF3F1EA))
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
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.DarkGray,
                                    )
                                }
                            }
                        },
                        headlineContent = {
                            Text(
                                augmented.title,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (augmented.author.isNotBlank()) {
                                    Text(
                                        augmented.author,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val metaLine = buildList {
                                    if (augmented.seriesLabel.isNotBlank()) add(augmented.seriesLabel)
                                    if (augmented.asin.isNotBlank()) add("ASIN ${augmented.asin}")
                                    else if (augmented.isbn.isNotBlank()) add("ISBN ${augmented.isbn}")
                                    if (book.priceLabel.isNotBlank() && isBuyOnly) add(book.priceLabel)
                                    if (book.drmLabel.isNotBlank()) add(book.drmLabel)
                                }.joinToString(" · ")
                                if (metaLine.isNotBlank()) {
                                    Text(
                                        metaLine,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (unsupportedDrm) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.primary,
                                    )
                                }
                                if (alsoInSources.isNotEmpty() || state.config.serverConfigured) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier.padding(top = 2.dp),
                                    ) {
                                        if (alsoInSources.isNotEmpty()) {
                                            CrossSourceBadge(sources = alsoInSources)
                                        }
                                        if (state.config.serverConfigured) {
                                            Surface(
                                                shape = RoundedCornerShape(4.dp),
                                                color = if (augmented.isManuallyLinked) {
                                                    MaterialTheme.colorScheme.primaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.surfaceVariant
                                                },
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .clickable { onLinkToCwa(book) },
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
                                    }
                                }
                            }
                        },
                        trailingContent = {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (inLibrary && state.config.serverConfigured && book.isNonCwaSource && !book.isLcp) {
                                    TextButton(onClick = { onAddToCwa(book) }) { Text("Add to CWA") }
                                }
                                if (inLibrary) {
                                    Text(
                                        "In Library",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                } else {
                                    FilledTonalButton(
                                        onClick = { onDownloadBook(book) },
                                        enabled = !unsupportedDrm && (
                                            book.downloadUrl != null ||
                                                !book.buyUrl.isNullOrBlank() ||
                                                book.koboEntitlementId.isNotBlank()
                                            ),
                                    ) {
                                        Text(
                                            when {
                                                isBuyOnly -> "Buy"
                                                book.isLcp -> "Unlock"
                                                else -> "Get"
                                            }
                                        )
                                    }
                                }
                            }
                        },
                    )
                    HorizontalDivider()
                }
            } else if (!state.externalLoading && state.externalNav.isEmpty() && state.externalError == null) {
                item {
                    Text(
                        "No books found in this source yet. Tap Refresh or check the folder/feed settings.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            state.externalNextUrl?.let { next ->
                item {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        OutlinedButton(onClick = { onNextPage(next) }, enabled = !state.externalLoading) {
                            Text("Next page")
                        }
                    }
                }
            }
        }
    }
}

/**
 * Settings -> Book sources panel for configuring Generic OPDS 1.2/2.0 catalogs,
 * Cloud Folders (Dropbox, OneDrive, Google Drive, SAF), Kobo Sync, local EPUB/.lcpl
 * import, and Readium LCP test/certification support.
 */
@Composable
fun BookSourcesSettingsContent(
    state: UiState,
    focusedSourceId: String? = null,
    onAddSource: (BookSourceConfig) -> Unit,
    onRemoveSource: (String) -> Unit,
    onBrowseSource: (String) -> Unit,
    onOpenCarrelCast: (String) -> Unit,
    onTestRemoteReader: (String, String) -> Unit,
    onClearRemoteTest: () -> Unit,
    onImportLocalFile: (Uri) -> Unit,
    onConnectSafFolder: (Uri, String) -> Unit,
    onStartCloudOAuth: (BookSourceConfig) -> Unit,
) {
    val context = LocalContext.current
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportLocalFile(uri)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val label = uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/') ?: "Device folder"
            onConnectSafFolder(uri, label)
        }
    }

    var editingSourceId by remember(focusedSourceId) { mutableStateOf(focusedSourceId) }
    val editingSource = remember(editingSourceId, state.bookSources) {
        editingSourceId?.let { id -> state.bookSources.firstOrNull { it.id == id } }
    }

    var addType by remember { mutableStateOf(editingSource?.type ?: BookSourceType.OPDS) }
    var name by remember { mutableStateOf(editingSource?.name.orEmpty()) }
    var url by remember { mutableStateOf(editingSource?.url.orEmpty()) }
    var auth by remember { mutableStateOf(editingSource?.auth ?: BookSourceAuth.NONE) }
    var username by remember { mutableStateOf(editingSource?.username.orEmpty()) }
    var secret by remember { mutableStateOf(editingSource?.secret.orEmpty()) }
    var refreshToken by remember { mutableStateOf(editingSource?.refreshToken.orEmpty()) }
    var clientId by remember { mutableStateOf(editingSource?.clientId.orEmpty()) }
    var folderPath by remember { mutableStateOf(editingSource?.folderPath.orEmpty()) }

    LaunchedEffect(editingSource?.id) {
        val src = editingSource
        if (src != null) {
            addType = src.type
            name = src.name
            url = src.url
            auth = src.auth
            username = src.username
            secret = src.secret
            refreshToken = src.refreshToken
            clientId = src.clientId
            folderPath = src.folderPath
        }
    }

    DisposableEffect(addType) {
        onDispose {
            if (addType == BookSourceType.CARRELCAST) onClearRemoteTest()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (editingSource == null) {
            Text(
                if (state.config.serverConfigured) {
                    "Calibre-Web Automated is connected as your primary library. Any source added here " +
                        "can also be browsed, downloaded, or promoted into CWA with \"Add to CWA\"."
                } else {
                    "Standalone mode active: Bluecarrel automatically enriches metadata from Open Library / " +
                        "Google Books, writes ASIN/ISBN keys into EPUB files, and tracks kosync reading progress locally " +
                        "(and in connected cloud folders)."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Quick local actions (Send-To / Open-With also works from any Android app)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f),
                ) { Text("Import EPUB / .lcpl") }
                OutlinedButton(
                    onClick = { folderPicker.launch(null) },
                    modifier = Modifier.weight(1f),
                ) { Text("Link local folder") }
            }

            // Configured sources list
            if (state.bookSources.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Text("Connected sources", style = MaterialTheme.typography.titleMedium)
                for (src in state.bookSources) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(src.name, fontWeight = FontWeight.Medium)
                            Text(
                                buildString {
                                    append(src.type.label)
                                    if (src.url.isNotBlank()) append(" · ").append(src.url)
                                    else if (src.folderPath.isNotBlank()) append(" · ").append(src.folderPath.take(40))
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row {
                            if (src.type == BookSourceType.CARRELCAST) {
                                TextButton(onClick = { onOpenCarrelCast(src.id) }) { Text("Remote") }
                            } else {
                                TextButton(onClick = { onBrowseSource(src.id) }) { Text("Open") }
                            }
                            TextButton(onClick = { editingSourceId = src.id }) { Text("Edit") }
                            TextButton(onClick = { onRemoveSource(src.id) }) {
                                Text("Remove", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            // 1-tap OPDS presets
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("Starter OPDS catalogs (1-tap add)", style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (preset in BookSourceStore.PRESETS) {
                    val alreadyAdded = state.bookSources.any { it.url == preset.url }
                    AssistChip(
                        onClick = { if (!alreadyAdded) onAddSource(preset) },
                        enabled = !alreadyAdded,
                        label = { Text(if (alreadyAdded) "${preset.name} ✓" else "+ ${preset.name}") },
                    )
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 4.dp))
        }

        // Add or edit source header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                if (editingSource != null) "Configure ${editingSource.name}" else "Add custom source",
                style = MaterialTheme.typography.titleMedium,
            )
            if (editingSource != null) {
                Row {
                    if (editingSource.type == BookSourceType.CARRELCAST) {
                        TextButton(onClick = { onOpenCarrelCast(editingSource.id) }) { Text("Remote") }
                    } else {
                        TextButton(onClick = { onBrowseSource(editingSource.id) }) { Text("Store") }
                    }
                    TextButton(
                        onClick = {
                            editingSourceId = null
                            name = ""; url = ""; username = ""; secret = ""; refreshToken = ""; clientId = ""; folderPath = ""
                        }
                    ) { Text("All sources") }
                }
            }
        }
        if (editingSource == null) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    BookSourceType.OPDS,
                    BookSourceType.CARRELCAST,
                    BookSourceType.KOBO,
                    BookSourceType.DROPBOX,
                    BookSourceType.ONEDRIVE,
                    BookSourceType.GOOGLE_DRIVE,
                ).forEach { t ->
                    FilterChip(
                        selected = addType == t,
                        onClick = { addType = t },
                        label = {
                            Text(
                                t.label
                                    .removeSuffix(" folder")
                                    .removeSuffix(" catalog")
                                    .removeSuffix(" server")
                                    .removeSuffix(" library")
                            )
                        },
                    )
                }
            }
        }

        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Display name") },
            placeholder = { Text(addType.label) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        when (addType) {
            BookSourceType.OPDS -> {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("OPDS 1.2 or 2.0 URL (https://)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BookSourceAuth.entries.forEach { a ->
                        FilterChip(
                            selected = auth == a,
                            onClick = { auth = a },
                            label = { Text(a.label) },
                        )
                    }
                }
                if (auth == BookSourceAuth.OPDS_OAUTH) {
                    Text(
                        "Bluecarrel discovers OAuth sign-in automatically when you browse this catalog (works with eBooks.com Bookshelf, Readino, and OPDS Auth 1.0 servers).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (auth == BookSourceAuth.BASIC) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (auth == BookSourceAuth.BASIC || auth == BookSourceAuth.BEARER) {
                    OutlinedTextField(
                        value = secret,
                        onValueChange = { secret = it },
                        label = { Text(if (auth == BookSourceAuth.BEARER) "Bearer token" else "Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            BookSourceType.DROPBOX, BookSourceType.ONEDRIVE, BookSourceType.GOOGLE_DRIVE -> {
                OutlinedTextField(
                    value = folderPath,
                    onValueChange = { folderPath = it },
                    label = {
                        Text(
                            if (addType == BookSourceType.GOOGLE_DRIVE) "Google Drive folder ID (blank = root)"
                            else "Folder path (e.g. /Books)"
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = clientId,
                    onValueChange = { clientId = it },
                    label = { Text("OAuth Client ID (for PKCE sign-in)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text("Access token (optional — filled by OAuth)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Stores tiny .bluecarrel-index.json & .bluecarrel-progress.json files right inside the folder.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (clientId.isNotBlank()) {
                    OutlinedButton(
                        onClick = {
                            val draft = BookSourceConfig(
                                name = name.ifBlank { addType.label },
                                type = addType,
                                folderPath = folderPath.trim(),
                                clientId = clientId.trim(),
                                secret = secret.trim(),
                            )
                            onAddSource(draft)
                            onStartCloudOAuth(draft)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Sign in with ${addType.label.removeSuffix(" folder")} (OAuth PKCE)") }
                }
            }
            BookSourceType.KOBO -> {
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text("Kobo Access Token") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = refreshToken,
                    onValueChange = { refreshToken = it },
                    label = { Text("Kobo Refresh Token (optional)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Virtual Kobo reader sync: DRM-free & Readium LCP titles download directly; " +
                        "Kobo-DRM (KDRM) titles are badged as unsupported on X4 Pro.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(KoboClient.ACTIVATION_URL)))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Open Kobo sign-in in browser") }
            }
            BookSourceType.CARRELCAST -> {
                val urlInvalid = url.isNotBlank() && !HttpGuard.isRemoteReaderUrl(url)
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("CarrelCast URL (https:// or Tailscale/LAN http://)") },
                    placeholder = { Text("http://server.your-tailnet.ts.net:8780") },
                    isError = urlInvalid,
                    supportingText = if (urlInvalid) {
                        { Text(REMOTE_URL_REQUIRED) }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text("Bearer token (optional)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Connect a self-hosted CarrelCast server to browse your synced library in Store, " +
                        "sign in remotely from the More menu, and send device-bound .bce books to your reader.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val test = state.remote.connectionTest
                OutlinedButton(
                    onClick = { onTestRemoteReader(url, secret) },
                    enabled = !test.testing && HttpGuard.isRemoteReaderUrl(url),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (test.testing) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Testing…")
                    } else {
                        Text("Test connection")
                    }
                }
                test.detail?.let { detail ->
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = when (test.ok) {
                            true -> MaterialTheme.colorScheme.primary
                            false -> MaterialTheme.colorScheme.error
                            null -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            BookSourceType.SAF_FOLDER -> {
                if (editingSource != null) {
                    Text(
                        "Linked folder: ${editingSource.folderPath}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Button(
            onClick = {
                val existing = editingSource
                val (devId, serial) = when {
                    existing != null -> existing.deviceId to existing.serialNumber
                    addType == BookSourceType.KOBO -> KoboClient.newVirtualIdentity()
                    else -> "" to ""
                }
                val resolvedAuth = if (addType == BookSourceType.CARRELCAST) {
                    if (secret.isNotBlank()) BookSourceAuth.BEARER else BookSourceAuth.NONE
                } else auth
                val cfg = if (existing != null) {
                    existing.copy(
                        name = name.trim().ifBlank { addType.label },
                        url = url.trim().trimEnd('/'),
                        auth = resolvedAuth,
                        username = username.trim(),
                        secret = secret.trim(),
                        refreshToken = refreshToken.trim(),
                        clientId = clientId.trim(),
                        folderPath = folderPath.trim(),
                        deviceId = devId,
                        serialNumber = serial,
                    )
                } else {
                    BookSourceConfig(
                        name = name.trim().ifBlank { addType.label },
                        type = addType,
                        url = url.trim().trimEnd('/'),
                        auth = resolvedAuth,
                        username = username.trim(),
                        secret = secret.trim(),
                        refreshToken = refreshToken.trim(),
                        clientId = clientId.trim(),
                        folderPath = folderPath.trim(),
                        deviceId = devId,
                        serialNumber = serial,
                    )
                }
                onAddSource(cfg)
                if (existing == null) {
                    name = ""; url = ""; username = ""; secret = ""; refreshToken = ""; clientId = ""; folderPath = ""
                }
            },
            enabled = when (addType) {
                BookSourceType.OPDS -> HttpGuard.isHttps(url)
                BookSourceType.CARRELCAST -> HttpGuard.isRemoteReaderUrl(url)
                BookSourceType.DROPBOX, BookSourceType.ONEDRIVE, BookSourceType.GOOGLE_DRIVE ->
                    secret.isNotBlank() || clientId.isNotBlank()
                BookSourceType.KOBO -> secret.isNotBlank() || refreshToken.isNotBlank()
                BookSourceType.SAF_FOLDER -> editingSource != null && name.isNotBlank()
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (editingSource != null) "Save changes" else "Save ${addType.label}") }

        if (editingSource != null) {
            OutlinedButton(
                onClick = {
                    val removeId = editingSource.id
                    editingSourceId = null
                    name = ""; url = ""; username = ""; secret = ""; refreshToken = ""; clientId = ""; folderPath = ""
                    onRemoveSource(removeId)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Remove ${editingSource.name}", color = MaterialTheme.colorScheme.error)
            }
        }

        // Readium LCP prototype & EDRLab certification support note
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Text("Readium LCP (DRM ebooks)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Bluecarrel + X4 Pro firmware support ISO/IEC 23078-2 Readium LCP in-RAM decryption " +
                "(ready to test now with EDRLab's free public test books — no account required). " +
                "Production certification with EDRLab (€300/yr) is planned so commercial LCP stores " +
                "(eBooks.com, Readino, libraries) work seamlessly.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            onClick = {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/sponsors/jaymart1983"))
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Support Bluecarrel & LCP certification") }
    }
}

/** Prompts the user for the Readium LCP passphrase to unlock an `.lcpl` or LCP-encrypted EPUB. */
@Composable
fun LcpPassphraseDialog(
    prompt: PendingLcpUnlock,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var passphrase by remember(prompt.license.id) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unlock Readium LCP book") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(prompt.title, fontWeight = FontWeight.Medium)
                if (prompt.license.passphraseHint.isNotBlank()) {
                    Text(
                        "Hint: ${prompt.license.passphraseHint}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("Passphrase") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                prompt.error?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSubmit(passphrase) }, enabled = passphrase.isNotBlank()) {
                Text("Unlock")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Authentication for OPDS 1.0 sign-in dialog (supports OAuth browser sign-in, OAuth Password, and Basic Auth). */
@Composable
fun OpdsAuthDialog(
    prompt: PendingOpdsAuthPrompt,
    onSubmitCredentials: (username: String, password: String) -> Unit,
    onLaunchBrowserOAuth: () -> Unit,
    onDismiss: () -> Unit,
) {
    val credFlow = prompt.document.credentialFlow()
    val browserFlow = prompt.document.browserOAuthFlow()
    var username by remember(prompt.document.id) { mutableStateOf("") }
    var password by remember(prompt.document.id) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(prompt.document.title.ifBlank { "Sign in to ${prompt.sourceName}" }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (prompt.document.description.isNotBlank()) {
                    Text(
                        prompt.document.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (browserFlow != null) {
                    Button(
                        onClick = onLaunchBrowserOAuth,
                        enabled = !prompt.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Sign in in browser (OAuth)")
                    }
                }
                if (credFlow != null) {
                    if (browserFlow != null) HorizontalDivider()
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text(credFlow.loginLabel) },
                        singleLine = true,
                        enabled = !prompt.busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text(credFlow.passwordLabel) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = !prompt.busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (prompt.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                prompt.error?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            if (credFlow != null) {
                Button(
                    onClick = { onSubmitCredentials(username, password) },
                    enabled = !prompt.busy && username.isNotBlank() && password.isNotBlank(),
                ) {
                    Text("Sign in")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !prompt.busy) { Text("Cancel") }
        },
    )
}
