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
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RectF
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlin.math.hypot

class LinkerAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: LinkerAccessibilityService? = null
        @Volatile var currentAppPkg: String = ""
        @Volatile var currentAppName: String = ""
        @Volatile var currentBrowserUrl: String = ""
        var onForegroundChanged: (() -> Unit)? = null
        @Volatile var localPointerMode: Boolean = false
        @Volatile var floatingButtonEnabled: Boolean = false
        var onLocalPointerStateChanged: ((Boolean, Boolean) -> Unit)? = null
        var onLocalPointerUiSync: (() -> Unit)? = null

        private const val PREF_PTR = "linkerdroid_local_pointer"
        private const val KEY_FLOATING_ENABLED = "floating_btn_enabled"

        fun isFloatingEnabledPref(ctx: Context): Boolean =
            ctx.applicationContext.getSharedPreferences(PREF_PTR, Context.MODE_PRIVATE)
                .getBoolean(KEY_FLOATING_ENABLED, false)

        fun saveFloatingEnabledPref(ctx: Context, enabled: Boolean) {
            ctx.applicationContext.getSharedPreferences(PREF_PTR, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_FLOATING_ENABLED, enabled)
                .apply()
        }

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
    private var localVisualView: LocalLaserPointerView? = null
    private var floatingView: FloatingPointerToggleView? = null
    private var floatingLp: WindowManager.LayoutParams? = null
    private var savedFloatingX: Int? = null
    private var savedFloatingY: Int? = null
    private var remoteGestureDepth = 0

    private var volUpPressed = false
    private var volDownPressed = false
    private var volUpDownAt = 0L
    private var volDownDownAt = 0L
    private var comboHandled = false
    private var screenOffRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF && localPointerMode) {
                setLocalPointerMode(false, "画面OFFにより自動解除")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        floatingButtonEnabled = isFloatingEnabledPref(this)
        if (!screenOffRegistered) {
            try {
                ContextCompat.registerReceiver(
                    this,
                    screenOffReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                screenOffRegistered = true
            } catch (_: Throwable) {}
        }
        mainHandler.post {
            if (floatingButtonEnabled) updateFloatingButtonOverlay()
            notifyPointerStateChanged()
        }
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

    override fun onMotionEvent(event: MotionEvent) {
        if (!localPointerMode) return
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) return
        val action = event.actionMasked

        // マウスのスクロールボタン（ホイール押し込み / 中クリック）で即解除
        val isMiddlePress = (action == MotionEvent.ACTION_BUTTON_PRESS && event.actionButton == MotionEvent.BUTTON_TERTIARY) ||
            (action == MotionEvent.ACTION_DOWN && (event.buttonState and MotionEvent.BUTTON_TERTIARY) != 0)
        if (isMiddlePress) {
            setLocalPointerMode(false, "🔓 ホイール押し込みで解除しました")
            return
        }

        val mx = if (event.rawX != 0f || event.rawY != 0f) event.rawX else event.x
        val my = if (event.rawX != 0f || event.rawY != 0f) event.rawY else event.y

        // フローティングボタン上でのマウスクリックでも解除（実スクリーン座標で判定）
        if (action == MotionEvent.ACTION_DOWN) {
            val fv = floatingView
            if (fv != null && fv.width > 0 && fv.height > 0) {
                val loc = IntArray(2)
                fv.getLocationOnScreen(loc)
                val inBtn = mx >= loc[0].toFloat() &&
                    mx <= (loc[0] + fv.width).toFloat() &&
                    my >= loc[1].toFloat() &&
                    my <= (loc[1] + fv.height).toFloat()
                if (inBtn) {
                    setLocalPointerMode(false, "🔓 フローティングから解除しました")
                    return
                }
            }
        }
        localVisualView?.handleMouseMotion(action, mx, my)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val ev = event ?: return super.onKeyEvent(event)
        val code = ev.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(ev)
        }
        val now = SystemClock.uptimeMillis()
        if (volUpPressed && now - volUpDownAt > 1800L) volUpPressed = false
        if (volDownPressed && now - volDownDownAt > 1800L) volDownPressed = false

        when (ev.action) {
            KeyEvent.ACTION_DOWN -> {
                if (code == KeyEvent.KEYCODE_VOLUME_UP) {
                    if (!volUpPressed) volUpDownAt = now
                    volUpPressed = true
                } else {
                    if (!volDownPressed) volDownDownAt = now
                    volDownPressed = true
                }
                if (localPointerMode && volUpPressed && volDownPressed && !comboHandled) {
                    comboHandled = true
                    setLocalPointerMode(false, "音量上下同時押しで解除しました")
                    return true
                }
                if (localPointerMode && comboHandled) return true
            }
            KeyEvent.ACTION_UP -> {
                if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpPressed = false
                if (code == KeyEvent.KEYCODE_VOLUME_DOWN) volDownPressed = false
                if (!volUpPressed && !volDownPressed && comboHandled) {
                    comboHandled = false
                    return true
                }
            }
        }
        return super.onKeyEvent(ev)
    }

    override fun onDestroy() {
        if (screenOffRegistered) {
            try { unregisterReceiver(screenOffReceiver) } catch (_: Throwable) {}
            screenOffRegistered = false
        }
        removePointerOverlay()
        applyMouseIntercept(false)
        removeLocalPointerOverlay()
        removeFloatingButtonOverlay()
        localPointerMode = false
        if (instance === this) instance = null
        notifyPointerStateChanged()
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
        dispatchRemoteGesture(gesture, 380L)
    }

    fun performSwipe(rx1: Float, ry1: Float, rx2: Float, ry2: Float, duration: Long = 220L) {
        val (w, h) = screenSize()
        val x1 = (rx1.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
        val y1 = (ry1.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
        val x2 = (rx2.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
        val y2 = (ry2.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val safeDur = duration.coerceIn(60L, 1200L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, safeDur))
            .build()
        dispatchRemoteGesture(gesture, safeDur + 420L)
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

    private fun notifyPointerStateChanged() {
        val ptr = localPointerMode
        val flt = floatingButtonEnabled
        mainHandler.post {
            floatingView?.invalidate()
            try { onLocalPointerStateChanged?.invoke(ptr, flt) } catch (_: Throwable) {}
            try { WebRtcScreenHost.onHostUiUpdate?.invoke() } catch (_: Throwable) {}
            try { onLocalPointerUiSync?.invoke() } catch (_: Throwable) {}
        }
    }

    private fun vibratePointerFeedback(ms: Long) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(ms)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun safeRemoveView(v: View) {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try {
            wm.removeViewImmediate(v)
        } catch (_: Throwable) {
            try { wm.removeView(v) } catch (_: Throwable) {}
        }
    }

    private fun applyMouseIntercept(enabled: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return false
        }
        return try {
            val info = serviceInfo ?: return false
            val target = if (enabled) InputDevice.SOURCE_MOUSE else 0
            if (info.getMotionEventSources() != target) {
                info.setMotionEventSources(target)
                serviceInfo = info
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun toggleLocalPointerMode(sourceLabel: String = "") {
        val next = !localPointerMode
        val msg = if (next) {
            "🖱️ マウスレーザーON（ホイール押し込み／音量↑↓で解除）"
        } else {
            if (sourceLabel.isNotEmpty()) "🔓 マウスレーザー解除（$sourceLabel）" else "🔓 マウスレーザー解除"
        }
        setLocalPointerMode(next, msg)
    }

    fun setLocalPointerMode(enabled: Boolean, toastMsg: String? = null) {
        mainHandler.post {
            if (enabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                Toast.makeText(this, "BluetoothマウスレーザーモードはAndroid 14以降で利用できます", Toast.LENGTH_LONG).show()
                return@post
            }
            if (localPointerMode == enabled) {
                if (enabled) {
                    if (localVisualView == null) showLocalPointerOverlay()
                    applyMouseIntercept(true)
                }
                notifyPointerStateChanged()
                return@post
            }
            localPointerMode = enabled
            if (enabled) {
                showLocalPointerOverlay()
                val ok = applyMouseIntercept(true)
                if (!ok) {
                    localPointerMode = false
                    removeLocalPointerOverlay()
                    Toast.makeText(this, "マウスイベントの取得に失敗しました（ユーザー補助を再ONしてください）", Toast.LENGTH_LONG).show()
                    notifyPointerStateChanged()
                    return@post
                }
                vibratePointerFeedback(55L)
            } else {
                applyMouseIntercept(false)
                removeLocalPointerOverlay()
                vibratePointerFeedback(95L)
            }
            if (!toastMsg.isNullOrBlank()) {
                Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
            }
            notifyPointerStateChanged()
        }
    }

    fun setFloatingButtonEnabled(enabled: Boolean) {
        floatingButtonEnabled = enabled
        saveFloatingEnabledPref(this, enabled)
        mainHandler.post {
            if (enabled) {
                updateFloatingButtonOverlay()
            } else {
                removeFloatingButtonOverlay()
            }
            notifyPointerStateChanged()
        }
    }

    private fun showLocalPointerOverlay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        // 表示専用レイヤーのみ（常に FLAG_NOT_TOUCHABLE ＋ 画面端まで拡張して座標ズレを解消）
        if (localVisualView == null) {
            try {
                val vis = LocalLaserPointerView(this)
                val visLp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fitInsetsTypes = 0
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
                wm.addView(vis, visLp)
                localVisualView = vis
                if (floatingButtonEnabled) {
                    bringFloatingButtonToFront()
                }
            } catch (_: Throwable) {
                localPointerMode = false
            }
        }
    }

    private fun removeLocalPointerOverlay() {
        val vis = localVisualView
        localVisualView = null
        if (vis != null) safeRemoveView(vis)
    }

    private fun bringFloatingButtonToFront() {
        if (!floatingButtonEnabled) return
        if (floatingView != null) {
            removeFloatingButtonOverlay()
        }
        updateFloatingButtonOverlay()
    }

    private fun updateFloatingButtonOverlay() {
        if (!floatingButtonEnabled) return
        if (floatingView != null) {
            floatingView?.invalidate()
            return
        }
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            val sizePx = (52f * density).toInt().coerceAtLeast(96)
            val marginPx = (12f * density).toInt()
            val (w, h) = screenSize()
            val initX = savedFloatingX ?: (w.toInt() - sizePx - marginPx).coerceAtLeast(0)
            val initY = savedFloatingY ?: (h * 0.42f).toInt().coerceAtLeast(140)
            val lp = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initX.coerceIn(0, (w.toInt() - sizePx).coerceAtLeast(0))
                y = initY.coerceIn(0, (h.toInt() - sizePx).coerceAtLeast(0))
            }
            val v = FloatingPointerToggleView(
                ctx = this,
                lp = lp,
                wm = wm,
                screenBounds = { screenSize() },
                isActive = { localPointerMode },
                onPositionChanged = { nx, ny -> savedFloatingX = nx; savedFloatingY = ny },
                onTap = { toggleLocalPointerMode("フローティング") }
            )
            wm.addView(v, lp)
            floatingView = v
            floatingLp = lp
        } catch (_: Throwable) {}
    }

    private fun removeFloatingButtonOverlay() {
        val v = floatingView ?: return
        floatingView = null
        floatingLp = null
        safeRemoveView(v)
    }

    private fun setFloatingPassThrough(passThrough: Boolean) {
        val fv = floatingView ?: return
        val flp = floatingLp ?: return
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val newFlags = if (passThrough) {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            baseFlags
        }
        if (flp.flags != newFlags) {
            flp.flags = newFlags
            try {
                (getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(fv, flp)
            } catch (_: Throwable) {}
        }
    }

    private fun dispatchRemoteGesture(gesture: GestureDescription, fallbackMs: Long) {
        mainHandler.post {
            val hasFloating = (floatingView != null)
            if (!hasFloating) {
                try { dispatchGesture(gesture, null, null) } catch (_: Throwable) {}
                return@post
            }
            remoteGestureDepth++
            setFloatingPassThrough(true)
            var finished = false
            val onDone = Runnable {
                if (finished) return@Runnable
                finished = true
                remoteGestureDepth = (remoteGestureDepth - 1).coerceAtLeast(0)
                if (remoteGestureDepth == 0) {
                    setFloatingPassThrough(false)
                }
            }
            mainHandler.postDelayed(onDone, fallbackMs)
            try {
                val cb = object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        mainHandler.post(onDone)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        mainHandler.post(onDone)
                    }
                }
                val ok = dispatchGesture(gesture, cb, mainHandler)
                if (!ok) mainHandler.post(onDone)
            } catch (_: Throwable) {
                mainHandler.post(onDone)
            }
        }
    }

    private data class TrailPt(val x: Float, val y: Float, val timeMs: Long, val breakLine: Boolean)

    private class LocalLaserPointerView(ctx: Context) : View(ctx) {
        private val trail = ArrayList<TrailPt>(96)
        private val viewLoc = IntArray(2)
        private var hasPointer = false
        private var isClicking = false
        private var curX = -1f
        private var curY = -1f
        private var lastMoveAt = 0L
        private val density = ctx.resources.displayMetrics.density

        private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#55FF2A6D")
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B80B1120")
            style = Paint.Style.FILL
        }
        private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCFF2A6D")
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11f * density
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        private val trailGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF2A6D")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val trailCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#55FF2A6D")
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFFF2A6D")
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val badgeRect = RectF()

        fun handleMouseMotion(action: Int, rawX: Float, rawY: Float) {
            getLocationOnScreen(viewLoc)
            val x = rawX - viewLoc[0].toFloat()
            val y = rawY - viewLoc[1].toFloat()
            val now = SystemClock.uptimeMillis()
            val gapBreak = !hasPointer || (now - lastMoveAt > 220L)
            when (action) {
                MotionEvent.ACTION_HOVER_ENTER,
                MotionEvent.ACTION_HOVER_MOVE,
                MotionEvent.ACTION_MOVE -> {
                    hasPointer = true
                    curX = x
                    curY = y
                    lastMoveAt = now
                    trail.add(TrailPt(x, y, now, gapBreak))
                    if (trail.size > 90) trail.removeAt(0)
                    invalidate()
                }
                MotionEvent.ACTION_DOWN -> {
                    hasPointer = true
                    isClicking = true
                    curX = x
                    curY = y
                    lastMoveAt = now
                    trail.add(TrailPt(x, y, now, gapBreak))
                    if (trail.size > 90) trail.removeAt(0)
                    invalidate()
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    isClicking = false
                    curX = x
                    curY = y
                    invalidate()
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    isClicking = false
                    invalidate()
                }
            }
        }

        private fun resolveSafeTopOffset(): Float {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val ins = rootWindowInsets?.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
                )
                if (ins != null && ins.top > 0) {
                    return ins.top.toFloat() + (8f * density)
                }
            }
            return 44f * density
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = SystemClock.uptimeMillis()
            val lifeMs = 460L
            while (trail.isNotEmpty() && now - trail[0].timeMs > lifeMs) {
                trail.removeAt(0)
            }

            val half = framePaint.strokeWidth * 0.5f
            canvas.drawRect(half, half, width - half, height - half, framePaint)

            val label = "🖱️ マウスレーザー中（ホイール押込／音量↑↓で解除）"
            val tw = badgeTextPaint.measureText(label)
            val padH = 12f * density
            val pillH = 26f * density
            val cx = width * 0.5f
            val topY = resolveSafeTopOffset()
            badgeRect.set(cx - tw * 0.5f - padH, topY, cx + tw * 0.5f + padH, topY + pillH)
            canvas.drawRoundRect(badgeRect, pillH * 0.5f, pillH * 0.5f, badgeBgPaint)
            canvas.drawRoundRect(badgeRect, pillH * 0.5f, pillH * 0.5f, badgeBorderPaint)
            val textY = badgeRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) * 0.5f
            canvas.drawText(label, cx, textY, badgeTextPaint)

            // 少し残像が残るレーザー軌跡
            for (i in 1 until trail.size) {
                val p0 = trail[i - 1]
                val p1 = trail[i]
                if (p1.breakLine) continue
                val age = (now - p1.timeMs).coerceIn(0L, lifeMs)
                val ratio = 1f - (age.toFloat() / lifeMs.toFloat())
                val alpha = (ratio * 220f).toInt().coerceIn(0, 220)
                trailGlowPaint.alpha = alpha
                trailGlowPaint.strokeWidth = (4f + 10f * ratio) * density
                canvas.drawLine(p0.x, p0.y, p1.x, p1.y, trailGlowPaint)
                trailCorePaint.alpha = (ratio * 240f).toInt().coerceIn(0, 240)
                trailCorePaint.strokeWidth = (1.5f + 3.5f * ratio) * density
                canvas.drawLine(p0.x, p0.y, p1.x, p1.y, trailCorePaint)
            }

            // マウスカーソル先端にぴったり重なる赤いレーザー光点（クリック時はひと回り強調）
            if (hasPointer && curX >= 0f && curY >= 0f) {
                val haloR = (if (isClicking) 32f else 22f) * density
                val ringR = (if (isClicking) 18f else 12f) * density
                val coreR = (if (isClicking) 7f else 5f) * density
                canvas.drawCircle(curX, curY, haloR, haloPaint)
                canvas.drawCircle(curX, curY, ringR, ringPaint)
                canvas.drawCircle(curX, curY, coreR, corePaint)
            }

            if (trail.isNotEmpty()) {
                postInvalidateOnAnimation()
            }
        }
    }

    private class FloatingPointerToggleView(
        ctx: Context,
        private val lp: WindowManager.LayoutParams,
        private val wm: WindowManager,
        private val screenBounds: () -> Pair<Float, Float>,
        private val isActive: () -> Boolean,
        private val onPositionChanged: (Int, Int) -> Unit,
        private val onTap: () -> Unit
    ) : View(ctx) {
        private val density = ctx.resources.displayMetrics.density
        private val touchSlop = 10f * density
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var dragged = false

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 9.5f * density
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    dragged = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragged && hypot(dx.toDouble(), dy.toDouble()) > touchSlop.toDouble()) {
                        dragged = true
                    }
                    if (dragged) {
                        val (sw, sh) = screenBounds()
                        val maxX = (sw.toInt() - width).coerceAtLeast(0)
                        val maxY = (sh.toInt() - height).coerceAtLeast(0)
                        lp.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        lp.y = (startY + dy.toInt()).coerceIn(0, maxY)
                        onPositionChanged(lp.x, lp.y)
                        try { wm.updateViewLayout(this, lp) } catch (_: Throwable) {}
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        onTap()
                        invalidate()
                    }
                    return true
                }
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val active = isActive()
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = (minOf(width, height) * 0.5f) - (2.5f * density)

            bgPaint.color = if (active) Color.parseColor("#E6E11D48") else Color.parseColor("#CC0F172A")
            borderPaint.color = if (active) Color.parseColor("#FFFFFFFF") else Color.parseColor("#FF38BDF8")
            canvas.drawCircle(cx, cy, r, bgPaint)
            canvas.drawCircle(cx, cy, r, borderPaint)

            dotPaint.color = if (active) Color.WHITE else Color.parseColor("#FF2A6D")
            canvas.drawCircle(cx, cy - 5f * density, 6f * density, dotPaint)
            canvas.drawText(if (active) "ON" else "見る専", cx, cy + 12f * density, subTextPaint)
        }
    }
}
