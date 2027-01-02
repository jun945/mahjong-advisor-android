package com.mahjongadvisor.app.autoplay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/**
 * Root-free Android AccessibilityService that dispatches tap / double-tap gestures
 * on behalf of the user when Auto-Play is explicitly enabled.
 *
 * Strictly opt-in (OFF by default) and intended for offline practice / friend entertainment rooms.
 */
class AutoPlayAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoPlayAccessibilityService? = null
            private set

        val isConnected: Boolean
            get() = instance != null
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Vision-driven via ScreenCaptureService; no UI-tree snooping required.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun tap(x: Float, y: Float, onDone: ((Boolean) -> Unit)? = null) {
        if (x < 2f || y < 2f) {
            onDone?.invoke(false)
            return
        }
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 48L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        mainHandler.post {
            val ok = runCatching {
                dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onDone?.invoke(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onDone?.invoke(false)
                    }
                }, mainHandler)
            }.getOrDefault(false)
            if (!ok) onDone?.invoke(false)
        }
    }

    /**
     * Double-tap with a short gap (used for discarding a tile in Tencent Happy Mahjong:
     * 1st tap selects/raises the tile, 2nd tap plays it).
     */
    fun doubleTap(x: Float, y: Float, gapMs: Long = 210L, onDone: ((Boolean) -> Unit)? = null) {
        tap(x, y) { firstOk ->
            if (!firstOk) {
                onDone?.invoke(false)
                return@tap
            }
            mainHandler.postDelayed({
                tap(x, y, onDone)
            }, gapMs)
        }
    }
}
