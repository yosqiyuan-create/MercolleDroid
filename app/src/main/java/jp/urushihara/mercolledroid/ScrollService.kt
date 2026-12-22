package jp.urushihara.mercolledroid

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * ユーザー補助サービス。やる事は3つだけ：
 *  1. 撮影中、画面をゆっくり上へスワイプする（本人が指で動かすのと同じ）
 *  2. 撮影中、浮動の「止める」ボタンを出す
 *  3. 撮影していない時、他のアプリ（フリマ等）の画面に「戻る」浮動ボタンを出す（押すとこのアプリへ戻る）
 * 画面の中身は読まない（どのアプリが前に出たかの名前だけを見る）。
 */
class ScrollService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private var countView: TextView? = null
    private var onStop: (() -> Unit)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ignoredPackages = buildIgnoredPackages()
        updateBackButton()
        main.removeCallbacks(checker)
        main.postDelayed(checker, CHECK_MS)
        // v1.2.2 前の収集が途中で止まっていたら（アプリが落ちた・端末に止められた）、残った結果とログを出す
        Thread {
            try { if (Collector.recoverIfInterrupted(this)) bringAppToFront() } catch (_: Throwable) {}
        }.start()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        main.removeCallbacks(checker)
        removeOverlayNow()
        removeBackButtonNow()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        main.removeCallbacks(checker)
        removeOverlayNow()
        removeBackButtonNow()
        instance = null
        super.onDestroy()
    }

    /** v1.2.3 他のアプリの画面がスクロールした通知の数（収集でスクロールが効いたかの目安） */
    @Volatile var scrolledEvents = 0

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && event.packageName?.toString() != packageName) scrolledEvents++
        // 「戻る」・撮影の判定は今までどおり画面が切り替わった通知だけを見る
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // このアプリ自身の浮動ボタン（戻る・止める）が出た時のイベントは「前のアプリ」に数えない。
        // 数えると、撮影開始の待ちで「フリマが前に出ていない」と見てしまう
        if (pkg == packageName && event.className?.toString() != MainActivity::class.java.name) return
        // 通知の帯・キーボード・アプリ選択の画面等は「前のアプリ」が変わったとは見ない
        if (pkg in ignoredPackages) return
        frontPkg = pkg
        frontClass = event.className?.toString()
        val home = pkg in homePackages()
        otherAppInFront = pkg != packageName && !home
        FleaTarget.onFront(this, pkg, home)
        updateBackButton()
    }
    override fun onInterrupt() {}

    // ---------- 画面の大きさ ----------
    fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    // ---------- スクロール ----------
    /**
     * 画面の [fraction]（0.4＝4割）だけ、指で上へなぞるのと同じ動きをする。
     * 最後に指を少し止めてから離すので、勢いで流れて（慣性スクロールで）進み過ぎない。
     * 呼んだスレッドで終わるまで待つ。ジェスチャーが受け付けられなかった時は false。
     */
    fun swipeUpBlocking(fraction: Float): Boolean {
        val (w, h) = screenSize()
        val x = w * 0.5f
        val startY = h * 0.72f  // 下のタブバー等を避け、一覧の中ほどからなぞる
        // 指を置いてから最初の「遊び」の分は画面が動かないので、その分だけ長くなぞる
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        val endY = (startY - h * fraction - slop).coerceAtLeast(2f)

        val move = Path().apply { moveTo(x, startY); lineTo(x, endY) }
        val first = GestureDescription.StrokeDescription(move, 0, 800, true)
        if (!dispatchAndWait(first)) return false

        val hold = Path().apply { moveTo(x, endY); lineTo(x, endY + 1f) }
        val second = first.continueStroke(hold, 0, 350, false)
        return dispatchAndWait(second)
    }

    /** v1.2.3 ユーザー補助が覚えている古い画面の文字を捨てる（Android 13 以降） */
    fun freshen() {
        try { if (Build.VERSION.SDK_INT >= 33) clearCache() } catch (_: Throwable) {}
    }

    /**
     * v1.2.3 収集用のスワイプ。横は画面幅の [xFrac]、縦は [y0]→[y1]（画面の高さの割合）を [ms] ミリ秒でなぞる。
     * [hold] なら最後に指を少し止めて慣性で流れないようにする。なぞる間は浮動ボタンを隠す（ジェスチャーが吸われないように）。
     */
    fun swipe(xFrac: Float, y0: Float, y1: Float, ms: Long, hold: Boolean, dxFrac: Float = 0f, bendFrac: Float = 0f): Boolean {
        val (w, h) = screenSize()
        val x = w * xFrac
        // v1.2.11 指は真っすぐには動かない：終わりの横位置を少しずらし、途中を少し曲げる（毎回違う）
        val xEnd = (x + w * dxFrac).coerceIn(2f, w - 2f)
        val xMid = ((x + xEnd) / 2 + w * bendFrac).coerceIn(2f, w - 2f)
        setOverlayVisibleBlocking(false)
        try {
            val path = Path().apply { moveTo(x, h * y0); quadTo(xMid, h * (y0 + y1) / 2, xEnd, h * y1) }
            if (!hold) return dispatchAndWait(GestureDescription.StrokeDescription(path, 0, ms))
            val first = GestureDescription.StrokeDescription(path, 0, ms, true)
            if (!dispatchAndWait(first)) return false
            val stay = Path().apply { moveTo(xEnd, h * y1); lineTo(xEnd, h * y1 + 1f) }
            return dispatchAndWait(first.continueStroke(stay, 0, 150L + (Math.random() * 250).toLong(), false))
        } finally {
            setOverlayVisibleBlocking(true)
        }
    }

    /** v1.2.12 押せる部品（文字が無くても、説明文・id・位置で探せるように） */
    class Clk(
        val text: String, val desc: String, val id: String, val cls: String,
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val visible: Boolean, val ref: android.view.accessibility.AccessibilityNodeInfo,
    ) {
        /** 探す時に見る文字（表示文字・説明文・中の文字・id をまとめた物） */
        val all: String get() = listOf(text, desc, id).filter { it.isNotEmpty() }.joinToString(" ")
        fun describe(): String = "「${text.take(30)}」 説明「${desc.take(30)}」 id=$id $cls $left,$top-$right,$bottom${if (visible) "" else " 見えない"}"
    }

    /** 他のアプリの画面の押せる部品を全部集める（中の文字は子孫の最初の3つまでつなぐ） */
    fun clickables(): List<Clk> {
        val out = ArrayList<Clk>()
        try {
            freshen()
            val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
            for (w in windows) {
                if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val root = w.root ?: continue
                if (root.packageName?.toString() == packageName) continue
                roots += root
            }
            if (roots.isEmpty()) rootInActiveWindow?.let { if (it.packageName?.toString() != packageName) roots += it }
            val r = android.graphics.Rect()
            val stack = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            roots.forEach { stack.addLast(it) }
            var seen = 0
            while (stack.isNotEmpty() && seen < 20000) {
                val n = stack.removeLast()
                seen++
                val canClick = n.isClickable || n.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK }
                if (canClick) {
                    n.getBoundsInScreen(r)
                    val inner = ArrayList<String>()
                    val q = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
                    for (k in 0 until n.childCount) n.getChild(k)?.let { q.addLast(it) }
                    var looked = 0
                    while (q.isNotEmpty() && inner.size < 3 && looked < 40) {
                        val c = q.removeFirst(); looked++
                        (c.text ?: c.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { inner += it }
                        for (k in 0 until c.childCount) c.getChild(k)?.let { q.addLast(it) }
                    }
                    val own = n.text?.toString()?.trim() ?: ""
                    out += Clk(
                        if (own.isNotEmpty()) own else inner.joinToString(" "),
                        n.contentDescription?.toString()?.trim() ?: "",
                        n.viewIdResourceName?.substringAfter(":id/") ?: "",
                        n.className?.toString()?.substringAfterLast('.') ?: "",
                        r.left, r.top, r.right, r.bottom, n.isVisibleToUser, n,
                    )
                }
                for (k in 0 until n.childCount) n.getChild(k)?.let { stack.addLast(it) }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /** v1.2.16 押した位置（ログ用）。部品の中の左から何%・上から何% */
    @Volatile var lastTapDesc: String = ""

    /**
     * v1.2.16 部品の範囲の中で、毎回違う所を指で押す（真ん中の同じ一点を押さない）。
     * 範囲の外を押さないように、縁から18%内側に収める。[avoid] の四角（中の別のボタン）は押さない。
     * 部品の大部分が画面に見えていない時は押さずに false（呼ぶ側で ACTION_CLICK に回す）。
     */
    fun tapInside(left: Int, top: Int, right: Int, bottom: Int, avoid: List<android.graphics.Rect> = emptyList()): Boolean {
        val (w, h) = screenSize()
        val vis = android.graphics.Rect(left, top, right, bottom)
        val full = vis.width().toLong() * vis.height()
        if (full <= 0 || !vis.intersect((h * 0.03f).toInt().let { android.graphics.Rect(0, it, w, h - (h * 0.04f).toInt()) })) return false
        if (vis.width().toLong() * vis.height() < full * 0.6) return false
        val mx = vis.width() * 0.18f
        val my = vis.height() * 0.18f
        var x = 0f; var y = 0f
        var ok = false
        for (t in 0 until 30) {
            x = vis.left + mx + (Math.random() * (vis.width() - 2 * mx)).toFloat()
            y = vis.top + my + (Math.random() * (vis.height() - 2 * my)).toFloat()
            if (avoid.none { r -> x >= r.left - 16 && x <= r.right + 16 && y >= r.top - 16 && y <= r.bottom + 16 }) { ok = true; break }
        }
        if (!ok) return false
        // 指は完全には止まらない：押している間に1〜3px ずれる（部品の中のまま）
        val x2 = (x + (Math.random() * 6 - 3).toFloat()).coerceIn(vis.left + 1f, vis.right - 1f)
        val y2 = (y + (Math.random() * 6 - 3).toFloat()).coerceIn(vis.top + 1f, vis.bottom - 1f)
        lastTapDesc = "押した所 部品の左から${((x - left) * 100 / (right - left)).toInt()}% 上から${((y - top) * 100 / (bottom - top)).toInt()}%"
        setOverlayVisibleBlocking(false)
        try {
            val path = Path().apply { moveTo(x, y); lineTo(x2, y2) }
            return dispatchAndWait(GestureDescription.StrokeDescription(path, 0, 50L + (Math.random() * 110).toLong()))
        } finally {
            setOverlayVisibleBlocking(true)
        }
    }

    /** v1.2.12 押せる部品を押す。v1.2.16 から範囲の中の毎回違う所を指で押す（見えていない時だけ ACTION_CLICK） */
    fun clickClk(c: Clk): Boolean {
        lastTapDesc = ""
        try {
            c.ref.refresh()
            val r = android.graphics.Rect()
            c.ref.getBoundsInScreen(r)
            if (c.ref.isVisibleToUser && tapInside(r.left, r.top, r.right, r.bottom)) return true
            lastTapDesc = "部品を直接押した"
            if (c.ref.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return true
        } catch (_: Throwable) {
        }
        return false
    }

    /** v1.2.16 端末の「戻る」 */
    fun pressBack(): Boolean = try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Throwable) { false }

    /** v1.2.3 スクロールできる部品の数（大きい順に [scrollForwardAt] で選ぶ） */
    fun scrollablesBySize(): List<android.view.accessibility.AccessibilityNodeInfo> {
        val out = ArrayList<Pair<Long, android.view.accessibility.AccessibilityNodeInfo>>()
        val r = android.graphics.Rect()
        try {
            freshen()
            val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
            for (w in windows) {
                if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = w.root ?: continue
                if (root.packageName?.toString() == packageName) continue
                roots += root
            }
            if (roots.isEmpty()) rootInActiveWindow?.let { if (it.packageName?.toString() != packageName) roots += it }
            val stack = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            roots.forEach { stack.addLast(it) }
            var seen = 0
            while (stack.isNotEmpty() && seen < 20000) {
                val n = stack.removeLast()
                seen++
                if (n.isScrollable && n.isVisibleToUser &&
                    n.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                ) {
                    n.getBoundsInScreen(r)
                    out += r.width().toLong() * r.height().toLong() to n
                }
                for (k in 0 until n.childCount) n.getChild(k)?.let { stack.addLast(it) }
            }
        } catch (_: Throwable) {
        }
        return out.sortedByDescending { it.first }.map { it.second }
    }

    /** v1.2.3 大きい順で [k] 番目のスクロール部品を「次へスクロール」。無ければ false */
    fun scrollForwardAt(k: Int): Boolean = try {
        scrollablesBySize().getOrNull(k)?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
    } catch (_: Throwable) {
        false
    }

    /** v1.2.1 指ではじく（速く短くなぞって離す。慣性で大きく進む）。スクロールが効かない時の最後の手 */
    fun flingUp(): Boolean {
        val (w, h) = screenSize()
        val x = w * 0.5f
        val path = Path().apply { moveTo(x, h * 0.8f); lineTo(x, h * 0.25f) }
        return dispatchAndWait(GestureDescription.StrokeDescription(path, 0, 180))
    }

    private fun dispatchAndWait(stroke: GestureDescription.StrokeDescription): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        main.post {
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(g: GestureDescription?) { ok = false; latch.countDown() }
            }, main)
            if (!accepted) latch.countDown()
        }
        latch.await(10, TimeUnit.SECONDS)
        return ok
    }

    // ---------- v1.2.31 収集中は画面を消さない（見えない 1×1 の窓に FLAG_KEEP_SCREEN_ON。止めた時・終わった時に外す） ----------
    private var awakeView: View? = null
    fun keepScreenOn(on: Boolean) {
        main.post {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (on) {
                if (awakeView != null) return@post
                try {
                    val v = View(this)
                    val lp = WindowManager.LayoutParams(1, 1,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                        PixelFormat.TRANSPARENT).apply { gravity = Gravity.START or Gravity.TOP }
                    wm.addView(v, lp)
                    awakeView = v
                } catch (_: Throwable) {}
            } else {
                val v = awakeView ?: return@post
                try { wm.removeView(v) } catch (_: Throwable) {}
                awakeView = null
            }
        }
    }

    // ---------- 浮動ボタン ----------
    fun showOverlay(stop: () -> Unit) {
        onStop = stop
        main.post {
            if (overlay != null) return@post
            val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }

            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(14f), dp(10f), dp(14f), dp(12f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18f).toFloat()
                    setColor(Color.argb(235, 198, 40, 40))
                }
                elevation = dp(6f).toFloat()
            }
            val count = TextView(this).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                text = "0枚"
            }
            val stopText = TextView(this).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                text = "止める"
            }
            box.addView(count)
            box.addView(stopText)
            box.setOnClickListener {
                stopText.text = "止めています"
                onStop?.invoke()
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                x = dp(8f)
            }
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(box, lp)
            overlay = box
            countView = count
            overlayCount = 0
            main.removeCallbacks(overlayTicker)
            main.post(overlayTicker)
            removeBackButtonNow()
        }
    }

    private var overlayCount = 0
    /** 収集中の浮動ボタンの文字（v1.2.0「12件 0:52」）。null＝撮影の「13枚 0:52」 */
    private var overlayLabel: (() -> String)? = null

    // ---------- v1.2.10 売り切れへの切り替え待ちの浮動の案内（「収集開始」「ここで終える」） ----------
    private var waitOverlay: View? = null

    fun showWaitOverlay(message: String, onStart: () -> Unit, onFinish: () -> Unit) {
        main.post {
            removeWaitOverlayNow()
            val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(14f), dp(10f), dp(14f), dp(12f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18f).toFloat()
                    setColor(Color.argb(240, 38, 50, 56))
                }
                elevation = dp(6f).toFloat()
            }
            // v1.2.12 案内は大きく（画面の幅いっぱい・大きな文字）
            box.addView(TextView(this).apply {
                text = message
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setPadding(0, dp(6f), 0, dp(6f))
            })
            fun button(label: String, color: Int, action: () -> Unit) = TextView(this).apply {
                text = label
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setPadding(dp(24f), dp(14f), dp(24f), dp(14f))
                background = GradientDrawable().apply { cornerRadius = dp(14f).toFloat(); setColor(color) }
                setOnClickListener { action() }
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            row.addView(button("収集開始", Color.rgb(46, 125, 50), onStart))
            row.addView(View(this), LinearLayout.LayoutParams(dp(10f), 1))
            row.addView(button("ここで終える", Color.rgb(97, 97, 97), onFinish))
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.BOTTOM; y = dp(60f); horizontalMargin = 0.03f }
            try {
                (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(box, lp)
                waitOverlay = box
            } catch (_: Throwable) {
            }
        }
    }

    fun removeWaitOverlay() { main.post { removeWaitOverlayNow() } }

    private fun removeWaitOverlayNow() {
        val v = waitOverlay ?: return
        try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Throwable) {}
        waitOverlay = null
    }

    /** v1.2.0 収集中の浮動ボタン（「◯件 m:ss」と「止める」） */
    fun showCollectOverlay(stop: () -> Unit) {
        main.post { overlayLabel = { "${CollectState.count()}件 ${CaptureState.clock(CollectState.elapsedMs())}" } }
        showOverlay(stop)
    }

    fun setCollectCount(@Suppress("UNUSED_PARAMETER") n: Int) {
        main.post { showOverlayText() }
    }

    /** 浮動ボタンの「13枚 0:52」（v1.1.6：枚数と経過時間。1秒ごとに時間を進める） */
    fun setOverlayCount(n: Int) {
        main.post { overlayCount = n; showOverlayText() }
    }

    private fun showOverlayText() {
        overlayLabel?.let { countView?.text = it(); return }
        val ms = CaptureState.elapsedMs()
        countView?.text = if (ms > 0) "${overlayCount}枚 ${CaptureState.clock(ms)}" else "${overlayCount}枚"
    }

    private val overlayTicker = object : Runnable {
        override fun run() {
            if (overlay == null) return
            showOverlayText()
            main.postDelayed(this, 1000)
        }
    }

    /** 撮る瞬間だけ浮動ボタンを消す（写真に写り込まないように）。表示が切り替わるまで待つ */
    fun setOverlayVisibleBlocking(visible: Boolean) {
        val latch = CountDownLatch(1)
        main.post {
            val v = overlay
            if (v == null) { latch.countDown(); return@post }
            v.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            v.post { latch.countDown() }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun removeOverlay() {
        main.post { removeOverlayNow() }
    }

    private fun removeOverlayNow() {
        val v = overlay ?: return
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (_: Throwable) {
        }
        overlay = null
        countView = null
        onStop = null
        overlayLabel = null
        updateBackButton()
    }

    // ---------- 「戻る」浮動ボタン（撮影していない時、他のアプリの画面に出す） ----------
    private var backButton: View? = null
    private var backParams: WindowManager.LayoutParams? = null
    @Volatile private var otherAppInFront = false
    /** 最後に前に出たアプリ（通知の帯・キーボード・アプリ選択の画面は除く） */
    @Volatile private var frontPkg: String? = null
    private var ignoredPackages: Set<String> = emptySet()

    private fun buildIgnoredPackages(): Set<String> {
        val s = mutableSetOf("com.android.systemui", "android")
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.inputMethodList.forEach { s += it.packageName }
        } catch (_: Throwable) {
        }
        return s
    }

    /**
     * ホーム画面のアプリ。既定のホームアプリ1つだけを見る（一覧で取ると、端末によっては関係ないアプリまで入るため）。
     * 既定が決まっていない時だけ、ホームになれるアプリ全部。
     */
    private fun homePackages(): Set<String> = try {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        @Suppress("DEPRECATION")
        val def = packageManager.resolveActivity(i, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        if (def != null && def != "android") setOf(def)
        else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(i, 0).map { it.activityInfo.packageName }.filter { it != packageName }.toSet()
        }
    } catch (_: Throwable) {
        emptySet()
    }

    /** 今前にいるアプリ（分からなければ null） */
    fun frontPackage(): String? = frontPkg

    /** v1.2.25 Chrome のアドレス欄の文字（今開いているページの URL。読めなければ空） */
    fun chromeUrl(): String = try {
        freshen()
        var found = ""
        for (w in windows) {
            val root = w.root ?: continue
            if (root.packageName?.toString() != "com.android.chrome") continue
            val l = root.findAccessibilityNodeInfosByViewId("com.android.chrome:id/url_bar")
            val t = l.firstOrNull()?.text?.toString()
            if (!t.isNullOrEmpty()) { found = t; break }
        }
        found
    } catch (_: Throwable) { "" }

    /** 今前にいる画面の種類（アプリの中の画面のクラス名。分からなければ null） */
    fun frontClassName(): String? = frontClass

    @Volatile private var frontClass: String? = null

    /**
     * 1つ前に使っていたアプリに切り替える（「最近使ったアプリ」ボタンを素早く2回押すのと同じ）。
     * アプリを起動し直さず、そのアプリの今の画面がそのまま前に出る。
     */
    fun switchToPreviousApp() {
        main.postDelayed({
            performGlobalAction(GLOBAL_ACTION_RECENTS)
            main.postDelayed({ performGlobalAction(GLOBAL_ACTION_RECENTS) }, RECENTS_GAP_MS)
        }, 400)
    }

    /** このアプリ・ホーム画面以外のアプリが前に出ているか（撮影開始の待ちに使う） */
    fun isOtherAppInFront(): Boolean = otherAppInFront

    /** MainActivity の画面が見えている／見えなくなった時に呼ぶ */
    fun ownScreenChanged() {
        if (ownScreenVisible) {
            otherAppInFront = false
            frontPkg = packageName
        }
        updateBackButton()
    }

    /**
     * 「戻る」ボタン（v1.1.0。変える時は README の「戻る」の項の経緯を読むこと）：
     *  - 出すのは「開く」を押した時だけ（MainActivity.openOutside → FleaTarget.opened → refresh）
     *  - 消すのは「戻る」を押した時（goBackToApp）と、撮影が始まる／終わる時（FleaTarget.endViewing）だけ
     *  - どのアプリ・どの画面が前にいるかでは一切消さない（v1.0.3〜1.0.9 はこの判定で消えていた）
     *  - CHECK_MS ごとに見直し、出ているはずなのに消えていたら出し直す（回転ではみ出た時は位置も直す）
     */
    fun refresh() = updateBackButton()

    private fun updateBackButton() {
        main.post { refreshBackButton() }
    }

    private fun refreshBackButton() {
        val want = FleaTarget.isViewing(this) && overlay == null && !CaptureState.isActive && !Collector.running
        val b = backButton
        if (want) {
            if (b == null) addBackButton()
            else if (!b.isAttachedToWindow) { removeBackButtonNow(); addBackButton() }
            else {
                clampBackButton()
                val c = collectButton
                if (c == null || !c.isAttachedToWindow) { removeCollectButtonNow(); addCollectButton() }
                else placeCollectButton()
            }
        } else if (b != null) {
            removeBackButtonNow()
        }
    }


    private val checker = object : Runnable {
        override fun run() {
            try { refreshBackButton() } catch (_: Throwable) {}
            main.postDelayed(this, CHECK_MS)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 画面の回転：ボタンが画面の外へはみ出さないよう位置を直す
        main.postDelayed({ try { refreshBackButton() } catch (_: Throwable) {} }, 300)
    }

    /** ボタンが画面の外にはみ出ていたら、画面の中へ戻す */
    private fun clampBackButton() {
        val v = backButton ?: return
        val lp = backParams ?: return
        val (w, h) = screenSize()
        val vw = if (v.width > 0) v.width else 200
        val vh = if (v.height > 0) v.height else 120
        val nx = lp.x.coerceIn(0, (w - vw).coerceAtLeast(0))
        val ny = lp.y.coerceIn(0, (h - vh).coerceAtLeast(0))
        if (nx != lp.x || ny != lp.y) {
            lp.x = nx; lp.y = ny
            try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(v, lp) } catch (_: Throwable) {}
        }
    }

    private fun addBackButton() {
        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val btn = TextView(this).apply {
            text = "戻る"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            setPadding(dp(18f), dp(12f), dp(18f), dp(12f))
            background = GradientDrawable().apply {
                cornerRadius = dp(18f).toFloat()
                setColor(Color.argb(225, 55, 71, 79))
            }
            elevation = dp(6f).toFloat()
        }
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val (sw, sh) = screenSize()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 右端から x、上から y（ドラッグで動かした位置を覚えておく）
            gravity = Gravity.END or Gravity.TOP
            x = prefs.getInt(KEY_BACK_X, dp(8f)).coerceIn(0, (sw - dp(72f)).coerceAtLeast(0))
            y = prefs.getInt(KEY_BACK_Y, (sh * 0.62f).toInt()).coerceIn(0, (sh - dp(72f)).coerceAtLeast(0))
        }

        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        // v1.1.7：長押しで画面の裏の文字を全部読んで、このアプリの画面に出す（調べる用）
        var longFired = false
        val longPress = Runnable {
            if (!moved && backButton === btn) {
                longFired = true
                btn.alpha = 1f
                btn.text = "読み取り中"
                dumpAndGoBack()
            }
        }
        btn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                    longFired = false
                    v.alpha = 0.7f
                    main.removeCallbacks(longPress)
                    main.postDelayed(longPress, LONG_PRESS_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) { moved = true; main.removeCallbacks(longPress) }
                    if (moved && !longFired) {
                        val (w, h) = screenSize()
                        lp.x = (startX - dx.toInt()).coerceIn(0, (w - v.width).coerceAtLeast(0))
                        lp.y = (startY + dy.toInt()).coerceIn(0, (h - v.height).coerceAtLeast(0))
                        try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
                        placeCollectButton()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    v.alpha = 1f
                    if (longFired) { /* 長押しの処理が動いている */ }
                    else if (moved) prefs.edit().putInt(KEY_BACK_X, lp.x).putInt(KEY_BACK_Y, lp.y).apply()
                    else goBackToApp()
                }
                MotionEvent.ACTION_CANCEL -> { main.removeCallbacks(longPress); v.alpha = 1f }
            }
            true
        }
        try {
            wm.addView(btn, lp)
            backButton = btn
            backParams = lp
        } catch (_: Throwable) {
        }
        addCollectButton()
    }

    // ---------- v1.2.0 「収集開始」浮動ボタン（「戻る」の左に並べる。出す・消すは「戻る」と同じ時） ----------
    private var collectButton: View? = null
    private var collectParams: WindowManager.LayoutParams? = null

    private fun addCollectButton() {
        if (backButton == null || collectButton != null) return
        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val btn = TextView(this).apply {
            text = "収集開始"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            setPadding(dp(18f), dp(12f), dp(18f), dp(12f))
            background = GradientDrawable().apply {
                cornerRadius = dp(18f).toFloat()
                setColor(Color.argb(230, 46, 125, 50))
            }
            elevation = dp(6f).toFloat()
            setOnClickListener { Collector.start(this@ScrollService) }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.END or Gravity.TOP }
        collectParams = lp
        computeCollectPos(lp)
        try {
            wm.addView(btn, lp)
            collectButton = btn
            backButton?.post { placeCollectButton() }
        } catch (_: Throwable) {
            collectParams = null
        }
    }

    /** 「戻る」の左隣（入らない時は「戻る」の上） */
    private fun computeCollectPos(lp: WindowManager.LayoutParams) {
        val b = backButton ?: return
        val bp = backParams ?: return
        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt() }
        val (w, _) = screenSize()
        val bw = if (b.width > 0) b.width else dp(80f)
        val cw = collectButton?.width?.takeIf { it > 0 } ?: dp(130f)
        val bh = if (b.height > 0) b.height else dp(56f)
        val ch = collectButton?.height?.takeIf { it > 0 } ?: bh
        val nx = bp.x + bw + dp(10f)
        if (nx + cw <= w) { lp.x = nx; lp.y = bp.y }
        else { lp.x = bp.x; lp.y = (bp.y - ch - dp(10f)).let { if (it < 0) bp.y + bh + dp(10f) else it } }
    }

    private fun placeCollectButton() {
        val c = collectButton ?: return
        val lp = collectParams ?: return
        val ox = lp.x; val oy = lp.y
        computeCollectPos(lp)
        if (ox != lp.x || oy != lp.y) {
            try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(c, lp) } catch (_: Throwable) {}
        }
    }

    private fun removeCollectButtonNow() {
        val v = collectButton ?: return
        try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Throwable) {}
        collectButton = null
        collectParams = null
    }

    /** v1.2.0 一番大きいスクロールできる部品を1画面分進める（ユーザー補助の「次へスクロール」）。どのスレッドからでも可 */
    fun scrollForward(): Boolean {
        var best: android.view.accessibility.AccessibilityNodeInfo? = null
        var bestArea = 0L
        val r = android.graphics.Rect()
        try {
            val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
            for (w in windows) {
                if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = w.root ?: continue
                if (root.packageName?.toString() == packageName) continue
                roots += root
            }
            if (roots.isEmpty()) rootInActiveWindow?.let { if (it.packageName?.toString() != packageName) roots += it }
            val stack = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            roots.forEach { stack.addLast(it) }
            var seen = 0
            while (stack.isNotEmpty() && seen < 20000) {
                val n = stack.removeLast()
                seen++
                if (n.isScrollable && n.isVisibleToUser &&
                    n.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                ) {
                    n.getBoundsInScreen(r)
                    val area = r.width().toLong() * r.height().toLong()
                    if (area > bestArea) { bestArea = area; best = n }
                }
                for (k in 0 until n.childCount) n.getChild(k)?.let { stack.addLast(it) }
            }
        } catch (_: Throwable) {
        }
        return try {
            best?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * v1.2.0 読んだ文字の部品（「次のページ」等）を押す。押せる親まで上る。
     * v1.2.16 から押せる部品の範囲の中の毎回違う所を指で押す。画面に見えていない時だけ ACTION_CLICK
     */
    fun clickNode(rn: RNode): Boolean {
        lastTapDesc = ""
        val n = rn.ref as? android.view.accessibility.AccessibilityNodeInfo ?: return false
        try {
            n.refresh()
            n.performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            Thread.sleep(600)
            n.refresh()
            var c: android.view.accessibility.AccessibilityNodeInfo? = n
            var depth = 0
            while (c != null && depth < 8 && !c.isClickable) { c = c.parent; depth++ }
            val target = if (c != null && c.isClickable) c else n
            target.refresh()
            val r = android.graphics.Rect()
            target.getBoundsInScreen(r)
            if (target.isVisibleToUser && tapInside(r.left, r.top, r.right, r.bottom)) return true
            if (c != null && c.isClickable && c.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                lastTapDesc = "部品を直接押した"
                return true
            }
        } catch (_: Throwable) {
        }
        return false
    }

    private fun removeBackButtonNow() {
        removeCollectButtonNow()
        val v = backButton ?: return
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (_: Throwable) {
        }
        backButton = null
        backParams = null
    }

    /** 「戻る」：このアプリの最初の画面（メルコレの画面）を前に出す */
    private fun goBackToApp() {
        FleaTarget.endViewing(this)
        // 「戻る」を押した時に見ていた画面のアプリ名と画面の種類を覚えておく（撮影開始で止まった時のエラーに出す）
        fleaRef = FleaRef(frontPkg, frontClass, null, System.currentTimeMillis(), "")
        removeBackButtonNow()
        openApp()
    }

    /**
     * v1.1.7「戻る」長押し：その瞬間の画面の裏の文字（ユーザー補助で読める文字）を全部集めて、
     * このアプリの画面に戻って全文を出す。読んだ文字は screenDump（メモリ）に置くだけで、保存も送信もしない。
     * その後は「戻る」を押した時と同じ（「戻る」を消してこのアプリへ戻る）。
     */
    private fun dumpAndGoBack() {
        val pkgAtPress = frontPkg
        val clsAtPress = frontClass
        Thread {
            val text = try {
                dumpScreen(pkgAtPress, clsAtPress)
            } catch (t: Throwable) {
                "画面の裏の文字を読めませんでした\n" + android.util.Log.getStackTraceString(t)
            }
            main.post {
                screenDump = text
                goBackToApp()
            }
        }.start()
    }

    fun appLabel(pkg: String?): String {
        if (pkg.isNullOrEmpty()) return "(不明)"
        return try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Throwable) {
            "(名前を取れず)"
        }
    }

    private fun windowType(t: Int): String = when (t) {
        android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION -> "アプリ"
        android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "キーボード"
        android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM -> "システム"
        android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "ユーザー補助の浮動"
        android.view.accessibility.AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "分割の仕切り"
        else -> "種類$t"
    }

    /** 1行に収める（文字の中の改行は ⏎ に置き換える。省略はしない） */
    private fun one(s: CharSequence): String = s.toString().replace("\r\n", "⏎").replace("\n", "⏎").replace("\r", "⏎")

    /** 読んだ窓と文字（v1.1.7 のダンプと v1.2.0 の収集で同じ読み方） */
    class ReadResult(val windows: List<String>, val nodes: List<RNode>, val hitMax: Boolean)

    /**
     * 自分の浮動ボタン（ユーザー補助の浮動）と自分のアプリ以外の全部の窓を、深さ優先・上から順に読む。
     * どのスレッドから呼んでもよい。読めた物は返すだけで、保存も送信もしない。
     */
    fun readNodes(maxNodes: Int = DUMP_MAX_NODES): ReadResult {
        // v1.2.3 古い読み（キャッシュ）を捨ててから読む
        freshen()
        val roots = ArrayList<Pair<String, android.view.accessibility.AccessibilityNodeInfo>>()
        try {
            for (w in windows) {
                if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val r = w.root ?: continue
                if (r.packageName?.toString() == packageName) continue
                val title = if (Build.VERSION.SDK_INT >= 24) w.title?.toString() ?: "" else ""
                roots += "窓 ${windowType(w.type)} / ${r.packageName} ${if (title.isNotEmpty()) "/ $title " else ""}/ 重なり${w.layer}${if (w.isActive) " / 操作中" else ""}" to r
            }
        } catch (_: Throwable) {
        }
        if (roots.isEmpty()) {
            rootInActiveWindow?.let { r ->
                if (r.packageName?.toString() != packageName) roots += "窓 操作中の画面 / ${r.packageName}" to r
            }
        }
        val out = ArrayList<RNode>()
        var nodes = 0
        var cardNo = 0
        val r = android.graphics.Rect()
        roots.forEachIndexed { wi, (_, root) ->
            // (部品, 親が押せるか, 一番近い押せる部品の番号)
            // v1.2.20 (部品, 親が押せるか, 押せる部品の番号, 一番近いリンクの行き先)
            class Q(val n: android.view.accessibility.AccessibilityNodeInfo, val pc: Boolean, val card: Int, val url: String)
            val stack = ArrayDeque<Q>()
            stack.addLast(Q(root, false, 0, ""))
            while (stack.isNotEmpty() && nodes < maxNodes) {
                val q = stack.removeLast()
                val n = q.n; val parentClickable = q.pc; val parentCard = q.card
                // v1.2.20 Chrome はリンクの行き先を extras の AccessibilityNodeInfo.targetUrl に入れる（eBay の商品ID等に使う）
                val url = try { n.extras?.getCharSequence("AccessibilityNodeInfo.targetUrl")?.toString() } catch (_: Throwable) { null }?.takeIf { it.isNotEmpty() } ?: q.url
                nodes++
                val clickable = n.isClickable
                val card = if (clickable) ++cardNo else parentCard
                val press = when {
                    clickable && n.isLongClickable -> "押せる・長押し可"
                    clickable -> "押せる"
                    n.isLongClickable -> "長押し可"
                    parentClickable -> "押せる部品の中"
                    else -> "押せない"
                }
                val visible = n.isVisibleToUser
                n.getBoundsInScreen(r)
                val cls = n.className?.toString()?.substringAfterLast('.') ?: ""
                val id = n.viewIdResourceName?.substringAfter(":id/") ?: ""
                fun add(kind: String, v: CharSequence?) {
                    if (v == null || v.isBlank()) return
                    // 部品そのもの（押す時に使う）は「次へ」等の短い文字の時だけ持つ（v1.2.2：メモリを食わないように）
                    out += RNode(kind, v.toString(), r.left, r.top, r.right, r.bottom, press, visible, cls, id, card, wi, if (v.length <= 16) n else null, url)
                }
                add("表示文字", n.text)
                add("説明文", n.contentDescription)
                if (Build.VERSION.SDK_INT >= 26) add("ヒント", n.hintText)
                if (Build.VERSION.SDK_INT >= 28) { add("ツールチップ", n.tooltipText); add("枠の名前", n.paneTitle) }
                if (Build.VERSION.SDK_INT >= 30) add("状態", n.stateDescription)
                add("エラー文", n.error)
                val kids = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
                for (k in 0 until n.childCount) n.getChild(k)?.let { kids += it }
                // 後ろから積むと先頭の子から取り出せる
                for (k in kids.indices.reversed()) stack.addLast(Q(kids[k], parentClickable || clickable, card, url))
            }
        }
        return ReadResult(roots.map { it.first }, out, nodes >= maxNodes)
    }

    private fun dumpScreen(pkgAtPress: String?, clsAtPress: String?): String {
        val sb = StringBuilder()
        val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.JAPAN).format(java.util.Date())
        val (sw, sh) = screenSize()
        sb.append("画面の裏の文字（メルコレドロイド v").append(BuildConfig.VERSION_NAME).append("）\n")
        sb.append("日時: ").append(now).append("\n")
        sb.append("前に出ていたアプリ: ").append(appLabel(pkgAtPress)).append(" (").append(pkgAtPress ?: "不明").append(")\n")
        sb.append("画面の種類: ").append(clsAtPress ?: "不明").append("\n")
        sb.append("画面の大きさ: ").append(sw).append("x").append(sh).append("\n")
        sb.append("検索ワード: ").append(FleaTarget.keywords(this).joinToString(" ").ifEmpty { "(なし)" }).append("\n")
        sb.append("開いたURL: ").append(FleaTarget.url(this) ?: "(なし)").append("\n")
        sb.append("書式: 番号 | 種類 | 文字 | 位置 左,上-右,下 | 押せるか | 見えるか | 部品 | id\n")

        val rr = readNodes()
        if (rr.windows.isEmpty()) {
            sb.append("\n読める窓がありませんでした（ユーザー補助がオフ、または画面がまだ出ていない）\n")
            return sb.toString()
        }
        var no = 0
        var hidden = 0
        var lastWin = -1
        for (n in rr.nodes) {
            while (lastWin < n.window) { lastWin++; sb.append("\n===== ").append(rr.windows[lastWin]).append(" =====\n") }
            no++
            if (!n.visible) hidden++
            sb.append(no).append(" | ").append(n.kind).append(" | ").append(one(n.text)).append(" | ")
                .append(n.left).append(',').append(n.top).append('-').append(n.right).append(',').append(n.bottom)
                .append(" | ").append(n.press).append(" | ").append(if (n.visible) "見える" else "見えない")
                .append(" | ").append(n.cls).append(" | ").append(n.id).append("\n")
        }
        while (lastWin < rr.windows.size - 1) { lastWin++; sb.append("\n===== ").append(rr.windows[lastWin]).append(" =====\n") }
        sb.append("\n合計: 文字 ").append(no).append(" 個（うち見えない ").append(hidden).append(" 個）\n")
        if (rr.hitMax) sb.append("部品が多すぎるため ").append(DUMP_MAX_NODES).append(" 個で読むのを止めました\n")
        return sb.toString()
    }

    /**
     * 今前にある画面に出ている文字（text と説明文）を集める（v1.1.3。撮影開始で検索画面かを確かめる時だけ使う）。
     * 保存も送信もしない。読めない時は null。
     */
    fun collectScreenTexts(maxNodes: Int = 4000): List<String>? {
        val latch = CountDownLatch(1)
        var result: List<String>? = null
        main.post {
            try {
                val roots = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
                rootInActiveWindow?.let { roots += it }
                if (roots.isEmpty()) {
                    try {
                        windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                            .mapNotNullTo(roots) { it.root }
                    } catch (_: Throwable) {
                    }
                }
                if (roots.isNotEmpty()) {
                    val out = ArrayList<String>()
                    val stack = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
                    roots.forEach { stack.addLast(it) }
                    var seen = 0
                    while (stack.isNotEmpty() && seen < maxNodes) {
                        val n = stack.removeLast()
                        seen++
                        n.text?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
                        n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
                        if (Build.VERSION.SDK_INT >= 26) n.hintText?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
                        for (k in 0 until n.childCount) n.getChild(k)?.let { stack.addLast(it) }
                    }
                    result = out
                }
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        return result
    }

    private fun openApp() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        } catch (_: Throwable) {
        }
    }

    /** 撮影が終わったら、このアプリの画面を前に出して結果を見せる */
    fun bringAppToFront() {
        main.post {
            try {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        /** MainActivity の画面が見えているか（onStart で true、onStop で false） */
        @Volatile var ownScreenVisible = false

        /** 「戻る」を押した時に見ていた画面（撮る検索画面）の記録 */
        class FleaRef(val pkg: String?, val cls: String?, val sig: ScreenSig?, val at: Long, val note: String)

        @Volatile var fleaRef: FleaRef? = null

        /** 「戻る」長押しで読んだ画面の裏の文字（メモリだけ。MainActivity が取り出して表示する） */
        @Volatile var screenDump: String? = null

        private const val LONG_PRESS_MS = 700L
        private const val DUMP_MAX_NODES = 50000

        private const val RECENTS_GAP_MS = 450L
        /** 「戻る」ボタンを見直す間隔 */
        private const val CHECK_MS = 1000L

        private const val PREFS = "overlay"
        private const val KEY_BACK_X = "back_x"
        private const val KEY_BACK_Y = "back_y"

        @Volatile var instance: ScrollService? = null
            private set

        /** 設定でこのサービスがオンになっているか */
        fun isEnabled(c: Context): Boolean {
            val want = "${c.packageName}/${ScrollService::class.java.name}"
            val list = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val sp = TextUtils.SimpleStringSplitter(':')
            sp.setString(list)
            for (s in sp) {
                if (s.equals(want, ignoreCase = true)) return true
                if (s.equals("${c.packageName}/.ScrollService", ignoreCase = true)) return true
            }
            return false
        }
    }
}
