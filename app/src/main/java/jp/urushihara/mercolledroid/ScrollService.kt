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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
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

    /** 浮動ボタンの「13枚 0:52」（v1.1.6：枚数と経過時間。1秒ごとに時間を進める） */
    fun setOverlayCount(n: Int) {
        main.post { overlayCount = n; showOverlayText() }
    }

    private fun showOverlayText() {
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
        val want = FleaTarget.isViewing(this) && overlay == null && !CaptureState.isActive
        val b = backButton
        if (want) {
            if (b == null) addBackButton()
            else if (!b.isAttachedToWindow) { removeBackButtonNow(); addBackButton() }
            else clampBackButton()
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
        btn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                    v.alpha = 0.7f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                    if (moved) {
                        val (w, h) = screenSize()
                        lp.x = (startX - dx.toInt()).coerceIn(0, (w - v.width).coerceAtLeast(0))
                        lp.y = (startY + dy.toInt()).coerceIn(0, (h - v.height).coerceAtLeast(0))
                        try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.alpha = 1f
                    if (moved) prefs.edit().putInt(KEY_BACK_X, lp.x).putInt(KEY_BACK_Y, lp.y).apply()
                    else goBackToApp()
                }
                MotionEvent.ACTION_CANCEL -> v.alpha = 1f
            }
            true
        }
        try {
            wm.addView(btn, lp)
            backButton = btn
            backParams = lp
        } catch (_: Throwable) {
        }
    }

    private fun removeBackButtonNow() {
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
