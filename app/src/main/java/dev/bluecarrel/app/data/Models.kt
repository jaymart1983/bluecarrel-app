package dev.bluecarrel.app.data

import org.json.JSONObject

/** One entry from the CWA OPDS catalog. */
data class Book(
    val id: String,
    val title: String,
    val author: String,
    val downloadUrl: String?,
    val coverUrl: String?,
    val filename: String,
    /**
     * The blurb, from OPDS `<summary>` or `<content>`. Empty when Calibre has
     * no comment for the book. The Store truncates it per request: 160 bytes
     * for a list row, 1024 for the detail view.
     */
    val description: String = "",
    /** `epub`, `pdf`, ... Derived from the acquisition link's MIME type. */
    val format: String = "epub",
    /** Bytes, from the acquisition link's `length` attribute. 0 when absent. */
    val sizeBytes: Long = 0L,
    // --- richer metadata, detail view only -----------------------------------
    // Calibre publishes all of this in the OPDS feed. Every field is optional:
    // an OPDS server that omits one leaves it empty rather than the entry
    // failing to parse.
    /** `dc:publisher`. */
    val publisher: String = "",
    /** `dc:language`, as the feed gives it (e.g. "eng"). */
    val language: String = "",
    /** Publication date, `dc:issued` or `published`, trimmed to the year when longer. */
    val published: String = "",
    /** Calibre tags, from `<category label=…>`. */
    val tags: List<String> = emptyList(),
    /** Calibre series name, from the `calibre:series` extension. */
    val series: String = "",
    /** Position within [series]; 0 when absent. Whole numbers render without a decimal. */
    val seriesIndex: Double = 0.0,
    /**
     * Calibre's last-modified time for this book: the OPDS entry's `<updated>`.
     *
     * Compared against the value remembered when the book was saved offline, it
     * is how the app notices that Calibre changed a book it already holds -- a
     * metadata edit, a cover swap, a baseline re-encode. Kept as the raw string
     * the feed sent: it is only ever compared for equality, never parsed.
     * Empty for feeds that omit it and for sidecars written before this existed.
     */
    val updated: String = "",
    /** Amazon ASIN (preferred canonical progress key when present). */
    val asin: String = "",
    /** ISBN-13 or ISBN-10 fallback canonical progress key. */
    val isbn: String = "",
    /** Origin source id ("cwa", "local", or a [BookSourceConfig.id]). */
    val sourceId: String = "cwa",
    /** Origin source type ("CWA", "LOCAL", "OPDS", "DROPBOX", "ONEDRIVE", "GOOGLE_DRIVE", "SAF_FOLDER", "KOBO"). */
    val sourceType: String = "CWA",
    /** True when protected with Readium LCP (ISO/IEC 23078-2). */
    val isLcp: Boolean = false,
    /** Human-readable DRM status badge (empty when DRM-free). */
    val drmLabel: String = "",
    /** Kobo entitlement UUID for Kobo download/progress sync. */
    val koboEntitlementId: String = "",
    /** Base64 or hex SHA-256 LCP passphrase supplied by authenticated OPDS 2.0 feeds (Automatic Key Retrieval). */
    val lcpHashedPassphrase: String = "",
    /** External browser checkout URL (`http://opds-spec.org/acquisition/buy`) for unowned OPDS store titles. */
    val buyUrl: String? = null,
    /** Formatted store price (e.g. "USD 9.99") when advertised by an OPDS catalog. */
    val priceLabel: String = "",
) {
    /**
     * Canonical kosync-safe reading progress key that survives metadata edits:
     *   1. ASIN (unique per book across editions & stores)
     *   2. ISBN-13 / ISBN-10
     *   3. Calibre UUID (from `urn:uuid:<uuid>`)
     * Null when none of those exist, falling back to `KoreaderHash`.
     */
    val progressKey: String?
        get() = BookIdentity.canonicalKey(
            asin = asin,
            isbn = isbn,
            calibreUuid = id.takeIf { it.startsWith("urn:uuid:") },
        )

    /** True when this book originated outside Calibre-Web Automated and can be uploaded to CWA. */
    val isNonCwaSource: Boolean
        get() = sourceType != "CWA" && !id.startsWith("urn:uuid:")

    /** "Foundation #2" — or an empty string when the book is not in a series. */
    val seriesLabel: String
        get() = when {
            series.isBlank() -> ""
            seriesIndex <= 0.0 -> series
            seriesIndex == Math.floor(seriesIndex) -> "$series #${seriesIndex.toInt()}"
            else -> "$series #$seriesIndex"
        }
}

/**
 * Asks whether a freshly saved book should resume where it was left off.
 *
 * Raised only when kosync actually holds a position for the book, so it never
 * interrupts a first read. [percentLabel] is pre-formatted by [Progress] so the
 * dialog and the row cannot disagree about how far along the book is.
 */
data class ResumePrompt(
    val title: String,
    val filename: String,
    val percentLabel: String,
)

/** Reading position returned by kosync. */
data class Progress(
    val document: String,
    val percentage: Float,
    val device: String,
    /**
     * When CWA RECEIVED this row -- not when the position was set.
     *
     * `cps/progress_syncing/protocols/kosync.py:665` stamps
     * `datetime.now(timezone.utc)` on every PUT and discards whatever the
     * client sent. A backfill import therefore lands hundreds of rows all
     * stamped "now", including positions last touched years earlier. Comparing
     * a real save time against this would make every one of those look NEWER
     * than a fresh save. Use [setAt] for age; this is a fallback only.
     */
    val timestamp: Long,
    /** The raw `progress` payload. JSON for rows either side of this project writes. */
    val raw: String = "",
) {
    /**
     * Rendered to match the reader, and with a decimal where whole percent is
     * too coarse to be useful.
     *
     * This TRUNCATED, while the reader rounds. So a book the device showed as
     * "1%" appeared in the app as "0%" -- the same underlying 0.0099, rendered
     * by two different rules. The wire value carries four decimals
     * (BookLibraryIndex writes `round(percent * 10000) / 10000`), so the
     * precision was always there; only the label threw it away.
     *
     * One decimal below 10%: at the start of a book whole percent is a very
     * coarse unit, and "0%" for a book you have demonstrably started reads as
     * "nothing was recorded" rather than as "not far in".
     */
    val percentLabel: String
        get() {
            val p = percentage * 100f
            // One decimal EVERYWHERE, not just below 10%. The threshold version
            // meant some rows showed a decimal and others did not, which reads
            // as inconsistency rather than as precision-where-it-matters -- and
            // a reader cannot tell whether "42%" is exact or rounded while
            // "0.9%" sitting next to it clearly is not.
            return if (p <= 0f) "0%" else String.format(java.util.Locale.getDefault(), "%.1f%%", p)
        }

    /** Which client wrote this row: "reader" for us, or "" when unknown. */
    val source: String get() = payload()?.optString("src").orEmpty()

    /**
     * When the position was actually set, from the payload; 0 when unknown.
     *
     * Implausibly old values are reported as unknown rather than trusted: a
     * reader whose RTC has never been set stamps from its firmware build epoch,
     * and a position "set" before this project existed is a broken clock, not a
     * very patient reader.
     */
    val setAt: Long get() = payload()?.optLong("set_at", 0L)?.takeIf { it >= PLAUSIBLE_EPOCH } ?: 0L

    /** [setAt] when it is known, else the receive time. The conflict rule's input. */
    val ageStamp: Long get() = setAt.takeIf { it > 0 } ?: timestamp

    /** The parsed payload, for callers that need fields beyond src/set_at. */
    fun payloadJson(): org.json.JSONObject? = payload()

    private fun payload(): org.json.JSONObject? =
        raw.takeIf { it.startsWith("{") }?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }

    companion object {
        /** 2020-01-01. Below this, a clock is wrong. Mirrors the reader's own check. */
        const val PLAUSIBLE_EPOCH = 1577836800L
    }
}

/**
 * A book plus whatever we know about it.
 *
 * [sentFromThisApp] is deliberately not called `onDevice`. The BLE protocol
 * has no list-files operation, so this app cannot see what is actually on the
 * reader; all it can honestly say is "this phone uploaded it at some point,
 * and the reader confirmed the commit". A book side-loaded over USB, or
 * deleted on the reader afterwards, will not be reflected here.
 */
data class BookRow(
    val book: Book,
    val progress: Progress? = null,
    val sentFromThisApp: Boolean = false,
    val cached: Boolean = false,
    /**
     * Removed here, still waiting for the reader to let go.
     *
     * The offline copy is deliberately still on disk -- that is what lets this
     * row keep drawing at all -- so it cannot be inferred from [cached]. The row
     * greys out and says what it is waiting for instead of disappearing and
     * leaving the pending deletion invisible.
     */
    val pendingRemoval: Boolean = false,
    /**
     * On the reader, and not on this phone's shelf: nothing here matched it to a
     * Calibre book yet (a reinstall, a USB side-load). Described from the reader's
     * own listing, never offered for Remove, and only deleted from the reader if
     * the user asks (an owed removal, as for any other book).
     */
    val onReaderOnly: Boolean = false,
)

/**
 * [raw] as the reader takes a Calibre UUID (`calibre_uuid` in start_put and
 * book_meta): `[0-9A-Za-z-]`, 1..64 characters. Null for anything else.
 */
fun calibreUuidOrNull(raw: String?): String? =
    raw?.trim()?.takeIf { CALIBRE_UUID.matches(it) }

private val CALIBRE_UUID = Regex("^[0-9A-Za-z-]{1,64}$")

/** Identity this phone presents to the reader. Stored only after a verified pairing. */
data class HostIdentity(
    val hostId: String,
    val hostName: String,
    /** 64 lowercase hex chars. The HMAC key is the 32 bytes it decodes to. */
    val secret: String,
    /** The reader's device_id at pairing. A reader reporting another id is a different reader. */
    val deviceId: String? = null,
    /** The reader's Bluetooth address at pairing. Scans and connects go only to it. */
    val address: String? = null,
)

/** Where this app stands with the reader, for the UI. */
enum class PairingState {
    /** No pairing stored. */
    UNPAIRED,

    /** Paired: identity, reader id and address stored. */
    TRUSTED,
}

/**
 * Where the reader link is, as one value.
 *
 * Deliberately a single enum rather than derived from `connected`,
 * `authorized` and `permissionsGranted`. Those booleans cannot tell "scanning"
 * from "connecting", cannot say *why* a connection failed, and have no way to
 * express "the code is in flight" — situations that each need a different
 * thing from the user.
 */
enum class LinkStage {
    /** Nothing attempted yet. */
    IDLE,

    /** The phone's Bluetooth radio is off. Only the user can fix this. */
    BLUETOOTH_OFF,

    /** Nearby devices (API 31+) or fine location (29/30) not granted. */
    NEEDS_PERMISSION,

    /** Listening for the service UUID. */
    SCANNING,

    /** Found something; opening GATT, negotiating MTU, discovering services. */
    CONNECTING,

    /** Not paired. The user opens Settings on the reader, then taps Pair. */
    NEEDS_PAIRING,

    /** Android is bonding; its system dialog takes the passkey the reader shows. */
    BONDING,

    /** A `pair` or `hello` is in flight. */
    PAIRING,

    /** Connected and authorised. */
    CONNECTED,

    /** The last attempt failed. [LinkStatus.reason] says what to do. */
    FAILED,
}

/**
 * [LinkStage] plus the two strings the UI shows.
 *
 * [reason] is the headline for a problem and [hint] is what to do about it.
 * They are built where the failure is understood — in the ViewModel, from
 * [BleClient.Reason] — rather than in the composable, so the UI never has to
 * guess at a message from a boolean.
 */
data class LinkStatus(
    val stage: LinkStage = LinkStage.IDLE,
    val reason: String? = null,
    val hint: String? = null,
) {
    val busy: Boolean
        get() = stage == LinkStage.SCANNING || stage == LinkStage.CONNECTING ||
            stage == LinkStage.PAIRING || stage == LinkStage.BONDING
}

/**
 * A question the reader has asked us, carried in the `status` notification's
 * `pending` object.
 *
 * The reader is the GATT peripheral and cannot call out, so the Store inverts
 * the usual direction by putting its request here. We answer with an ordinary
 * upload naming the same [req]. The reader has at most one request outstanding
 * and refuses an answer naming any other id as `stale request`.
 *
 * [timeoutMs] is advertised deliberately: an app that knows the deadline can
 * decline early with `catalog_error` rather than let the reader sit out the
 * whole window staring at "Asking your phone".
 */
data class PendingRequest(
    val req: Int,
    /** `catalog_page`, `catalog_detail` or `catalog_fetch`. */
    val op: String,
    val offset: Int = 0,
    val limit: Int = 6,
    /** The opaque handle we published in a page. Detail and fetch only. */
    val id: String? = null,
    /** The filename the reader expects a `catalog_fetch` answer to carry. */
    val name: String? = null,
    val thumbWidth: Int = 0,
    val thumbHeight: Int = 0,
    val descMax: Int = 160,
    val timeoutMs: Long = 20_000L,
) {
    val isFetch: Boolean get() = op == "catalog_fetch"
    val isDetail: Boolean get() = op == "catalog_detail"
    val isPage: Boolean get() = op == "catalog_page"

    companion object {
        fun parse(j: JSONObject): PendingRequest? {
            val req = j.optInt("req", 0)
            val op = j.optString("op").ifBlank { return null }
            if (req <= 0) return null
            if (op != "catalog_page" && op != "catalog_detail" && op != "catalog_fetch") return null
            return PendingRequest(
                req = req,
                op = op,
                offset = j.optInt("offset", 0).coerceAtLeast(0),
                limit = j.optInt("limit", 6).coerceIn(1, 6),
                id = j.optString("id").ifBlank { null },
                name = j.optString("name").ifBlank { null },
                thumbWidth = j.optInt("thumb_w", 0),
                thumbHeight = j.optInt("thumb_h", 0),
                descMax = j.optInt("desc_max", if (op == "catalog_detail") 1024 else 160)
                    .coerceIn(0, 1024),
                timeoutMs = j.optLong("timeout_ms", if (op == "catalog_fetch") 45_000L else 20_000L)
                    .coerceIn(1_000L, 120_000L),
            )
        }
    }
}

/**
 * The reader's `status` characteristic, decoded.
 *
 * Field names are the firmware's own; unknown ones are ignored rather than
 * guessed at. `received` / `sent` / `written` are the three shapes of
 * progress counter the firmware uses depending on the operation.
 */
data class DeviceStatus(
    val state: String?,
    val error: String?,
    val protocolVersion: Int?,
    val firmwareName: String?,
    val deviceId: String?,
    val deviceNonce: String?,
    val hasTrustedHost: Boolean,
    /**
     * The reader's name for the host it just accepted, or null.
     *
     * A STRING on the wire -- the host's display name -- not a flag. It was
     * being read with optBoolean, which returns the fallback for any string
     * that is not literally "true", so it was permanently false: the reader
     * logged "trusted host 'Bluecarrel' accepted" while the app decided silent
     * auth had failed and asked for the six-digit code.
     */
    val trustedHostName: String?,
    val paired: Boolean,
    val pairing: String?,
    val uploadKinds: List<String>,
    val downloadKinds: List<String>,
    val firmwareOtaSupported: Boolean,
    val resumeSupported: Boolean,
    val transferName: String?,
    val size: Long?,
    val received: Long?,
    val sent: Long?,
    val written: Long?,
    /** Present only while the Store screen is the one open on the reader. */
    val mode: String?,
    val storeSupported: Boolean,
    /**
     * The Store's request channel. Note that a status carrying this drops
     * `firmware_name`, `device_id`, `device_nonce`, `upload_kinds` and the rest
     * — a notification is capped at ATT_MTU-3 bytes and the request is the
     * field that has to survive. Read the characteristic if you need those.
     */
    val pending: PendingRequest?,
    /**
     * The reader's library fingerprint: book count and a hash of
     * name+size+mtime, from BookLibraryIndex::Fingerprint on the device.
     *
     * Answers "is your idea of my library still right?" without sending the
     * library. Null when the reader has not computed one yet. A value that
     * differs from the last one seen is the cue to run a full mirror; a value
     * that matches means one can be skipped entirely.
     */
    val libraryBooks: Int?,
    val libraryHash: Long?,
    /** How far through the open book the reader is, 0..1. Null when unknown. */
    val bookPercent: Float?,
    /** Filename the [bookPercent] belongs to. Shed first when the notify is tight. */
    val bookFilename: String?,
    /**
     * The reader's last word before deep sleep.
     *
     * Without it a dropped link is ambiguous -- asleep, out of range and
     * crashed all look identical from here. With it, the last state received is
     * known to be accurate rather than merely stale.
     */
    val sleeping: Boolean,
    /**
     * The reader's last word before it parks its radio between duty-cycle sync
     * windows -- the same courtesy as [sleeping], for a reader that is awake and
     * being read but deliberately not listening.
     *
     * Without it a park looks exactly like the reader going out of range, and
     * the app spends the whole interval reconnecting to a radio that is off.
     * [nextWindowMs] says how long until it is worth trying again. The reader
     * disconnects moments after sending this, so the notification can be lost:
     * treat its absence as "unknown", never as "not parked".
     */
    val parked: Boolean = false,
    /** Milliseconds until the reader's next sync window; set only beside [parked]. */
    val nextWindowMs: Long? = null,
    /** A book is open on the reader right now ([bookFilename] names it). Older firmware never says. */
    val bookOpen: Boolean = false,
    /** The reader's Settings screen is open and will take a new bond and `pair`. */
    val pairingWindow: Boolean = false,
    /** HMAC the reader returns after a hello. Checked by BleClient, never read as a flag. */
    val readerProof: String? = null,
    /** Why the reader refused a hello or pair. */
    val authError: String? = null,
    val raw: String,
) {
    /** Both halves of the fingerprint, or null when the reader did not send one. */
    val libraryFingerprint: Pair<Int, Long>?
        get() = libraryBooks?.let { n -> libraryHash?.let { h -> n to h } }
    /** The reader named a trusted host. Not proof of authentication on its own. */
    val trustedHost: Boolean get() = !trustedHostName.isNullOrBlank()

    /**
     * This status, with the identity a trimmed notification shed carried over
     * from [previous] -- the last status of the SAME link.
     *
     * The firmware writes `device_id` only for a GATT READ (BleLink's
     * buildStatusJson, `if (full)`): a notification is capped at ATT_MTU-3 and
     * sheds everything the client can re-read. So the read taken while
     * connecting put the reader's id in hand for a moment, and the very next
     * notification -- a page turn, a sleep, a transfer tick -- took it away
     * again, leaving every per-reader record keyed on nothing.
     *
     * Only what a status for this link actually reported is carried; nothing is
     * invented. [raw] deliberately stays the text that really arrived, so
     * Diagnostics shows the wire document rather than a merged one.
     */
    fun carryIdentityFrom(previous: DeviceStatus?): DeviceStatus {
        if (previous == null) return this
        // CARRIED: device_id. It is constant for the life of the reader, so the
        // last status's answer is still this one's -- and it is the key every
        // per-reader record is filed under.
        //
        // CARRIED: the capability facts. `upload_kinds`, `download_kinds`,
        // `firmware_name`, `firmware_ota_supported` and `resume_supported` are
        // written for a GATT READ only; `protocol_version` and `store_supported`
        // only for a READ or a notification the reader did not have to trim. All
        // of them are constant for the life of the link, so the read taken while
        // connecting is still the answer -- but the status collector replaces
        // state.device wholesale, so the first trimmed notification after it
        // turned every capability off. That is what greyed out "Get crash
        // report": a reader that had just told us it can send one was recorded
        // as advertising no download kinds at all.
        //
        // NOT CARRIED, deliberately:
        //  * device_nonce, the other READ-only field. The reader rotates it on
        //    every accepted hello, so a kept one is stale by definition --
        //    BleClient re-reads the characteristic for each authentication
        //    rather than trust a cached status.
        //  * has_trusted_host / trusted_host / paired / pairing / auth_error.
        //    These describe how far THIS link has got, not what the reader can
        //    do, and they change while it is up; the pairing screen reads them
        //    live and a carried value would show a bond that is no longer there.
        //  * state, error and the byte counters: the notification is the
        //    doorbell for exactly those, so a stale one is the one thing worse
        //    than none.
        return copy(
            deviceId = deviceId ?: previous.deviceId,
            uploadKinds = uploadKinds.ifEmpty { previous.uploadKinds },
            downloadKinds = downloadKinds.ifEmpty { previous.downloadKinds },
            firmwareName = firmwareName ?: previous.firmwareName,
            firmwareOtaSupported = firmwareOtaSupported || previous.firmwareOtaSupported,
            resumeSupported = resumeSupported || previous.resumeSupported,
            protocolVersion = protocolVersion ?: previous.protocolVersion,
            storeSupported = storeSupported || previous.storeSupported,
        )
    }

    /**
     * This status with the carried identity dropped.
     *
     * A link that has gone, and one a different reader has just authorised, must
     * each establish their own: lending the last reader's id to the first
     * trimmed notification of the next connection would file one reader's books
     * under another reader's name.
     *
     * Deliberately identity only. A session is authorised moments after the
     * post-hello status READ -- the one read that carries the capability lists at
     * all -- so clearing those here would throw away the only copy of them and
     * grey the diagnostics buttons out again. A genuinely new link clears them
     * through [forgetSession].
     */
    fun forgetIdentity(): DeviceStatus = copy(deviceId = null)

    /**
     * This status with the identity AND the session capabilities dropped, for a
     * link that has gone.
     *
     * The next connection may be a different reader or newer firmware, and a
     * carried `download_kinds` would offer a transfer the reader in front of the
     * user cannot do. Its own status READ fills them in again.
     */
    fun forgetSession(): DeviceStatus = forgetIdentity().copy(
        uploadKinds = emptyList(),
        downloadKinds = emptyList(),
        firmwareName = null,
        firmwareOtaSupported = false,
        resumeSupported = false,
        protocolVersion = null,
        storeSupported = false,
    )

    companion object {
        fun parse(json: String): DeviceStatus? = runCatching {
            val j = JSONObject(json)
            DeviceStatus(
                state = j.optStringOrNull("state"),
                error = j.optStringOrNull("error"),
                protocolVersion = if (j.has("protocol_version")) j.optInt("protocol_version") else null,
                firmwareName = j.optStringOrNull("firmware_name"),
                deviceId = j.optStringOrNull("device_id"),
                deviceNonce = j.optStringOrNull("device_nonce"),
                hasTrustedHost = j.optBoolean("has_trusted_host", false),
                trustedHostName = j.optStringOrNull("trusted_host"),
                paired = j.optBoolean("paired", false),
                pairing = j.optStringOrNull("pairing"),
                uploadKinds = j.optStringList("upload_kinds"),
                downloadKinds = j.optStringList("download_kinds"),
                firmwareOtaSupported = j.optBoolean("firmware_ota_supported", false),
                resumeSupported = j.optBoolean("resume_supported", false),
                transferName = j.optStringOrNull("name"),
                size = j.optLongOrNull("size"),
                received = j.optLongOrNull("received"),
                sent = j.optLongOrNull("sent"),
                written = j.optLongOrNull("written"),
                mode = j.optStringOrNull("mode"),
                storeSupported = j.optBoolean("store_supported", false),
                pending = j.optJSONObject("pending")?.let { PendingRequest.parse(it) },
                libraryBooks = if (j.has("lib_n")) j.optInt("lib_n") else null,
                libraryHash = if (j.has("lib_h")) j.optLong("lib_h") else null,
                bookPercent = if (j.has("pct")) j.optDouble("pct", -1.0).toFloat().takeIf { it >= 0f } else null,
                bookFilename = j.optStringOrNull("book"),
                sleeping = j.optBoolean("sleeping", false),
                parked = j.optBoolean("parked", false),
                nextWindowMs = if (j.has("next_ms")) j.optLong("next_ms") else null,
                bookOpen = j.optBoolean("open", false),
                pairingWindow = j.optBoolean("pairing_window", false),
                readerProof = j.optStringOrNull("reader_proof"),
                authError = j.optStringOrNull("auth_error"),
                raw = json,
            )
        }.getOrNull()

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key).ifBlank { null } else null

        private fun JSONObject.optLongOrNull(key: String): Long? =
            if (has(key) && !isNull(key)) optLong(key, -1L).takeIf { it >= 0 } else null

        private fun JSONObject.optStringList(key: String): List<String> {
            val arr = optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
        }
    }
}

/**
 * Hardware identity and screen geometry reported by the paired reader's BLE `about` document.
 *
 * Persisted in [SettingsStore] so Phone Cast, CarrelCast, and BLE firmware updates keep using
 * the reader's exact board and display dimensions even while the reader is asleep.
 */
data class ReaderHardwareInfo(
    /** Canonical or firmware-reported board id (e.g. `"x4pro"`, `"x4c"`, `"x4"`, `"papers3"`). */
    val board: String? = null,
    /** Display portrait width in pixels (e.g. 480, 540). Null when unknown. */
    val screenWidth: Int? = null,
    /** Display portrait height in pixels (e.g. 800, 960). Null when unknown. */
    val screenHeight: Int? = null,
    /** MCU family identifier (e.g. `"esp32s3"`, `"esp32c3"`). Null when unknown. */
    val mcu: String? = null,
) {
    /** Effective width in pixels, falling back to `480` when unreported. */
    val effectiveWidth: Int
        get() = screenWidth?.takeIf { it in MIN_SCREEN_DIM..MAX_SCREEN_DIM } ?: DEFAULT_SCREEN_WIDTH

    /** Effective height in pixels, falling back to `800` when unreported. */
    val effectiveHeight: Int
        get() = screenHeight?.takeIf { it in MIN_SCREEN_DIM..MAX_SCREEN_DIM } ?: DEFAULT_SCREEN_HEIGHT

    /** True when both width and height were explicitly reported within valid bounds. */
    val hasGeometry: Boolean
        get() = screenWidth != null && screenHeight != null &&
            screenWidth in MIN_SCREEN_DIM..MAX_SCREEN_DIM &&
            screenHeight in MIN_SCREEN_DIM..MAX_SCREEN_DIM

    /** True when at least one hardware field is known. */
    val isPopulated: Boolean
        get() = board != null || screenWidth != null || screenHeight != null || mcu != null

    /** Canonical board id (e.g. `"x4"` / `"x3"` -> `"x4_x3"`), or null when unknown. */
    val canonicalBoard: String?
        get() = BoardCatalog.canonicalize(board)

    /** Human-readable board display name when [board] is known. */
    val boardDisplayName: String?
        get() = BoardCatalog.displayNameFor(board)

    /** Merges non-null fields from [incoming] onto this record. */
    fun mergeFrom(incoming: ReaderHardwareInfo): ReaderHardwareInfo = ReaderHardwareInfo(
        board = incoming.board ?: board,
        screenWidth = incoming.screenWidth ?: screenWidth,
        screenHeight = incoming.screenHeight ?: screenHeight,
        mcu = incoming.mcu ?: mcu,
    )

    companion object {
        const val DEFAULT_SCREEN_WIDTH = 480
        const val DEFAULT_SCREEN_HEIGHT = 800
        const val MIN_SCREEN_DIM = 100
        const val MAX_SCREEN_DIM = 4096
    }
}

/** One reader model entry shown in the USB-C Reader Model Selector. */
data class ReaderBoardOption(
    val id: String,
    val displayName: String,
    /** Lowercase MCU id: `"esp32s3"` or `"esp32c3"`. */
    val mcu: String,
    val defaultWidth: Int = ReaderHardwareInfo.DEFAULT_SCREEN_WIDTH,
    val defaultHeight: Int = ReaderHardwareInfo.DEFAULT_SCREEN_HEIGHT,
    val flashSizeBytes: Int = 16 * 1024 * 1024,
    val aliases: List<String> = emptyList(),
    /** True when the currently fetched `firmware.json` includes an image for this board. */
    val firmwareAvailable: Boolean = false,
    val version: String? = null,
    val fullFile: String? = null,
    val fullSha256: String? = null,
) {
    val mcuLabel: String
        get() = when (mcu.lowercase()) {
            "esp32s3" -> "ESP32-S3"
            "esp32c3" -> "ESP32-C3"
            else -> mcu.uppercase()
        }
}

/** Built-in Bluecarrel reader board catalog, dynamically enriched from `firmware.json`. */
object BoardCatalog {
    const val DEFAULT_BOARD_ID = "x4pro"

    val DEFAULTS: List<ReaderBoardOption> = listOf(
        ReaderBoardOption(
            id = "x4pro",
            displayName = "Xteink X4 Pro",
            mcu = "esp32s3",
            defaultWidth = 480,
            defaultHeight = 800,
            aliases = listOf("x4pro", "x4-pro"),
        ),
        ReaderBoardOption(
            id = "x4c",
            displayName = "Xteink X4 Classic",
            mcu = "esp32s3",
            defaultWidth = 480,
            defaultHeight = 800,
            aliases = listOf("x4c", "x4classic", "x4-classic"),
        ),
        ReaderBoardOption(
            id = "x4_x3",
            displayName = "Xteink X4 / X3 (ESP32-C3)",
            mcu = "esp32c3",
            defaultWidth = 480,
            defaultHeight = 800,
            aliases = listOf("x4", "x3", "x4_x3", "x4-x3"),
        ),
        ReaderBoardOption(
            id = "papermono",
            displayName = "Paper Mono",
            mcu = "esp32s3",
            defaultWidth = 480,
            defaultHeight = 800,
            aliases = listOf("papermono", "paper-mono"),
        ),
        ReaderBoardOption(
            id = "sticky",
            displayName = "Seeed Sticky",
            mcu = "esp32s3",
            defaultWidth = 480,
            defaultHeight = 800,
            aliases = listOf("sticky", "seeed-sticky"),
        ),
        ReaderBoardOption(
            id = "papers3",
            displayName = "M5Stack PaperS3",
            mcu = "esp32s3",
            defaultWidth = 540,
            defaultHeight = 960,
            aliases = listOf("papers3", "m5paper", "m5papers3", "m5stack-papers3"),
        ),
        ReaderBoardOption(
            id = "t5s3pro",
            displayName = "LilyGO T5 S3 Pro",
            mcu = "esp32s3",
            defaultWidth = 540,
            defaultHeight = 960,
            aliases = listOf("t5s3pro", "lilygo", "t5_s3_pro", "t5-s3-pro"),
        ),
    )

    private val BUILTIN_ALIASES: Map<String, String> = buildMap {
        for (opt in DEFAULTS) {
            put(opt.id.lowercase(), opt.id)
            for (alias in opt.aliases) {
                put(alias.lowercase(), opt.id)
            }
        }
    }

    /** Maps a reported board id or alias (e.g. `"x4"` / `"x3"`) to its canonical board id. */
    fun canonicalize(raw: String?): String? {
        val norm = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return BUILTIN_ALIASES[norm] ?: norm
    }

    /** Human-readable label for a board id or alias. */
    fun displayNameFor(raw: String?): String? {
        val canon = canonicalize(raw) ?: return null
        return DEFAULTS.firstOrNull { it.id == canon }?.displayName ?: canon
    }

    /** Default MCU (`"esp32s3"` or `"esp32c3"`) for a known board id or alias. */
    fun defaultMcuFor(raw: String?): String? {
        val canon = canonicalize(raw) ?: return null
        return DEFAULTS.firstOrNull { it.id == canon }?.mcu
    }

    /** Known aliases (including the canonical id) for matching release asset names. */
    fun aliasesFor(boardId: String): List<String> {
        val canon = canonicalize(boardId) ?: return emptyList()
        val opt = DEFAULTS.firstOrNull { it.id == canon }
        return if (opt != null) (listOf(opt.id) + opt.aliases).distinct() else listOf(canon)
    }

    /**
     * Builds the dynamic Reader Model Selector list by merging [DEFAULTS] with any boards
     * advertised in [manifest]'s `boards` map (plus appending any new unknown boards from it).
     */
    fun optionsFromManifest(manifest: FirmwareManifest?): List<ReaderBoardOption> {
        val manifestBoards = manifest?.boards.orEmpty()
        val legacyX4Pro = manifest != null && manifestBoards.isEmpty()
        val consumedKeys = mutableSetOf<String>()

        val merged = DEFAULTS.map { def ->
            val matchedEntry = manifestBoards[def.id]
                ?: def.aliases.firstNotNullOfOrNull { alias -> manifestBoards[alias] }
                ?: manifestBoards.values.firstOrNull { entry ->
                    entry.aliases.any { a -> a.equals(def.id, ignoreCase = true) || def.aliases.any { da -> da.equals(a, ignoreCase = true) } }
                }
            when {
                matchedEntry != null -> {
                    consumedKeys += matchedEntry.board
                    def.copy(
                        displayName = matchedEntry.name.ifBlank { def.displayName },
                        mcu = matchedEntry.mcu.ifBlank { def.mcu }.lowercase(),
                        defaultWidth = matchedEntry.screenWidth ?: def.defaultWidth,
                        defaultHeight = matchedEntry.screenHeight ?: def.defaultHeight,
                        flashSizeBytes = matchedEntry.flashSizeBytes ?: def.flashSizeBytes,
                        aliases = (def.aliases + matchedEntry.aliases).distinct(),
                        firmwareAvailable = true,
                        version = matchedEntry.version,
                        fullFile = matchedEntry.fullFile,
                        fullSha256 = matchedEntry.fullSha256,
                    )
                }
                legacyX4Pro && def.id == DEFAULT_BOARD_ID -> def.copy(
                    firmwareAvailable = true,
                    version = manifest?.version,
                    fullFile = manifest?.fullFile,
                    fullSha256 = manifest?.fullSha256,
                )
                else -> def
            }
        }

        val extras = manifestBoards.values
            .filter { it.board !in consumedKeys }
            .map { entry ->
                ReaderBoardOption(
                    id = entry.board,
                    displayName = entry.name.ifBlank { entry.board },
                    mcu = entry.mcu.ifBlank { "esp32s3" }.lowercase(),
                    defaultWidth = entry.screenWidth ?: ReaderHardwareInfo.DEFAULT_SCREEN_WIDTH,
                    defaultHeight = entry.screenHeight ?: ReaderHardwareInfo.DEFAULT_SCREEN_HEIGHT,
                    flashSizeBytes = entry.flashSizeBytes ?: (16 * 1024 * 1024),
                    aliases = entry.aliases,
                    firmwareAvailable = true,
                    version = entry.version,
                    fullFile = entry.fullFile,
                    fullSha256 = entry.fullSha256,
                )
            }

        return merged + extras
    }
}

/** One board entry inside a multi-board `firmware.json` manifest. */
data class BoardFirmware(
    val board: String,
    val name: String,
    val mcu: String,
    val version: String,
    val file: String,
    val size: Long,
    val sha256: String,
    val signature: String,
    val fullFile: String? = null,
    val fullSize: Long? = null,
    val fullSha256: String? = null,
    val screenWidth: Int? = null,
    val screenHeight: Int? = null,
    val flashSizeBytes: Int? = null,
    val aliases: List<String> = emptyList(),
)

/**
 * The newest reader firmware on the update page, from its `firmware.json`.
 *
 * Written by the build host next to the image it describes. [version] is the
 * build stamp the firmware reports through its `about` download, so the two
 * compare directly; stamps are yyyyMMdd.HHmm and so also sort.
 *
 * Backward-compatible with both legacy single-board manifests (top-level `x4pro`
 * fields only) and multi-board manifests carrying a `boards` map + optional
 * board aliases (e.g. `"x4"` / `"x3"` -> `"x4_x3"`).
 */
data class FirmwareManifest(
    val version: String,
    val file: String,
    val size: Long,
    val sha256: String,
    /** DER ECDSA P-256 signature over "X4FW1|version|sha256", lowercase hex. Passed to the reader. */
    val signature: String,
    /** Board key this resolved manifest describes (defaults to `"x4pro"`). */
    val board: String = BoardCatalog.DEFAULT_BOARD_ID,
    /** Optional merged full-flash image filename (`bluecarrel-<board>-<version>-full.bin`) for USB-C flashing. */
    val fullFile: String? = null,
    val fullSize: Long? = null,
    val fullSha256: String? = null,
    /** All per-board firmware entries when `firmware.json` is multi-board. */
    val boards: Map<String, BoardFirmware> = emptyMap(),
    /** Optional top-level alias map (`"x4" -> "x4_x3"`). */
    val aliases: Map<String, String> = emptyMap(),
    /** Effective base URL (no trailing slash) from which assets in this manifest should be fetched. */
    val downloadBaseUrl: String? = null,
) {
    /**
     * Resolves the firmware entry for [requestedBoard] (with alias matching such as
     * `"x4"` / `"x3"` -> `"x4_x3"`), falling back to top-level fields for `"x4pro"` or
     * when [requestedBoard] is null/blank.
     *
     * Returns null if a non-default board was requested and is not present in this manifest.
     */
    fun resolveForBoard(requestedBoard: String?): FirmwareManifest? {
        val norm = requestedBoard?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (boards.isEmpty()) {
            return if (norm == null || norm == board || norm == BoardCatalog.DEFAULT_BOARD_ID) this else null
        }

        val key = norm ?: BoardCatalog.DEFAULT_BOARD_ID
        val entry = findBoardEntry(key)
        if (entry != null) {
            return copy(
                version = entry.version,
                file = entry.file,
                size = entry.size,
                sha256 = entry.sha256,
                signature = entry.signature,
                board = entry.board,
                fullFile = entry.fullFile,
                fullSize = entry.fullSize,
                fullSha256 = entry.fullSha256,
            )
        }
        return if (norm == null || norm == BoardCatalog.DEFAULT_BOARD_ID) this else null
    }

    private fun findBoardEntry(normalizedBoard: String): BoardFirmware? {
        boards[normalizedBoard]?.let { return it }
        aliases[normalizedBoard]?.let { target -> boards[target]?.let { return it } }
        boards.values.firstOrNull { b ->
            b.aliases.any { it.equals(normalizedBoard, ignoreCase = true) }
        }?.let { return it }
        val canonical = BoardCatalog.canonicalize(normalizedBoard)
        if (canonical != null && canonical != normalizedBoard) {
            boards[canonical]?.let { return it }
            aliases[canonical]?.let { target -> boards[target]?.let { return it } }
            boards.values.firstOrNull { b ->
                b.aliases.any { it.equals(canonical, ignoreCase = true) }
            }?.let { return it }
        }
        // Reverse alias lookup (e.g. requesting "x4_x3" against a manifest keyed as "x4").
        for (alias in BoardCatalog.aliasesFor(normalizedBoard)) {
            boards[alias]?.let { return it }
        }
        return null
    }

    companion object {
        private val VERSION_RE = Regex("\\d{8}\\.\\d{4}")
        private val BIN_FILE_RE = Regex("[A-Za-z0-9._-]+\\.bin")
        private val SHA256_RE = Regex("[0-9a-f]{64}")
        private val HEX_RE = Regex("[0-9a-f]+")
        private val BOARD_ID_RE = Regex("[a-z0-9._-]{1,32}")
        private const val MAX_FULL_IMAGE_BYTES = 16L * 1024L * 1024L

        fun parse(json: String, board: String? = null): FirmwareManifest {
            val j = JSONObject(json)
            val topVersion = j.optString("version", "").trim()

            val aliasesMap = linkedMapOf<String, String>()
            j.optJSONObject("aliases")?.let { aliasObj ->
                for (k in aliasObj.keys()) {
                    val key = k.trim().lowercase()
                    val target = aliasObj.optString(k, "").trim().lowercase()
                    if (key.matches(BOARD_ID_RE) && target.matches(BOARD_ID_RE)) {
                        aliasesMap[key] = target
                    }
                }
            }

            val boardsMap = linkedMapOf<String, BoardFirmware>()
            j.optJSONObject("boards")?.let { boardsObj ->
                for (rawKey in boardsObj.keys()) {
                    val bKey = rawKey.trim().lowercase()
                    if (!bKey.matches(BOARD_ID_RE)) continue
                    val entryObj = boardsObj.optJSONObject(rawKey) ?: continue
                    val parsed = parseBoardEntry(bKey, entryObj, topVersion)
                    boardsMap[bKey] = parsed
                }
            }

            val hasTopFile = j.optString("file", "").isNotBlank()
            val baseManifest = if (hasTopFile) {
                val signature = j.optString("signature", "").trim().lowercase()
                require(signature.isNotEmpty()) { "Unsigned firmware" }
                val version = j.getString("version").trim()
                val file = j.getString("file").trim()
                val size = j.getLong("size")
                val sha256 = j.getString("sha256").trim().lowercase()
                validateCoreFields(version, file, size, sha256, signature)
                val fullFile = parseOptionalBinFile(j.optString("full_file", ""))
                val fullSha256 = parseOptionalSha256(j.optString("full_sha256", ""))
                val fullSize = parseOptionalFullSize(if (j.has("full_size")) j.optLong("full_size", -1L) else -1L)
                val topBoard = j.optString("board", "").trim().lowercase()
                    .takeIf { it.matches(BOARD_ID_RE) }
                    ?: BoardCatalog.DEFAULT_BOARD_ID
                FirmwareManifest(
                    version = version,
                    file = file,
                    size = size,
                    sha256 = sha256,
                    signature = signature,
                    board = topBoard,
                    fullFile = fullFile,
                    fullSize = fullSize,
                    fullSha256 = fullSha256,
                    boards = boardsMap,
                    aliases = aliasesMap,
                )
            } else {
                require(boardsMap.isNotEmpty()) { "malformed firmware.json" }
                val defaultEntry = boardsMap[BoardCatalog.DEFAULT_BOARD_ID] ?: boardsMap.values.first()
                FirmwareManifest(
                    version = defaultEntry.version,
                    file = defaultEntry.file,
                    size = defaultEntry.size,
                    sha256 = defaultEntry.sha256,
                    signature = defaultEntry.signature,
                    board = defaultEntry.board,
                    fullFile = defaultEntry.fullFile,
                    fullSize = defaultEntry.fullSize,
                    fullSha256 = defaultEntry.fullSha256,
                    boards = boardsMap,
                    aliases = aliasesMap,
                )
            }

            return if (board.isNullOrBlank()) {
                baseManifest
            } else {
                baseManifest.resolveForBoard(board)
                    ?: throw IllegalArgumentException("No firmware for board '$board' in firmware.json")
            }
        }

        private fun parseBoardEntry(
            boardKey: String,
            o: JSONObject,
            defaultVersion: String,
        ): BoardFirmware {
            val signature = o.optString("signature", "").trim().lowercase()
            require(signature.isNotEmpty()) { "Unsigned firmware" }
            val version = o.optString("version", "").trim().ifBlank { defaultVersion }
            val file = o.getString("file").trim()
            val size = o.getLong("size")
            val sha256 = o.getString("sha256").trim().lowercase()
            validateCoreFields(version, file, size, sha256, signature)

            val fullFile = parseOptionalBinFile(o.optString("full_file", ""))
            val fullSha256 = parseOptionalSha256(o.optString("full_sha256", ""))
            val fullSize = parseOptionalFullSize(if (o.has("full_size")) o.optLong("full_size", -1L) else -1L)
            val screenWidth = if (o.has("screen_width")) {
                o.optInt("screen_width", 0)
                    .takeIf { it in ReaderHardwareInfo.MIN_SCREEN_DIM..ReaderHardwareInfo.MAX_SCREEN_DIM }
            } else null
            val screenHeight = if (o.has("screen_height")) {
                o.optInt("screen_height", 0)
                    .takeIf { it in ReaderHardwareInfo.MIN_SCREEN_DIM..ReaderHardwareInfo.MAX_SCREEN_DIM }
            } else null
            val flashSize = if (o.has("flash_size")) {
                o.optInt("flash_size", 0).takeIf { it in (1 * 1024 * 1024)..(32 * 1024 * 1024) }
            } else null
            val aliasList = buildList {
                val arr = o.optJSONArray("aliases")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val a = arr.optString(i, "").trim().lowercase()
                        if (a.matches(BOARD_ID_RE)) add(a)
                    }
                }
            }
            val displayName = o.optString("name", "").trim()
                .ifBlank { BoardCatalog.displayNameFor(boardKey) ?: boardKey }
            val mcu = o.optString("mcu", "").trim().lowercase()
                .ifBlank { BoardCatalog.defaultMcuFor(boardKey) ?: "esp32s3" }

            return BoardFirmware(
                board = boardKey,
                name = displayName,
                mcu = mcu,
                version = version,
                file = file,
                size = size,
                sha256 = sha256,
                signature = signature,
                fullFile = fullFile,
                fullSize = fullSize,
                fullSha256 = fullSha256,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                flashSizeBytes = flashSize,
                aliases = aliasList,
            )
        }

        private fun validateCoreFields(
            version: String,
            file: String,
            size: Long,
            sha256: String,
            signature: String,
        ) {
            require(
                version.matches(VERSION_RE) &&
                    file.matches(BIN_FILE_RE) &&
                    sha256.matches(SHA256_RE) &&
                    size > 0 && size <= HttpGuard.FIRMWARE_MAX &&
                    signature.length <= 256 && signature.length % 2 == 0 &&
                    signature.matches(HEX_RE)
            ) {
                "malformed firmware.json"
            }
        }

        private fun parseOptionalBinFile(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            require(trimmed.matches(BIN_FILE_RE)) { "malformed firmware.json" }
            return trimmed
        }

        private fun parseOptionalSha256(raw: String): String? {
            val trimmed = raw.trim().lowercase()
            if (trimmed.isEmpty()) return null
            require(trimmed.matches(SHA256_RE)) { "malformed firmware.json" }
            return trimmed
        }

        private fun parseOptionalFullSize(raw: Long): Long? {
            if (raw < 0L) return null
            require(raw in 1L..MAX_FULL_IMAGE_BYTES) { "malformed firmware.json" }
            return raw
        }
    }
}
