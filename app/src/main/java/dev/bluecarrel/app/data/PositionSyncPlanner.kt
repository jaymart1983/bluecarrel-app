package dev.bluecarrel.app.data

import kotlin.math.roundToInt

/**
 * Pure decision logic for bidirectional, strictly forward-only reading-position sync
 * between the X4 Pro reader, the phone's built-in reader, and kosync.
 *
 * Invariants:
 *  - Neither the reader nor kosync is ever moved backwards.
 *  - Every push to the reader is strictly ahead of what the reader currently holds
 *    (and the firmware independently enforces forward-only + prompts the user).
 *  - A book marked "start fresh" suppresses server->reader pushes until the user
 *    actually reads past 0% on the reader.
 */
object PositionSyncPlanner {

    data class DevicePosition(
        val filename: String,
        val location: String?,
        val savedAt: Long,
        val percent: Float,
    )

    data class LocalAppPosition(
        val spine: Int,
        val spineCount: Int,
        val spineFrac: Float,
        val percent: Float,
        val setAt: Long,
    )

    data class DevicePush(
        val filename: String,
        val timestamp: Long,
        val percent: Float,
        val spine: Int? = null,
        val spineFrac: Float? = null,
        val spineCount: Int? = null,
    )

    data class ServerPush(
        val location: String,
        val percent: Float,
        val setAt: Long,
        val source: String,
        val spine: Int? = null,
        val spineFrac: Float? = null,
        val spineCount: Int? = null,
    )

    data class Plan(
        val pushToDevice: DevicePush? = null,
        val pushToServer: ServerPush? = null,
        val forgetStartFresh: Boolean = false,
        val skippedNoClock: Boolean = false,
        val skippedOlder: Boolean = false,
        val skippedNotAhead: Boolean = false,
    )

    /** Quantizes a 0..1 fraction to 4 decimal places (basis points) to avoid float-noise flips. */
    fun quantize(pct: Float): Int = (pct.coerceIn(0f, 1f) * 10_000f).roundToInt()

    fun plan(
        device: DevicePosition,
        remote: Progress?,
        localApp: LocalAppPosition?,
        isStartFresh: Boolean,
        nowEpochSec: Long,
    ): Plan {
        val deviceBp = quantize(device.percent)
        val deviceHasClock = device.savedAt >= Progress.PLAUSIBLE_EPOCH && !device.location.isNullOrBlank()
        val forgetFresh = isStartFresh && deviceBp > 0

        // --- 1. Pick the furthest-ahead non-device candidate (remote kosync vs phone reader) ---
        val remoteBp = remote?.let { quantize(it.percentage) } ?: 0
        val appBp = localApp?.let { quantize(it.percent) } ?: 0

        val remotePayload = remote?.payloadJson()
        val remoteSpine = remotePayload?.optInt("spine", -1)?.takeIf { it >= 0 }
        val remoteSpineN = remotePayload?.optInt("spine_n", 0)?.takeIf { it > 0 }
        val remoteSpineFrac = remotePayload?.optDouble("spine_frac", 0.0)?.toFloat()?.coerceIn(0f, 1f)

        data class Candidate(
            val bp: Int,
            val percent: Float,
            val setAt: Long,
            val spine: Int?,
            val spineFrac: Float?,
            val spineCount: Int?,
        )

        val remoteCand = if (remote != null && remoteBp > 0) {
            Candidate(
                bp = remoteBp,
                percent = remote.percentage.coerceIn(0f, 1f),
                setAt = remote.ageStamp.takeIf { it >= Progress.PLAUSIBLE_EPOCH } ?: nowEpochSec,
                spine = if (remoteSpine != null && remoteSpineN != null) remoteSpine else null,
                spineFrac = if (remoteSpine != null && remoteSpineN != null) remoteSpineFrac else null,
                spineCount = if (remoteSpine != null && remoteSpineN != null) remoteSpineN else null,
            )
        } else null

        val appCand = if (localApp != null && appBp > 0 && localApp.setAt >= Progress.PLAUSIBLE_EPOCH) {
            Candidate(
                bp = appBp,
                percent = localApp.percent.coerceIn(0f, 1f),
                setAt = localApp.setAt,
                spine = localApp.spine.takeIf { it >= 0 && localApp.spineCount > 0 },
                spineFrac = localApp.spineFrac.coerceIn(0f, 1f),
                spineCount = localApp.spineCount.takeIf { it > 0 },
            )
        } else null

        val bestExternal = listOfNotNull(remoteCand, appCand)
            .maxWithOrNull(compareBy<Candidate>({ it.bp }, { it.setAt }))

        // --- 2. Should we push a forward jump to the reader? ---
        // Strictly forward-only (bp > deviceBp), never when startFresh is active,
        // and either the reader has no stamped position yet or external is newer.
        val pushToDevice = if (!isStartFresh && bestExternal != null && bestExternal.bp > deviceBp) {
            val externalNewerOrDeviceUnopened = !deviceHasClock || bestExternal.setAt > device.savedAt
            if (externalNewerOrDeviceUnopened) {
                DevicePush(
                    filename = device.filename,
                    // Ensure the timestamp strictly exceeds the reader's savedAt when the reader
                    // had an older/equal clock so the firmware accepts the forward jump.
                    timestamp = if (deviceHasClock) maxOf(bestExternal.setAt, device.savedAt + 1) else bestExternal.setAt,
                    percent = bestExternal.percent,
                    spine = bestExternal.spine,
                    spineFrac = bestExternal.spineFrac,
                    spineCount = bestExternal.spineCount,
                )
            } else null
        } else null

        // --- 3. Should we publish the newest local progress (reader or phone app) to kosync? ---
        // Check if phone app itself is ahead of both reader and remote first.
        val appAheadOfDevice = appCand != null && appBp > deviceBp
        val appAheadOfRemote = appCand != null &&
            (remote == null || (appCand.setAt > remote.ageStamp && appBp >= remoteBp) || appBp > remoteBp)

        if (appAheadOfDevice && appAheadOfRemote && localApp != null) {
            return Plan(
                pushToDevice = pushToDevice,
                pushToServer = ServerPush(
                    location = "",
                    percent = localApp.percent.coerceIn(0f, 1f),
                    setAt = localApp.setAt,
                    source = "app",
                    spine = localApp.spine.takeIf { it >= 0 && localApp.spineCount > 0 },
                    spineFrac = localApp.spineFrac.coerceIn(0f, 1f),
                    spineCount = localApp.spineCount.takeIf { it > 0 },
                ),
                forgetStartFresh = forgetFresh,
            )
        }

        if (!deviceHasClock) {
            return Plan(
                pushToDevice = pushToDevice,
                forgetStartFresh = forgetFresh,
                skippedNoClock = !device.location.isNullOrBlank(),
            )
        }

        if (remote != null && remote.ageStamp >= device.savedAt) {
            return Plan(
                pushToDevice = pushToDevice,
                forgetStartFresh = forgetFresh,
                skippedOlder = true,
            )
        }

        if (remote != null && deviceBp < remoteBp) {
            return Plan(
                pushToDevice = pushToDevice,
                forgetStartFresh = forgetFresh,
                skippedNotAhead = true,
            )
        }

        return Plan(
            pushToDevice = pushToDevice,
            pushToServer = ServerPush(
                location = device.location!!,
                percent = device.percent.coerceIn(0f, 1f),
                setAt = device.savedAt,
                source = "reader",
            ),
            forgetStartFresh = forgetFresh,
        )
    }
}
