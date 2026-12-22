package com.astetris.linkerdroid

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class LinkerAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: LinkerAccessibilityService? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() { super.onServiceConnected(); instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() { if (instance == this) instance = null; super.onDestroy() }

    private fun screenSize(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width().toFloat() to b.height().toFloat()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
        }
    }

    fun performTap(xRatio: Float, yRatio: Float) {
        mainHandler.post {
            try {
                val (w, h) = screenSize()
                val path = Path().apply { moveTo(xRatio.coerceIn(0.01f, 0.99f) * w, yRatio.coerceIn(0.01f, 0.99f) * h) }
                dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 65L)).build(), null, null)
            } catch (_: Exception) {}
        }
    }

    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 240L) {
        mainHandler.post {
            try {
                val (w, h) = screenSize()
                val path = Path().apply {
                    moveTo(x1.coerceIn(0.01f, 0.99f) * w, y1.coerceIn(0.01f, 0.99f) * h)
                    lineTo(x2.coerceIn(0.01f, 0.99f) * w, y2.coerceIn(0.01f, 0.99f) * h)
                }
                dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 1200L))).build(), null, null)
            } catch (_: Exception) {}
        }
    }

    fun performNav(action: String) {
        mainHandler.post {
            try {
                when (action) {
                    "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                    "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                    "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                    "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                    "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                }
            } catch (_: Exception) {}
        }
    }

    fun inputText(text: String) {
        mainHandler.post {
            try {
                val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@post
                val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
                if (!focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("LinkerDroid", text))
                    focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
            } catch (_: Exception) {}
        }
    }
}
