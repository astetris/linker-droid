package com.astetris.linkerdroid

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class LinkerAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: LinkerAccessibilityService? = null
        @Volatile var currentAppPkg: String = ""
        @Volatile var currentAppName: String = ""
        @Volatile var currentBrowserUrl: String = ""
        var onForegroundChanged: (() -> Unit)? = null

        private val BROWSER_URL_IDS = mapOf(
            "com.android.chrome" to "com.android.chrome:id/url_bar",
            "com.chrome.beta" to "com.chrome.beta:id/url_bar",
            "com.chrome.dev" to "com.chrome.dev:id/url_bar",
            "com.brave.browser" to "com.brave.browser:id/url_bar",
            "com.microsoft.emmx" to "com.microsoft.emmx:id/url_bar",
            "com.sec.android.app.sbrowser" to "com.sec.android.app.sbrowser:id/location_bar_edit_text",
            "org.mozilla.firefox" to "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
            "com.opera.browser" to "com.opera.browser:id/url_field",
            "com.vivaldi.browser" to "com.vivaldi.browser:id/url_bar",
            "com.duckduckgo.mobile.android" to "com.duckduckgo.mobile.android:id/omnibarTextInput",
            "com.kiwibrowser.browser" to "com.kiwibrowser.browser:id/url_bar"
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pointerView: LaserPointerOverlayView? = null
    private var hidePointerRunnable: Runnable? = null
    private var lastUrlScanAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val ev = event ?: return
        val pkg = ev.packageName?.toString()?.trim() ?: return
        if (pkg.isEmpty() || pkg == "com.android.systemui") return

        var changed = false
        if (ev.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != currentAppPkg) {
            currentAppPkg = pkg
            currentAppName = resolveAppLabel(pkg)
            if (!BROWSER_URL_IDS.containsKey(pkg) && !pkg.contains("browser") && !pkg.contains("chrome")) {
                currentBrowserUrl = ""
            }
            changed = true
        }

        val now = System.currentTimeMillis()
        val isBrowser = BROWSER_URL_IDS.containsKey(pkg) || pkg.contains("browser") || pkg.contains("chrome")
        if (isBrowser && (changed || now - lastUrlScanAt > 900L)) {
            lastUrlScanAt = now
            val extracted = extractBrowserUrl(pkg)
            if (extracted.isNotEmpty() && extracted != currentBrowserUrl) {
                currentBrowserUrl = extracted
                changed = true
            }
        }

        if (changed) {
            onForegroundChanged?.invoke()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        removePointerOverlay()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun resolveAppLabel(pkg: String): String {
        return try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Throwable) {
            pkg
        }
    }

    private fun normalizeUrl(raw: String?): String {
        val t = raw?.trim() ?: return ""
        if (t.isEmpty() || t.contains(" ") || t.length > 500) return ""
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        if (Regex("^[a-zA-Z0-9-]+(\\.[a-zA-Z0-9-]+)+(/.*)?$").matches(t)) {
            return "https://$t"
        }
        return ""
    }

    private fun extractBrowserUrl(pkg: String): String {
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return ""
        try {
            val knownId = BROWSER_URL_IDS[pkg]
            if (knownId != null) {
                val nodes = root.findAccessibilityNodeInfosByViewId(knownId)
                if (!nodes.isNullOrEmpty()) {
                    val found = normalizeUrl(nodes[0].text?.toString())
                    if (found.isNotEmpty()) return found
                }
            }
            return findUrlInNode(root, 0)
        } catch (_: Throwable) {
            return ""
        } finally {
            try { root.recycle() } catch (_: Throwable) {}
        }
    }

    private fun findUrlInNode(node: AccessibilityNodeInfo?, depth: Int): String {
        if (node == null || depth > 7) return ""
        val cls = node.className?.toString() ?: ""
        val idName = node.viewIdResourceName ?: ""
        if (idName.contains("url") || idName.contains("omnibar") || idName.contains("location_bar") || cls.contains("EditText")) {
            val u = normalizeUrl(node.text?.toString())
            if (u.isNotEmpty()) return u
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = findUrlInNode(child, depth + 1)
            try { child.recycle() } catch (_: Throwable) {}
            if (res.isNotEmpty()) return res
        }
        return ""
    }

    private fun screenSize(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width().toFloat().coerceAtLeast(1f) to b.height().toFloat().coerceAtLeast(1f)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels.toFloat().coerceAtLeast(1f) to dm.heightPixels.toFloat().coerceAtLeast(1f)
        }
    }

    fun performTap(rx: Float, ry: Float) {
        val (w, h) = screenSize()
        val x = (rx.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
        val y = (ry.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 45L))
            .build()
        mainHandler.post { try { dispatchGesture(gesture, null, null) } catch (_: Throwable) {} }
    }

    fun performSwipe(rx1: Float, ry1: Float, rx2: Float, ry2: Float, duration: Long = 220L) {
        val (w, h) = screenSize()
        val x1 = (rx1.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
        val y1 = (ry1.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
        val x2 = (rx2.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
        val y2 = (ry2.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration.coerceIn(60L, 1200L)))
            .build()
        mainHandler.post { try { dispatchGesture(gesture, null, null) } catch (_: Throwable) {} }
    }

    fun performNav(action: String) {
        mainHandler.post {
            try {
                when (action) {
                    "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                    "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                    "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                    "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                    "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    fun inputText(text: String) {
        if (text.isEmpty()) return
        mainHandler.post {
            try {
                val root = rootInActiveWindow ?: return@post
                val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
                if (target != null) {
                    val existing = target.text?.toString() ?: ""
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
                    }
                    target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }
            } catch (_: Throwable) {}
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    // 見る専レーザーポインターを相手スマホ画面上にオーバーレイ表示（追加権限不要）
    fun showLaserPointer(rx: Float, ry: Float, label: String = "") {
        mainHandler.post {
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                if (pointerView == null) {
                    val v = LaserPointerOverlayView(this)
                    val lp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply { gravity = Gravity.TOP or Gravity.START }
                    wm.addView(v, lp)
                    pointerView = v
                }
                pointerView?.updatePoint(rx.coerceIn(0f, 1f), ry.coerceIn(0f, 1f), label)
                hidePointerRunnable?.let { mainHandler.removeCallbacks(it) }
                val r = Runnable { removePointerOverlay() }
                hidePointerRunnable = r
                mainHandler.postDelayed(r, 2600L)
            } catch (_: Throwable) {}
        }
    }

    private fun removePointerOverlay() {
        hidePointerRunnable?.let { mainHandler.removeCallbacks(it) }
        hidePointerRunnable = null
        val v = pointerView ?: return
        pointerView = null
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (_: Throwable) {}
    }

    private class LaserPointerOverlayView(ctx: Context) : View(ctx) {
        private var px = -1f
        private var py = -1f
        private var label = ""
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF2A6D")
            style = Paint.Style.STROKE
            strokeWidth = 7f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCFF2A6D")
            style = Paint.Style.FILL
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC0B1120")
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 34f
            isFakeBoldText = true
        }

        fun updatePoint(rx: Float, ry: Float, lbl: String) {
            px = rx; py = ry; label = lbl
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (px < 0f || py < 0f) return
            val cx = width * px
            val cy = height * py
            canvas.drawCircle(cx, cy, 44f, ringPaint)
            canvas.drawCircle(cx, cy, 18f, dotPaint)
            if (label.isNotBlank()) {
                val tw = textPaint.measureText(label)
                val bx = (cx - tw / 2f - 18f).coerceIn(12f, (width - tw - 48f).coerceAtLeast(12f))
                val by = (cy - 68f).coerceAtLeast(60f)
                canvas.drawRoundRect(bx, by - 36f, bx + tw + 36f, by + 12f, 18f, 18f, bgPaint)
                canvas.drawText(label, bx + 18f, by - 2f, textPaint)
            }
        }
    }
}
