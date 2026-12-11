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
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ユーザー補助サービス。やる事は2つだけ：
 *  1. 撮影中、画面をゆっくり上へスワイプする（本人が指で動かすのと同じ）
 *  2. 撮影中、浮動の「止める」ボタンを出す
 * 画面の中身は読まない。
 */
class ScrollService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private var countView: TextView? = null
    private var onStop: (() -> Unit)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        removeOverlayNow()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        removeOverlayNow()
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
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
        }
    }

    fun setOverlayCount(n: Int) {
        main.post { countView?.text = "${n}枚" }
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
