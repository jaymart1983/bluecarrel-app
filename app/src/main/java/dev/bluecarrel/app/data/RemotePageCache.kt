package dev.bluecarrel.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Source abstraction for pulling capture manifests, page payloads, and BCE1 books from CarrelCast. */
interface RemotePageSource {
    suspend fun getManifest(jobId: String): RemoteCaptureManifest
    suspend fun downloadPage(jobId: String, index: Int, format: String): ByteArray
    suspend fun downloadBceBook(jobId: String): ByteArray? = null
}

/** Wraps [RemoteReaderClient] as a [RemotePageSource]. */
class ClientRemotePageSource(private val client: RemoteReaderClient) : RemotePageSource {
    override suspend fun getManifest(jobId: String): RemoteCaptureManifest = client.getManifest(jobId)
    override suspend fun downloadPage(jobId: String, index: Int, format: String): ByteArray =
        client.downloadPage(jobId, index, format)
    override suspend fun downloadBceBook(jobId: String): ByteArray? =
        client.downloadBceBook(jobId)
}

/**
 * Background BLE delivery hook for cached remote/cast books (`.bce` BCE1 containers or
 * individual 1-bit remote pages).
 */
interface ReaderPageDelivery {
    sealed class DeliveryResult {
        data class Sent(val pageIndex: Int) : DeliveryResult()
        data class FirmwarePending(val reason: String) : DeliveryResult()
        data class ReaderOffline(val reason: String) : DeliveryResult()
        data class Failed(val reason: String) : DeliveryResult()
    }

    fun isReaderReady(): Boolean
    fun supportsPagePack(): Boolean
    fun supportsBceBook(): Boolean = false
    suspend fun sendPage(job: RemoteCachedJobState, pageIndex: Int, pageFile: File): DeliveryResult
    suspend fun sendBceBook(job: RemoteCachedJobState, bceFile: File, remoteFilename: String): DeliveryResult =
        DeliveryResult.FirmwarePending("Reader firmware does not advertise bce_v1 yet")
}

/** Per-job status combining server capture state, local phone cache progress, and reader delivery progress. */
data class RemoteCachedJobState(
    val jobId: String,
    val title: String,
    val serverStatus: String = "capturing",
    val width: Int = 480,
    val height: Int = 800,
    val serverPages: Int = 0,
    val phoneCachedPages: Int = 0,
    val readerSentPages: Int = 0,
    val complete: Boolean = false,
    val pulling: Boolean = false,
    val paused: Boolean = false,
    val hasThumbnail: Boolean = false,
    val hasBceBook: Boolean = false,
    val bceSentToReader: Boolean = false,
    val bceSizeBytes: Long = 0L,
    val encrypted: Boolean = false,
    val bceReadyOnServer: Boolean = false,
    val error: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val onServer: Boolean = true,
    val readerSyncNote: String? = null,
) {
    val pendingReaderPages: Int
        get() = (phoneCachedPages - readerSentPages).coerceAtLeast(0)

    val needsPhonePull: Boolean
        get() = onServer && when {
            hasBceBook -> !complete || phoneCachedPages < serverPages
            encrypted || bceReadyOnServer -> true
            else -> !complete || phoneCachedPages < serverPages
        }

    val isServerActive: Boolean
        get() = !complete && (serverStatus.equals("capturing", ignoreCase = true) ||
            serverStatus.equals("running", ignoreCase = true) ||
            serverStatus.equals("preparing", ignoreCase = true) ||
            serverStatus.equals("queued", ignoreCase = true) ||
            serverStatus.equals("paused", ignoreCase = true))

    /** Human-readable reader sync line shown in cards and progress views. */
    fun readerStatusSummary(
        readerConnected: Boolean,
        supportsPagePack: Boolean,
        supportsBceBook: Boolean = false,
    ): String {
        if (!readerSyncNote.isNullOrBlank()) return readerSyncNote
        if (hasBceBook) {
            val kb = (bceSizeBytes / 1024L).coerceAtLeast(1L)
            return when {
                bceSentToReader -> "Encrypted .bce sent to reader ($kb KB)"
                readerConnected && supportsBceBook -> "Encrypted .bce ready ($kb KB) — tap Send to Reader"
                readerConnected -> "Encrypted .bce cached ($kb KB) — update reader firmware for bce_v1"
                else -> "Encrypted .bce cached on phone ($kb KB) — sends when reader connects"
            }
        }
        if (encrypted && complete) {
            return "Captured on CarrelCast ($serverPages pages) — tap Download to fetch .bce"
        }
        return when {
            phoneCachedPages <= 0 -> "Waiting for pages…"
            readerSentPages >= phoneCachedPages && complete -> "Sent all $readerSentPages pages to reader"
            supportsPagePack && readerConnected -> "Sent $readerSentPages / $phoneCachedPages pages to reader"
            else -> "Cached on phone ($phoneCachedPages pages) — ready for reader sync"
        }
    }
}

/**
 * Phone-side local cache (`filesDir/remote_pages/<jobId>/`) and background pull/sync
 * coordinator for CarrelCast captures.
 *
 * Each job directory stores:
 *  - `state.json` — durable job metadata, cached counts, BCE1 status, and reader-sent page indices
 *  - `manifest.json` — last manifest fetched from the bridge
 *  - `thumb.png` — page 0 PNG thumbnail
 *  - `book.bce` — encrypted BCE1 container downloaded as opaque ciphertext from CarrelCast
 *  - `pages/page_000000.1bit.zlib` — compressed 1-bit monochrome pages
 */
class RemotePageCache(private val rootDir: File) {

    private val stateLock = Mutex()
    private val jobsMap = LinkedHashMap<String, RemoteCachedJobState>()
    private val sentIndicesByJob = LinkedHashMap<String, MutableSet<Int>>()
    private val pullJobs = ConcurrentHashMap<String, Job>()

    private val _jobs = MutableStateFlow<List<RemoteCachedJobState>>(emptyList())
    val jobs: StateFlow<List<RemoteCachedJobState>> = _jobs.asStateFlow()

    val hasActivePull: Boolean
        get() = pullJobs.values.any { it.isActive }

    /** Loads all locally cached jobs from disk and updates [jobs]. */
    suspend fun reloadFromDisk(): List<RemoteCachedJobState> = withContext(Dispatchers.IO) {
        val loaded = LinkedHashMap<String, RemoteCachedJobState>()
        val loadedSent = LinkedHashMap<String, MutableSet<Int>>()
        if (rootDir.isDirectory) {
            val dirs = rootDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }
                ?: emptyList()
            for (dir in dirs) {
                val (job, sent) = readJobDir(dir) ?: continue
                loaded[job.jobId] = job
                loadedSent[job.jobId] = sent
            }
        }
        stateLock.withLock {
            for ((id, diskJob) in loaded) {
                val existing = jobsMap[id]
                val activePull = pullJobs[id]?.isActive == true
                jobsMap[id] = if (existing != null) {
                    diskJob.copy(
                        pulling = activePull,
                        onServer = existing.onServer,
                        readerSyncNote = existing.readerSyncNote ?: diskJob.readerSyncNote,
                    )
                } else {
                    diskJob.copy(pulling = activePull)
                }
                sentIndicesByJob[id] = loadedSent[id] ?: mutableSetOf()
            }
            publishLocked()
            _jobs.value
        }
    }

    /** Merges the bridge's `GET /api/capture/jobs` list with local cached jobs. */
    suspend fun mergeServerJobs(serverJobs: List<RemoteCaptureJob>) = stateLock.withLock {
        val seenOnServer = HashSet<String>(serverJobs.size)
        for (sj in serverJobs) {
            seenOnServer.add(sj.jobId)
            val existing = jobsMap[sj.jobId]
            val localBce = bceFile(sj.jobId).takeIf { it.isFile && it.length() > 0L }
            val merged = if (existing != null) {
                existing.copy(
                    title = sj.title.ifBlank { existing.title },
                    serverStatus = sj.status,
                    width = sj.width,
                    height = sj.height,
                    serverPages = maxOf(sj.pagesCaptured, existing.serverPages),
                    complete = sj.complete,
                    paused = sj.status.equals("paused", ignoreCase = true),
                    hasBceBook = existing.hasBceBook || localBce != null,
                    bceSizeBytes = localBce?.length() ?: existing.bceSizeBytes,
                    encrypted = existing.encrypted || sj.encrypted,
                    bceReadyOnServer = existing.bceReadyOnServer || sj.bceReady,
                    error = sj.error,
                    onServer = true,
                    updatedAtMs = System.currentTimeMillis(),
                )
            } else {
                RemoteCachedJobState(
                    jobId = sj.jobId,
                    title = sj.title,
                    serverStatus = sj.status,
                    width = sj.width,
                    height = sj.height,
                    serverPages = sj.pagesCaptured,
                    phoneCachedPages = if (localBce != null) sj.pagesCaptured else countCachedPages(sj.jobId),
                    readerSentPages = sentIndicesByJob[sj.jobId]?.size ?: 0,
                    complete = sj.complete,
                    pulling = pullJobs[sj.jobId]?.isActive == true,
                    paused = sj.status.equals("paused", ignoreCase = true),
                    hasThumbnail = thumbnailFile(sj.jobId) != null,
                    hasBceBook = localBce != null,
                    bceSizeBytes = localBce?.length() ?: 0L,
                    encrypted = sj.encrypted,
                    bceReadyOnServer = sj.bceReady,
                    error = sj.error,
                    onServer = true,
                )
            }
            jobsMap[sj.jobId] = merged
        }
        // Any locally cached job absent from server stays visible as phone-only.
        for ((id, job) in jobsMap.entries.toList()) {
            if (id !in seenOnServer) {
                jobsMap[id] = job.copy(onServer = false)
            }
        }
        publishLocked()
    }

    /** Records a newly started capture job immediately on disk and in state. */
    suspend fun registerStartedJob(job: RemoteCaptureJob): RemoteCachedJobState {
        val state = stateLock.withLock {
            val localBce = bceFile(job.jobId).takeIf { it.isFile && it.length() > 0L }
            val current = RemoteCachedJobState(
                jobId = job.jobId,
                title = job.title,
                serverStatus = job.status,
                width = job.width,
                height = job.height,
                serverPages = job.pagesCaptured,
                phoneCachedPages = if (localBce != null) job.pagesCaptured else countCachedPages(job.jobId),
                readerSentPages = sentIndicesByJob[job.jobId]?.size ?: 0,
                complete = job.complete,
                pulling = false,
                paused = job.status.equals("paused", ignoreCase = true),
                hasThumbnail = thumbnailFile(job.jobId) != null,
                hasBceBook = localBce != null,
                bceSizeBytes = localBce?.length() ?: 0L,
                encrypted = job.encrypted,
                bceReadyOnServer = job.bceReady,
                error = job.error,
                onServer = true,
            )
            jobsMap[job.jobId] = current
            sentIndicesByJob.putIfAbsent(job.jobId, mutableSetOf())
            publishLocked()
            current
        }
        withContext(Dispatchers.IO) { persistState(state, sentIndicesOf(job.jobId)) }
        return state
    }

    /**
     * Launches (or returns existing) background pull loop for [jobId].
     * Continuously polls `getManifest(jobId)`.
     * - For BCE1-encrypted jobs (`manifest.encrypted == true`), skips plaintext `/pages/{i}`
     *   endpoints completely (which intentionally return HTTP 409) and downloads the opaque
     *   `book.bce` container once ready.
     * - For unencrypted jobs, downloads missing `1bit_zlib` pages + page 0 PNG thumbnail safely.
     * Never throws uncaught I/O errors out of the background coroutine.
     */
    fun startPull(
        scope: CoroutineScope,
        jobId: String,
        source: RemotePageSource,
        pollIntervalMs: Long = DEFAULT_POLL_MS,
        onPagesPulled: (suspend (String) -> Unit)? = null,
    ): Job {
        pullJobs[jobId]?.takeIf { it.isActive }?.let { return it }
        val launched = scope.launch(Dispatchers.IO) {
            upsertJob(
                jobId = jobId,
                create = {
                    RemoteCachedJobState(
                        jobId = jobId,
                        title = jobId,
                        serverStatus = "capturing",
                        pulling = true,
                        onServer = true,
                    )
                },
                transform = { it.copy(pulling = true, paused = false, error = null) },
            )
            var consecutiveErrors = 0
            try {
                while (isActive) {
                    val manifest = try {
                        source.getManifest(jobId).also { consecutiveErrors = 0 }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        consecutiveErrors++
                        updateJob(jobId) {
                            it.copy(
                                error = e.message ?: "Failed to poll capture manifest",
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        }
                        if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) break
                        delay((pollIntervalMs * consecutiveErrors).coerceAtMost(10_000L))
                        continue
                    }

                    runCatching { saveManifestJson(manifest) }

                    var pulledAny = false
                    var plaintextBlocked = manifest.encrypted

                    if (!plaintextBlocked) {
                        // Pull page 0 PNG thumbnail once page 0 exists (unencrypted jobs only).
                        if (manifest.pages.any { it.index == 0 } && thumbnailFile(jobId) == null) {
                            runCatching {
                                val png = source.downloadPage(jobId, 0, RemoteReaderProtocol.FORMAT_PNG)
                                if (png.isNotEmpty()) saveThumbnail(jobId, png)
                            }
                        }

                        // Pull every missing page in order (unencrypted jobs only).
                        for (page in manifest.pages) {
                            if (!isActive) break
                            val target = pageFile(jobId, page.index)
                            if (target.isFile && target.length() > 0L) continue
                            val payload = try {
                                source.downloadPage(jobId, page.index, RemoteReaderProtocol.FORMAT_1BIT_ZLIB)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                // HTTP 409 indicates an encrypted job without plaintext pages; fall through to book.bce.
                                if (e.message?.contains("409") == true) {
                                    plaintextBlocked = true
                                } else {
                                    updateJob(jobId) {
                                        it.copy(
                                            error = e.message ?: "Failed to download page ${page.index}",
                                            updatedAtMs = System.currentTimeMillis(),
                                        )
                                    }
                                }
                                break
                            }
                            if (payload.isEmpty()) continue
                            writeAtomic(target, payload)
                            pulledAny = true
                            val count = countCachedPages(jobId)
                            val updated = upsertJob(
                                jobId = jobId,
                                create = {
                                    RemoteCachedJobState(
                                        jobId = jobId,
                                        title = manifest.title.ifBlank { jobId },
                                        serverStatus = manifest.status,
                                        width = manifest.width,
                                        height = manifest.height,
                                        serverPages = maxOf(manifest.pagesCaptured, manifest.pages.size),
                                        phoneCachedPages = count,
                                        complete = manifest.complete,
                                        pulling = true,
                                        paused = manifest.status.equals("paused", ignoreCase = true),
                                        hasThumbnail = thumbnailFile(jobId) != null,
                                        encrypted = manifest.encrypted || plaintextBlocked,
                                        bceReadyOnServer = manifest.bceReady,
                                        error = manifest.error,
                                        onServer = true,
                                    )
                                },
                                transform = { cur ->
                                    cur.copy(
                                        title = manifest.title.ifBlank { cur.title },
                                        serverStatus = manifest.status,
                                        width = manifest.width,
                                        height = manifest.height,
                                        serverPages = maxOf(manifest.pagesCaptured, manifest.pages.size),
                                        phoneCachedPages = count,
                                        complete = manifest.complete,
                                        paused = manifest.status.equals("paused", ignoreCase = true),
                                        hasThumbnail = thumbnailFile(jobId) != null,
                                        encrypted = cur.encrypted || manifest.encrypted || plaintextBlocked,
                                        bceReadyOnServer = cur.bceReadyOnServer || manifest.bceReady,
                                        error = manifest.error,
                                        onServer = true,
                                        updatedAtMs = System.currentTimeMillis(),
                                    )
                                },
                            )
                            persistState(updated, sentIndicesOf(jobId))
                        }
                    }

                    val cachedCount = countCachedPages(jobId)
                    val isStoppedOrError = manifest.status.equals("stopped", ignoreCase = true) ||
                        manifest.status.equals("cancelled", ignoreCase = true) ||
                        manifest.status.equals("error", ignoreCase = true) ||
                        manifest.status.equals("failed", ignoreCase = true)
                    val isPaused = manifest.status.equals("paused", ignoreCase = true)
                    val isEncryptedJob = manifest.encrypted || plaintextBlocked

                    // Pull encrypted BCE1 book container once the server capture finishes (or stops with pages).
                    val existingBce = bceFile(jobId).takeIf { it.isFile && it.length() > 0L }
                    val prevJobState = stateLock.withLock { jobsMap[jobId] }
                    val shouldPullBce = (manifest.complete || (isStoppedOrError && manifest.pagesCaptured > 0)) &&
                        (existingBce == null || (prevJobState != null && manifest.pagesCaptured > prevJobState.phoneCachedPages))
                    var bceError: String? = null
                    if (shouldPullBce) {
                        val bceBytes = try {
                            source.downloadBceBook(jobId)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            bceError = e.message ?: "Failed to download encrypted .bce book"
                            null
                        }
                        if (bceBytes != null && bceBytes.size >= BceEncryptor.FIXED_HEADER_BYTES && hasBceMagic(bceBytes)) {
                            writeAtomic(bceFile(jobId), bceBytes)
                            pulledAny = true
                        }
                    }
                    val currentBce = bceFile(jobId).takeIf { it.isFile && it.length() > 0L }
                    val finalPages = maxOf(cachedCount, if (currentBce != null) manifest.pagesCaptured else 0)

                    val updated = upsertJob(
                        jobId = jobId,
                        create = {
                            RemoteCachedJobState(
                                jobId = jobId,
                                title = manifest.title.ifBlank { jobId },
                                serverStatus = manifest.status,
                                width = manifest.width,
                                height = manifest.height,
                                serverPages = maxOf(manifest.pagesCaptured, manifest.pages.size),
                                phoneCachedPages = finalPages,
                                complete = manifest.complete,
                                pulling = true,
                                paused = isPaused,
                                hasThumbnail = thumbnailFile(jobId) != null,
                                hasBceBook = currentBce != null,
                                bceSizeBytes = currentBce?.length() ?: 0L,
                                encrypted = isEncryptedJob,
                                bceReadyOnServer = manifest.bceReady,
                                error = bceError ?: manifest.error,
                                onServer = true,
                            )
                        },
                        transform = { cur ->
                            cur.copy(
                                title = manifest.title.ifBlank { cur.title },
                                serverStatus = manifest.status,
                                width = manifest.width,
                                height = manifest.height,
                                serverPages = maxOf(manifest.pagesCaptured, manifest.pages.size),
                                phoneCachedPages = finalPages,
                                complete = manifest.complete,
                                paused = isPaused,
                                hasThumbnail = thumbnailFile(jobId) != null,
                                hasBceBook = currentBce != null,
                                bceSentToReader = if (pulledAny && currentBce != null) false else cur.bceSentToReader,
                                bceSizeBytes = currentBce?.length() ?: cur.bceSizeBytes,
                                encrypted = cur.encrypted || isEncryptedJob,
                                bceReadyOnServer = cur.bceReadyOnServer || manifest.bceReady,
                                error = bceError ?: manifest.error,
                                onServer = true,
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        },
                    )
                    persistState(updated, sentIndicesOf(jobId))

                    if (pulledAny && onPagesPulled != null) {
                        runCatching { onPagesPulled(jobId) }
                    }

                    val allCurrentPagesCached = when {
                        currentBce != null -> true
                        isEncryptedJob -> false
                        else -> manifest.pages.all { p ->
                            val f = pageFile(jobId, p.index)
                            f.isFile && f.length() > 0L
                        }
                    }
                    if ((manifest.complete || isStoppedOrError) && (allCurrentPagesCached || bceError != null)) {
                        if (onPagesPulled != null && currentBce != null) {
                            runCatching { onPagesPulled(jobId) }
                        }
                        break
                    }
                    if (isPaused && (allCurrentPagesCached || isEncryptedJob)) {
                        break
                    }
                    delay(pollIntervalMs)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                updateJob(jobId) {
                    it.copy(
                        error = e.message ?: "Capture sync interrupted",
                        updatedAtMs = System.currentTimeMillis(),
                    )
                }
            } finally {
                pullJobs.remove(jobId)
                val finalState = updateJob(jobId) { it.copy(pulling = false) }
                if (finalState != null) {
                    runCatching { persistState(finalState, sentIndicesOf(jobId)) }
                }
            }
        }
        pullJobs[jobId] = launched
        return launched
    }

    /**
     * Registers a locally created BCE1 book inside `remote_pages/<jobId>/book.bce`
     * so it appears in the cached books list and auto-uploads to a `bce_v1`-capable reader.
     */
    suspend fun registerLocalBceBook(
        jobId: String,
        title: String,
        width: Int,
        height: Int,
        pageCount: Int,
        bceBytes: ByteArray,
        thumbnailPng: ByteArray? = null,
    ): RemoteCachedJobState = withContext(Dispatchers.IO) {
        val dir = jobDir(jobId)
        dir.mkdirs()
        val bceTarget = bceFile(jobId)
        writeAtomic(bceTarget, bceBytes)
        if (thumbnailPng != null && thumbnailPng.isNotEmpty()) {
            writeAtomic(File(dir, THUMB_FILE), thumbnailPng)
        }
        val state = stateLock.withLock {
            val created = RemoteCachedJobState(
                jobId = jobId,
                title = title.ifBlank { jobId },
                serverStatus = "complete",
                width = width,
                height = height,
                serverPages = pageCount,
                phoneCachedPages = pageCount,
                readerSentPages = 0,
                complete = true,
                pulling = false,
                paused = false,
                hasThumbnail = thumbnailFile(jobId) != null,
                hasBceBook = true,
                bceSentToReader = false,
                bceSizeBytes = bceTarget.length(),
                onServer = false,
                updatedAtMs = System.currentTimeMillis(),
            )
            jobsMap[jobId] = created
            sentIndicesByJob.putIfAbsent(jobId, mutableSetOf())
            publishLocked()
            created
        }
        persistState(state, sentIndicesOf(jobId))
        state
    }

    /** Cancels the phone's background pull loop for [jobId] without deleting cached pages. */
    suspend fun pausePull(jobId: String) {
        pullJobs.remove(jobId)?.cancel()
        val updated = updateJob(jobId) {
            it.copy(pulling = false, paused = true, serverStatus = if (it.complete) it.serverStatus else "paused")
        }
        if (updated != null) {
            withContext(Dispatchers.IO) { persistState(updated, sentIndicesOf(jobId)) }
        }
    }

    /** Stops pulling [jobId] after a user stop request. */
    suspend fun stopPull(jobId: String, serverStatus: String = "stopped") {
        pullJobs.remove(jobId)?.cancel()
        val updated = updateJob(jobId) {
            it.copy(pulling = false, paused = false, serverStatus = if (it.complete) it.serverStatus else serverStatus)
        }
        if (updated != null) {
            withContext(Dispatchers.IO) { persistState(updated, sentIndicesOf(jobId)) }
        }
    }

    /** Cancels all active background pull loops (e.g. on ViewModel teardown). */
    fun stopAllPulls() {
        for ((_, job) in pullJobs) job.cancel()
        pullJobs.clear()
    }

    /** Direct persistence helper for saving a manifest + single page payload cleanly. */
    suspend fun saveManifestAndPage(
        manifest: RemoteCaptureManifest,
        pageIndex: Int,
        pageBytes: ByteArray,
    ): RemoteCachedJobState = withContext(Dispatchers.IO) {
        saveManifestJson(manifest)
        if (pageBytes.isNotEmpty()) {
            writeAtomic(pageFile(manifest.jobId, pageIndex), pageBytes)
        }
        val count = countCachedPages(manifest.jobId)
        val bce = bceFile(manifest.jobId).takeIf { it.isFile && it.length() > 0L }
        val updated = stateLock.withLock {
            val prev = jobsMap[manifest.jobId]
            val sent = sentIndicesByJob.getOrPut(manifest.jobId) { mutableSetOf() }
            val next = RemoteCachedJobState(
                jobId = manifest.jobId,
                title = manifest.title.ifBlank { prev?.title ?: manifest.jobId },
                serverStatus = manifest.status,
                width = manifest.width,
                height = manifest.height,
                serverPages = maxOf(manifest.pagesCaptured, manifest.pages.size),
                phoneCachedPages = count,
                readerSentPages = sent.size,
                complete = manifest.complete,
                pulling = prev?.pulling ?: false,
                paused = manifest.status.equals("paused", ignoreCase = true),
                hasThumbnail = thumbnailFile(manifest.jobId) != null,
                hasBceBook = bce != null,
                bceSentToReader = prev?.bceSentToReader ?: false,
                bceSizeBytes = bce?.length() ?: (prev?.bceSizeBytes ?: 0L),
                error = manifest.error,
                onServer = true,
                readerSyncNote = prev?.readerSyncNote,
            )
            jobsMap[manifest.jobId] = next
            publishLocked()
            next
        }
        persistState(updated, sentIndicesOf(manifest.jobId))
        updated
    }

    /** Saves page 0 PNG thumbnail for [jobId]. */
    suspend fun saveThumbnail(jobId: String, pngBytes: ByteArray) = withContext(Dispatchers.IO) {
        if (pngBytes.isEmpty()) return@withContext
        val dir = jobDir(jobId)
        dir.mkdirs()
        writeAtomic(File(dir, THUMB_FILE), pngBytes)
        val updated = updateJob(jobId) { it.copy(hasThumbnail = true) }
        if (updated != null) persistState(updated, sentIndicesOf(jobId))
    }

    /** Marks a `.bce` job as unsent so the user can re-push it to the reader on demand. */
    suspend fun markBcePendingResend(jobId: String) {
        val updated = updateJob(jobId) {
            it.copy(bceSentToReader = false, readerSyncNote = null)
        }
        if (updated != null) {
            withContext(Dispatchers.IO) { persistState(updated, sentIndicesOf(jobId)) }
        }
    }

    /**
     * Evaluates the background reader push queue against [delivery].
     * Prefers uploading complete BCE1 `book.bce` files when `delivery.supportsBceBook()` is true,
     * falling back to per-page delivery when `supportsPagePack()` is available.
     * Returns the number of items (books or pages) delivered during this pass.
     */
    suspend fun flushReaderQueue(delivery: ReaderPageDelivery): Int {
        val snapshot = stateLock.withLock { jobsMap.values.toList() }
        var sentCount = 0
        for (job in snapshot) {
            val bce = bceFile(job.jobId).takeIf { it.isFile && it.length() > 0L }
            if (bce != null && !job.bceSentToReader) {
                if (!delivery.isReaderReady()) {
                    val kb = (bce.length() / 1024L).coerceAtLeast(1L)
                    updateJob(job.jobId) {
                        it.copy(readerSyncNote = "Encrypted .bce cached on phone ($kb KB) — sends when X4 Pro connects")
                    }
                    continue
                }
                if (!delivery.supportsBceBook()) {
                    val kb = (bce.length() / 1024L).coerceAtLeast(1L)
                    updateJob(job.jobId) {
                        it.copy(readerSyncNote = "Encrypted .bce cached ($kb KB) — update X4 Pro firmware for bce_v1")
                    }
                    continue
                }
                val remoteName = BceEncryptor.safeBceFilename(job.title, fallback = safeDirName(job.jobId))
                when (val res = delivery.sendBceBook(job, bce, remoteName)) {
                    is ReaderPageDelivery.DeliveryResult.Sent -> {
                        sentCount++
                        val updated = updateJob(job.jobId) {
                            it.copy(
                                hasBceBook = true,
                                bceSentToReader = true,
                                bceSizeBytes = bce.length(),
                                readerSentPages = maxOf(it.phoneCachedPages, it.serverPages),
                                readerSyncNote = "Sent to reader (/Books/$remoteName)",
                            )
                        }
                        if (updated != null) {
                            withContext(Dispatchers.IO) { persistState(updated, sentIndicesOf(job.jobId)) }
                        }
                    }
                    is ReaderPageDelivery.DeliveryResult.FirmwarePending -> {
                        updateJob(job.jobId) { it.copy(readerSyncNote = res.reason) }
                        return sentCount
                    }
                    is ReaderPageDelivery.DeliveryResult.ReaderOffline -> {
                        updateJob(job.jobId) { it.copy(readerSyncNote = res.reason) }
                        return sentCount
                    }
                    is ReaderPageDelivery.DeliveryResult.Failed -> {
                        updateJob(job.jobId) { it.copy(readerSyncNote = res.reason) }
                    }
                }
                continue
            }
            if (bce != null && job.bceSentToReader) continue

            if (job.phoneCachedPages <= 0) continue
            val pending = pendingReaderPageIndices(job.jobId)
            if (pending.isEmpty()) continue

            if (!delivery.isReaderReady()) {
                updateJob(job.jobId) {
                    it.copy(readerSyncNote = "Cached on phone (${it.phoneCachedPages} pages) — ready for reader sync")
                }
                continue
            }
            if (!delivery.supportsPagePack()) {
                updateJob(job.jobId) {
                    it.copy(readerSyncNote = "Cached on phone (${it.phoneCachedPages} pages) — ready for reader sync")
                }
                continue
            }

            for (idx in pending) {
                val file = pageFile(job.jobId, idx)
                if (!file.isFile) continue
                when (val res = delivery.sendPage(job, idx, file)) {
                    is ReaderPageDelivery.DeliveryResult.Sent -> {
                        sentCount++
                        val newSentCount = stateLock.withLock {
                            val set = sentIndicesByJob.getOrPut(job.jobId) { mutableSetOf() }
                            set.add(idx)
                            set.size
                        }
                        val updated = updateJob(job.jobId) {
                            it.copy(
                                readerSentPages = newSentCount,
                                readerSyncNote = "Sent $newSentCount / ${it.phoneCachedPages} pages to reader",
                            )
                        }
                        if (updated != null) {
                            withContext(Dispatchers.IO) { persistState(updated, sentIndicesOf(job.jobId)) }
                        }
                    }
                    is ReaderPageDelivery.DeliveryResult.FirmwarePending -> {
                        updateJob(job.jobId) { it.copy(readerSyncNote = res.reason) }
                        return sentCount
                    }
                    is ReaderPageDelivery.DeliveryResult.ReaderOffline -> {
                        updateJob(job.jobId) { it.copy(readerSyncNote = res.reason) }
                        return sentCount
                    }
                    is ReaderPageDelivery.DeliveryResult.Failed -> {
                        updateJob(job.jobId) { it.copy(readerSyncNote = res.reason) }
                        break
                    }
                }
            }
        }
        return sentCount
    }

    /** Deletes a job's local directory and removes it from memory. */
    suspend fun deleteLocalJob(jobId: String) {
        pullJobs.remove(jobId)?.cancel()
        withContext(Dispatchers.IO) {
            jobDir(jobId).deleteRecursively()
        }
        stateLock.withLock {
            jobsMap.remove(jobId)
            sentIndicesByJob.remove(jobId)
            publishLocked()
        }
    }

    fun thumbnailFile(jobId: String): File? =
        File(jobDir(jobId), THUMB_FILE).takeIf { it.isFile && it.length() > 0L }

    fun bceFile(jobId: String): File =
        File(jobDir(jobId), BCE_FILE)

    fun pageFile(jobId: String, index: Int): File =
        File(File(jobDir(jobId), PAGES_DIR), String.format(Locale.US, "page_%06d.1bit.zlib", index))

    fun cachedPageIndices(jobId: String): List<Int> {
        val dir = File(jobDir(jobId), PAGES_DIR)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.mapNotNull { f ->
                if (!f.isFile || f.length() <= 0L) return@mapNotNull null
                PAGE_FILE_REGEX.matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull()
            }
            ?.sorted()
            ?: emptyList()
    }

    suspend fun pendingReaderPageIndices(jobId: String): List<Int> {
        val cached = withContext(Dispatchers.IO) { cachedPageIndices(jobId) }
        val sent = stateLock.withLock { sentIndicesByJob[jobId]?.toSet() ?: emptySet() }
        return cached.filter { it !in sent }
    }

    fun jobDir(jobId: String): File = File(rootDir, safeDirName(jobId))

    private fun countCachedPages(jobId: String): Int = cachedPageIndices(jobId).size

    private fun hasBceMagic(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == BceEncryptor.MAGIC[0] &&
            bytes[1] == BceEncryptor.MAGIC[1] &&
            bytes[2] == BceEncryptor.MAGIC[2] &&
            bytes[3] == BceEncryptor.MAGIC[3]

    private suspend fun sentIndicesOf(jobId: String): Set<Int> =
        stateLock.withLock { sentIndicesByJob[jobId]?.toSet() ?: emptySet() }

    private suspend fun updateJob(
        jobId: String,
        transform: (RemoteCachedJobState) -> RemoteCachedJobState,
    ): RemoteCachedJobState? = stateLock.withLock {
        val cur = jobsMap[jobId] ?: return@withLock null
        val next = transform(cur)
        jobsMap[jobId] = next
        publishLocked()
        next
    }

    private suspend fun upsertJob(
        jobId: String,
        create: () -> RemoteCachedJobState,
        transform: (RemoteCachedJobState) -> RemoteCachedJobState,
    ): RemoteCachedJobState = stateLock.withLock {
        val existing = jobsMap[jobId]
        val next = if (existing != null) transform(existing) else create()
        jobsMap[jobId] = next
        sentIndicesByJob.putIfAbsent(jobId, mutableSetOf())
        publishLocked()
        next
    }

    private fun publishLocked() {
        _jobs.value = jobsMap.values.sortedWith(
            compareByDescending<RemoteCachedJobState> { it.pulling || it.isServerActive }
                .thenByDescending { it.updatedAtMs }
        )
    }

    private fun saveManifestJson(manifest: RemoteCaptureManifest) {
        val dir = jobDir(manifest.jobId)
        dir.mkdirs()
        val obj = JSONObject().apply {
            put("jobId", manifest.jobId)
            put("title", manifest.title)
            put("status", manifest.status)
            put("complete", manifest.complete)
            put("encrypted", manifest.encrypted)
            put("bceReady", manifest.bceReady)
            put("width", manifest.width)
            put("height", manifest.height)
            put("pagesCaptured", manifest.pagesCaptured)
            manifest.error?.let { put("error", it) }
            put("pages", JSONArray().apply {
                for (p in manifest.pages) {
                    put(JSONObject().apply {
                        put("index", p.index)
                        put("sha256", p.sha256)
                        put("bytes", p.bytes)
                    })
                }
            })
        }
        writeAtomic(File(dir, MANIFEST_FILE), obj.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun persistState(state: RemoteCachedJobState, sentIndices: Set<Int>) {
        val dir = jobDir(state.jobId)
        dir.mkdirs()
        val obj = JSONObject().apply {
            put("jobId", state.jobId)
            put("title", state.title)
            put("serverStatus", state.serverStatus)
            put("width", state.width)
            put("height", state.height)
            put("serverPages", state.serverPages)
            put("phoneCachedPages", state.phoneCachedPages)
            put("readerSentPages", sentIndices.size)
            put("complete", state.complete)
            put("paused", state.paused)
            put("hasBceBook", state.hasBceBook)
            put("bceSentToReader", state.bceSentToReader)
            put("bceSizeBytes", state.bceSizeBytes)
            put("encrypted", state.encrypted)
            put("bceReadyOnServer", state.bceReadyOnServer)
            put("updatedAtMs", state.updatedAtMs)
            state.error?.let { put("error", it) }
            put("sentPageIndices", JSONArray().apply {
                for (idx in sentIndices.sorted()) put(idx)
            })
        }
        writeAtomic(File(dir, STATE_FILE), obj.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun readJobDir(dir: File): Pair<RemoteCachedJobState, MutableSet<Int>>? {
        val stateFile = File(dir, STATE_FILE)
        val manifestFile = File(dir, MANIFEST_FILE)
        val stateObj = runCatching {
            if (stateFile.isFile) JSONObject(stateFile.readText(Charsets.UTF_8)) else null
        }.getOrNull()
        val manifest = runCatching {
            if (manifestFile.isFile) RemoteReaderProtocol.parseManifest(manifestFile.readText(Charsets.UTF_8))
            else null
        }.getOrNull()

        val jobId = stateObj?.optString("jobId")?.trim()?.takeIf { it.isNotEmpty() }
            ?: manifest?.jobId
            ?: return null

        val sent = mutableSetOf<Int>()
        val sentArr = stateObj?.optJSONArray("sentPageIndices")
        if (sentArr != null) {
            for (i in 0 until sentArr.length()) {
                val idx = sentArr.optInt(i, -1)
                if (idx >= 0) sent.add(idx)
            }
        }
        val bce = File(dir, BCE_FILE).takeIf { it.isFile && it.length() > 0L }
        val cachedCount = countCachedPages(jobId)
        val statePages = stateObj?.optInt("phoneCachedPages", 0) ?: 0
        val status = stateObj?.optString("serverStatus")?.takeIf { it.isNotBlank() }
            ?: manifest?.status
            ?: "cached"
        val job = RemoteCachedJobState(
            jobId = jobId,
            title = stateObj?.optString("title")?.takeIf { it.isNotBlank() }
                ?: manifest?.title
                ?: jobId,
            serverStatus = status,
            width = stateObj?.optInt("width", manifest?.width ?: 480) ?: (manifest?.width ?: 480),
            height = stateObj?.optInt("height", manifest?.height ?: 800) ?: (manifest?.height ?: 800),
            serverPages = maxOf(
                stateObj?.optInt("serverPages", 0) ?: 0,
                manifest?.pagesCaptured ?: 0,
                cachedCount,
                statePages,
            ),
            phoneCachedPages = if (bce != null) maxOf(cachedCount, statePages) else cachedCount,
            readerSentPages = sent.size,
            complete = stateObj?.optBoolean("complete", manifest?.complete ?: false)
                ?: (manifest?.complete ?: false),
            pulling = false,
            paused = stateObj?.optBoolean("paused", status.equals("paused", ignoreCase = true)) ?: false,
            hasThumbnail = File(dir, THUMB_FILE).let { it.isFile && it.length() > 0L },
            hasBceBook = bce != null,
            bceSentToReader = stateObj?.optBoolean("bceSentToReader", false) ?: false,
            bceSizeBytes = bce?.length() ?: 0L,
            encrypted = stateObj?.optBoolean("encrypted", manifest?.encrypted ?: (bce != null))
                ?: (manifest?.encrypted ?: (bce != null)),
            bceReadyOnServer = stateObj?.optBoolean("bceReadyOnServer", manifest?.bceReady ?: false)
                ?: (manifest?.bceReady ?: false),
            error = stateObj?.optString("error")?.takeIf { it.isNotBlank() && it != "null" } ?: manifest?.error,
            updatedAtMs = stateObj?.optLong("updatedAtMs", dir.lastModified()) ?: dir.lastModified(),
            onServer = false,
        )
        return job to sent
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    companion object {
        private const val STATE_FILE = "state.json"
        private const val MANIFEST_FILE = "manifest.json"
        private const val THUMB_FILE = "thumb.png"
        private const val BCE_FILE = "book.bce"
        private const val PAGES_DIR = "pages"
        private const val DEFAULT_POLL_MS = 1_500L
        private const val MAX_CONSECUTIVE_ERRORS = 12
        private val PAGE_FILE_REGEX = Regex("^page_(\\d+)\\.1bit\\.zlib$")
        private val SAFE_ID_REGEX = Regex("[^A-Za-z0-9._-]")

        fun safeDirName(jobId: String): String =
            jobId.trim().replace(SAFE_ID_REGEX, "_").take(96).ifBlank { "job" }
    }
}
