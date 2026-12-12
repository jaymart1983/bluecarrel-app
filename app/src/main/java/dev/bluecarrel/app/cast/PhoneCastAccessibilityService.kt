package dev.bluecarrel.app.cast

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * AccessibilityService powering Local Phone App Casting:
 *  - Tracks the current foreground app package so [PhoneCastService] knows when to reopen
 *    the chosen reading app (Kindle / Kobo / Libby) before turning a page.
 *  - Dispatches clean right-edge / left-edge tap gestures for page turns.
 */
class PhoneCastAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()?.trim().orEmpty()
            if (pkg.isNotEmpty() && pkg !in IGNORED_PACKAGES) {
                _foregroundPackage.value = pkg
            }
        }
    }

    override fun onInterrupt() {
        // No ongoing speech/feedback to interrupt.
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        _connected.value = false
    }

    /** Dispatches a single tap at ([x], [y]) with a crisp 45ms press duration. */
    suspend fun tapAt(x: Float, y: Float, durationMs: Long = 45L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(20L, 250L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return withTimeoutOrNull(2_000L) {
            suspendCancellableCoroutine { cont ->
                val accepted = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null,
                )
                if (!accepted && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    /** Turns to the next page by tapping the right margin (90% X, 50% Y). */
    suspend fun tapNextPage(screenWidth: Int, screenHeight: Int): Boolean {
        val x = (screenWidth.coerceAtLeast(100) * 0.90f)
        val y = (screenHeight.coerceAtLeast(100) * 0.50f)
        return tapAt(x, y)
    }

    /** Turns to the previous page by tapping the left margin (10% X, 50% Y). */
    suspend fun tapPreviousPage(screenWidth: Int, screenHeight: Int): Boolean {
        val x = (screenWidth.coerceAtLeast(100) * 0.10f)
        val y = (screenHeight.coerceAtLeast(100) * 0.50f)
        return tapAt(x, y)
    }

    companion object {
        private val IGNORED_PACKAGES = setOf(
            "com.android.systemui",
            "android",
        )

        @Volatile
        var instance: PhoneCastAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        private val _foregroundPackage = MutableStateFlow<String?>(null)
        val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

        /** True when this accessibility service is enabled in system settings or actively connected. */
        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabled = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
            }.getOrNull().orEmpty()
            val expected = ComponentName(context, PhoneCastAccessibilityService::class.java).flattenToString()
            val shortName = ComponentName(context, PhoneCastAccessibilityService::class.java).flattenToShortString()
            return enabled.split(':').any {
                it.equals(expected, ignoreCase = true) || it.equals(shortName, ignoreCase = true)
            }
        }
    }
}
