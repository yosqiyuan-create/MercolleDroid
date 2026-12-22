package jp.urushihara.mercolledroid

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.io.ByteArrayInputStream

/**
 * 画面：上に細い帯（アプリ名・版・撮影開始／止める・撮った枚数・ユーザー補助オフの時だけ設定ボタン）、
 * その下はメルコレのウェブ画面（WebView）。説明文は置かない（説明は README）。
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var statusView: TextView
    private lateinit var a11yRow: LinearLayout
    private lateinit var errorBox: LinearLayout
    private lateinit var errorText: TextView
    // v1.1.7「戻る」長押しで読んだ画面の裏の文字（全文＋コピー）。メモリだけで保存しない
    private lateinit var dumpBox: LinearLayout
    private lateinit var dumpText: TextView
    private var shownDump: String? = null
    // v1.2.0 裏の文字で収集した結果とログ
    private lateinit var collectBox: LinearLayout
    private lateinit var collectSummary: TextView
    private lateinit var collectList: TextView
    private lateinit var collectLog: TextView
    private lateinit var collectLogScroll: ScrollView
    private var collectShownVersion = -1
    private lateinit var logBox: LinearLayout
    /** v1.2.37 「ログを表示」ボタン（ログがある時だけ出す） */
    private lateinit var logBtn: Button
    private var logAutoShown: String? = null
    private var collectErrorShown: String? = null

    private var pendingStart = false
    private var shownError: String? = null
    /** 「閉じる」で閉じた撮影のエラー（同じエラーをもう一度出さないため。v1.1.4） */
    private var dismissedError: String? = null

    private var fileCallback: ValueCallback<Array<Uri>>? = null

    // メルコレへ写真を渡す仕組み
    private var pageReady = false
    private var importing = false
    @Volatile private var servedShots: List<ShotHandoff.Shot> = emptyList()

    private val downloads = Downloads(this)

    private val listener: () -> Unit = { render(); maybeImport() }

    // 「更新」ボタン
    private lateinit var updateBtn: Button
    private var updateNote: String? = null
    private var pendingRelease: Updater.Release? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        live = this
        setContentView(buildUi())
        // v1.2.2 前の収集の結果とログを出す（途中で止まっていたら締めくくる）。クラッシュの全文より先に読む
        try { Collector.recoverIfInterrupted(this) } catch (_: Throwable) {}
        App.takeCrash(this)?.let { shownError = it }
        setUpWeb()
        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) web.loadUrl(MERCOLLE_URL)
        // Android 9 以下：写真と書き出したデータを保存する許可を最初に1回だけもらう
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE_FIRST)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        current = this
        showCrashIfAny()
        // 「提供元不明のアプリ」の許可をもらいに設定へ行って戻ってきた時は、続きから
        pendingRelease?.let { r ->
            if (canInstall()) { pendingRelease = null; startDownload(r) }
        }
        ScrollService.screenDump?.let { shownDump = it; ScrollService.screenDump = null }
        web.onResume()
        CaptureState.addListener(listener)
        CollectState.addListener(listener)
        render()
        maybeImport()
    }

    override fun onStart() {
        super.onStart()
        ScrollService.ownScreenVisible = true
        ScrollService.instance?.ownScreenChanged()
    }

    override fun onStop() {
        ScrollService.ownScreenVisible = false
        ScrollService.instance?.ownScreenChanged()
        super.onStop()
    }

    override fun onPause() {
        if (current === this) current = null
        CaptureState.removeListener(listener)
        CollectState.removeListener(listener)
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        if (live === this) live = null
        try { web.destroy() } catch (_: Throwable) {}
        super.onDestroy()
    }

    @Deprecated("戻るボタン")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------- 画面 ----------
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun barButton(text: String, color: Int) = Button(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setTextColor(Color.WHITE)
        isAllCaps = false
        minHeight = 0
        minimumHeight = 0
        background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(color) }
        setPadding(dp(18f), dp(8f), dp(18f), dp(8f))
    }

    private fun smallButton(text: String) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        // 上の帯
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(6f), dp(10f), dp(6f))
            setBackgroundColor(Color.rgb(250, 250, 250))
        }
        bar.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(33, 33, 33))
        })
        bar.addView(TextView(this).apply {
            text = " by Urushihara v${BuildConfig.VERSION_NAME}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(117, 117, 117))
        })
        updateBtn = Button(this).apply {
            text = "更新"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(55, 71, 79))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                cornerRadius = dp(8f).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1f), Color.rgb(176, 190, 197))
            }
            setPadding(dp(12f), dp(4f), dp(12f), dp(4f))
            setOnClickListener { onUpdatePressed() }
        }
        bar.addView(updateBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(10f)
        })
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        statusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.rgb(33, 33, 33))
            setPadding(0, 0, dp(10f), 0)
            // 長押しで撮影ログ（開始・終了の時刻、枚数、時間、枚/分。最近50回分）をコピー
            setOnLongClickListener {
                val log = ShotHandoff.log(this@MainActivity)
                if (log.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("MercolleDroid capture log", log))
                    Toast.makeText(this@MainActivity, "撮影ログをコピーしました", Toast.LENGTH_SHORT).show()
                }
                true
            }
        }
        bar.addView(statusView)
        logBtn = smallButton("ログを表示").apply {
            setOnClickListener { if (CollectState.logHidden) CollectState.showLog() else CollectState.hideLog(); render() }
        }
        bar.addView(logBtn)
        startBtn = barButton("撮影開始", Color.rgb(198, 40, 40)).apply { setOnClickListener { onStartPressed() } }
        bar.addView(startBtn)
        stopBtn = barButton("止める", Color.rgb(97, 97, 97)).apply {
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            }
        }
        bar.addView(stopBtn)
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ユーザー補助がオフの時だけ
        a11yRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), 0, dp(10f), dp(4f))
            setBackgroundColor(Color.rgb(250, 250, 250))
        }
        a11yRow.addView(TextView(this).apply {
            text = "ユーザー補助：オフ  "
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.rgb(198, 40, 40))
        })
        a11yRow.addView(smallButton("設定を開く").apply { setOnClickListener { openA11ySettings() } })
        root.addView(a11yRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // エラー（全文＋コピー）
        errorBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = GradientDrawable().apply {
                setColor(Color.rgb(255, 235, 238))
                setStroke(dp(1f), Color.rgb(239, 154, 154))
            }
        }
        val errHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        errHead.addView(TextView(this).apply {
            text = "エラー"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(183, 28, 28))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        errHead.addView(smallButton("全文をコピー").apply { setOnClickListener { copyError() } })
        errHead.addView(smallButton("閉じる").apply { setOnClickListener {
            // 撮影のエラーは CaptureState に残っているので、閉じた物として覚えておかないと render で出し直してしまう
            if (shownError != null && shownError == CaptureState.error) dismissedError = shownError
            shownError = null
            render()
        } })
        errorBox.addView(errHead)
        errorText = TextView(this).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(33, 33, 33))
        }
        errorBox.addView(ScrollView(this).apply { addView(errorText) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200f)))
        root.addView(errorBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 画面の裏の文字（「戻る」長押しの結果。全文＋コピー）
        dumpBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = GradientDrawable().apply {
                setColor(Color.rgb(236, 239, 241))
                setStroke(dp(1f), Color.rgb(176, 190, 197))
            }
        }
        val dumpHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        dumpHead.addView(TextView(this).apply {
            text = "画面の裏の文字"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(38, 50, 56))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dumpHead.addView(smallButton("全文をコピー").apply { setOnClickListener { copyDump() } })
        dumpHead.addView(smallButton("閉じる").apply { setOnClickListener { shownDump = null; render() } })
        dumpBox.addView(dumpHead)
        dumpText = TextView(this).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(33, 33, 33))
        }
        dumpBox.addView(ScrollView(this).apply { addView(dumpText) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.55f).toInt()))
        root.addView(dumpBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // v1.2.0 収集の結果（v1.2.2：「閉じる」を押すまでメルコレの代わりに画面いっぱいに出す）
        collectBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = GradientDrawable().apply {
                setColor(Color.rgb(241, 248, 233))
                setStroke(dp(1f), Color.rgb(165, 214, 167))
            }
        }
        val colHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        colHead.addView(TextView(this).apply {
            text = "収集結果"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(27, 94, 32))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        colHead.addView(smallButton("全コピー").apply { setOnClickListener { copyText(CollectState.tsv(), "MercolleDroid collect") } })
        colHead.addView(smallButton("閉じる").apply { setOnClickListener { CollectState.closeResult(); render() } })
        collectBox.addView(colHead)
        collectSummary = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(27, 94, 32))
            setTextIsSelectable(true)
            setPadding(0, dp(4f), 0, dp(4f))
        }
        collectBox.addView(collectSummary)
        collectList = TextView(this).apply {
            setTextIsSelectable(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(33, 33, 33))
        }
        collectBox.addView(ScrollView(this).apply { addView(collectList) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(collectBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 収集のログ（全文。終わった後も残す。「隠す」で隠すだけで消さない）
        logBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = GradientDrawable().apply {
                setColor(Color.rgb(245, 245, 245))
                setStroke(dp(1f), Color.rgb(189, 189, 189))
            }
        }
        val logHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        logHead.addView(TextView(this).apply {
            text = "ログ"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(55, 71, 79))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        logHead.addView(smallButton("全コピー").apply { setOnClickListener { copyText(CollectState.logText(), "MercolleDroid collect log") } })
        logHead.addView(smallButton("隠す").apply { setOnClickListener { CollectState.hideLog(); render() } })
        logBox.addView(logHead)
        collectLog = TextView(this).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(33, 33, 33))
        }
        collectLogScroll = ScrollView(this).apply { addView(collectLog) }
        logBox.addView(collectLogScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.22f).toInt()))

        // メルコレ
        web = WebView(this)
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // v1.2.37 ログは一番上に出さず、一番下に（普段は隠す。「ログを表示」で出す）
        root.addView(logBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Android 15 以降は画面の端まで描く決まりなので、時計の帯・ナビゲーションバー・キーボードの分を空ける
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                WindowInsets.CONSUMED
            }
        }
        return root
    }

    private fun render() {
        val st = CaptureState
        val active = st.isActive
        // v1.2.4 撮影の入口（「撮影開始」）は出さない。撮影と OCR の機能そのものは残す（撮影中の「止める」は出す）
        startBtn.visibility = View.GONE
        stopBtn.visibility = if (active) View.VISIBLE else View.GONE

        val phase = when (st.phase) {
            CaptureState.Phase.IDLE -> ""
            CaptureState.Phase.STARTING -> "準備中"
            CaptureState.Phase.RUNNING -> "撮影中"
            CaptureState.Phase.DONE -> "終わりまで撮りました"
            CaptureState.Phase.STOPPED -> "止めました"
            CaptureState.Phase.ERROR -> "止まりました"
        }
        // 撮影が終わった後は結果の一行（撮影終了 279枚 19分30秒（14.3枚/分））。撮影中は枚数と経過時間
        val capText = when (st.phase) {
            CaptureState.Phase.DONE, CaptureState.Phase.STOPPED ->
                if (st.startedAt > 0) st.summary() else "${st.count}枚　$phase"
            CaptureState.Phase.ERROR -> if (st.startedAt > 0) st.summary() else "${st.count}枚　$phase"
            CaptureState.Phase.RUNNING -> "${st.count}枚 ${CaptureState.clock(st.elapsedMs())}　$phase"
            else -> if (phase.isEmpty()) "" else "${st.count}枚　$phase"
        }
        val text = if (capText.isNotEmpty() && (active || updateNote == null)) capText else (updateNote ?: "")
        statusView.text = text
        statusView.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        updateBtn.isEnabled = !Updater.busy && !active

        a11yRow.visibility = if (ScrollService.isEnabled(this)) View.GONE else View.VISIBLE

        st.error?.let { if (it != shownError && it != dismissedError && st.phase == CaptureState.Phase.ERROR) shownError = it }
        val err = shownError
        errorBox.visibility = if (err == null) View.GONE else View.VISIBLE
        errorText.text = err ?: ""

        renderCollect()

        val dump = shownDump
        dumpBox.visibility = if (dump == null) View.GONE else View.VISIBLE
        if (dumpText.text.toString() != (dump ?: "")) dumpText.text = dump ?: ""
    }

    private fun renderCollect() {
        val cs = CollectState
        val showResult = cs.phase != CollectState.Phase.IDLE && !cs.resultClosed
        collectBox.visibility = if (showResult) View.VISIBLE else View.GONE
        // 結果画面を出している間はメルコレを隠す（「閉じる」で戻る）
        web.visibility = if (showResult) View.GONE else View.VISIBLE
        // v1.2.37 エラーの時はログを自動で出す
        val errKey = if (cs.errorText != null || cs.reason.contains("エラー") || cs.reason.contains("確認画面") || cs.reason.contains("中断")) "${cs.startedAt}\t${cs.reason}\t${cs.errorText ?: ""}" else null
        if (errKey != null && errKey != logAutoShown) { logAutoShown = errKey; if (cs.logHidden) cs.showLog() }
        logBox.visibility = if (cs.hasLog() && !cs.logHidden) View.VISIBLE else View.GONE
        logBtn.visibility = if (cs.hasLog()) View.VISIBLE else View.GONE
        logBtn.text = if (cs.logHidden) "ログを表示" else "ログを隠す"
        startBtn.isEnabled = !Collector.running
        // 収集のエラーは全文をエラー欄に（コピーできる）
        cs.errorText?.let { if (it != collectErrorShown) { collectErrorShown = it; shownError = it; errorBox.visibility = View.VISIBLE; errorText.text = it } }
        if (cs.version == collectShownVersion) return
        collectShownVersion = cs.version
        val head = if (cs.phase == CollectState.Phase.RUNNING) "収集中 ${cs.stage} " else ""
        val tail = buildString {
            if (cs.reason.isNotEmpty()) append("\n停止理由 ").append(cs.reason)
            cs.savedPath?.let { append("\n保存 ").append(it) }
        }
        collectSummary.text = "$head${cs.site} ${cs.word}\n${cs.summary()}$tail"
        collectList.text = cs.listText()
        collectLog.text = cs.logText()
        // ログは一番下（最新の行）まで送る
        collectLogScroll.post { collectLogScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyText(text: String, label: String) {
        if (text.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        try {
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            showError(t, "コピーできませんでした（${text.length}文字）")
        }
    }

    private fun copyDump() {
        val text = shownDump ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        try {
            cm.setPrimaryClip(ClipData.newPlainText("MercolleDroid screen text", text))
            Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            showError(t, "全文をコピーできませんでした（${text.length}文字）")
        }
    }

    private fun copyError() {
        val text = shownError ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("MercolleDroid error", text))
        Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
    }

    fun showErrorText(text: String) {
        runOnUiThread {
            shownError = text
            render()
        }
    }

    fun showError(e: Throwable, title: String) = showErrorText(App.fullText(e, title))

    fun showCrashIfAny() {
        App.takeCrash(this)?.let { showErrorText(it) }
    }

    // ---------- 「更新」（このアプリ自体の新しい版） ----------
    private fun setUpdateNote(s: String?) {
        updateNote = s
        render()
    }

    private fun onUpdatePressed() {
        if (Updater.busy) return
        setUpdateNote("確認中")
        updateBtn.isEnabled = false
        Thread({
            try {
                val r = Updater.fetchLatest()
                runOnUiThread {
                    if (Updater.isNewer(r.version, BuildConfig.VERSION_NAME)) {
                        if (canInstall()) startDownload(r) else askInstallPermission(r)
                    } else {
                        setUpdateNote("最新版です")
                        updateBtn.postDelayed({ if (updateNote == "最新版です") setUpdateNote(null) }, 6000)
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { setUpdateNote(null) }
                showError(e, "更新の確認に失敗しました")
            }
        }, "mercolledroid-update").start()
    }

    private fun canInstall(): Boolean = packageManager.canRequestPackageInstalls()

    private fun askInstallPermission(r: Updater.Release) {
        pendingRelease = r
        setUpdateNote("v${r.version} があります")
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        } catch (e: Throwable) {
            pendingRelease = null
            showError(e, "「提供元不明のアプリ」の設定を開けませんでした")
        }
    }

    private fun startDownload(r: Updater.Release) {
        setUpdateNote("v${r.version} ダウンロード中")
        Thread({
            try {
                Updater.downloadAndInstall(this, r) { p ->
                    setUpdateNote(if (p >= 0) "v${r.version} ダウンロード中 $p%" else "v${r.version} ダウンロード中")
                }
                runOnUiThread { setUpdateNote(null) }
            } catch (e: Throwable) {
                runOnUiThread { setUpdateNote(null) }
                showError(e, "更新のダウンロードに失敗しました")
            }
        }, "mercolledroid-download").start()
    }

    private fun openA11ySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Throwable) {
            showError(e, "ユーザー補助の設定を開けませんでした")
        }
    }

    // ---------- メルコレ（WebView） ----------
    private fun setUpWeb() {
        WebView.setWebContentsDebuggingEnabled(false)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true          // localStorage（メルコレの設定の保存）
            @Suppress("DEPRECATION")
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false  // 動画の取り込みで動画を読むため
            cacheMode = WebSettings.LOAD_DEFAULT
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(false)  // 別窓のリンクは shouldOverrideUrlLoading で外へ出す
            javaScriptCanOpenWindowsAutomatically = false
        }
        web.addJavascriptInterface(Bridge(), "MercolleDroid")

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (isMercolle(url)) return false
                // メルカリ等の検索ボタン：このアプリでは開かず、フリマアプリ／ブラウザに渡す（このアプリはフリマへ通信しない）
                openOutside(url)
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                pageReady = false
                importing = false  // 渡している途中で読み直された時は、読み込み後にもう一度渡す
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (url != null && isMercolle(Uri.parse(url))) {
                    view.evaluateJavascript(Downloads.SHIM_JS, null)
                    pageReady = true
                    maybeImport()
                }
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                serveShot(request.url.toString())

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                showErrorText(App.fullText(
                    RuntimeException("${error.description}（コード ${error.errorCode}）\n${request.url}"),
                    "メルコレの画面を読み込めませんでした"
                ))
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                App.saveCrash(this@MainActivity, App.fullText(
                    RuntimeException("WebView の表示処理が止まりました（didCrash=${detail.didCrash()}）"),
                    "メルコレの画面が止まりました"
                ))
                recreate()
                return true
            }
        }

        // メルコレの Service Worker を通る読み込みも、写真の受け渡しに使う
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                    serveShot(request.url.toString())
            })
        } catch (_: Throwable) {
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(fileIntent(params), REQ_FILE)
                    true
                } catch (e: ActivityNotFoundException) {
                    try {
                        @Suppress("DEPRECATION")
                        startActivityForResult(params.createIntent(), REQ_FILE)
                        true
                    } catch (e2: Throwable) {
                        fileCallback = null
                        showError(e2, "ファイルを選ぶ画面を開けませんでした")
                        false
                    }
                }
            }
        }

        // a タグ以外のダウンロード（念のため）：ブラウザに渡す
        web.setDownloadListener { url, _, _, _, _ ->
            if (url.startsWith("http")) openOutside(Uri.parse(url))
        }
    }

    private fun isMercolle(u: Uri): Boolean =
        u.scheme == "https" && u.host == MERCOLLE_HOST && (u.path ?: "").startsWith(MERCOLLE_PATH)

    /**
     * v1.2.0 ヤフオクは相場に使える落札相場を開く。メルコレの「開く」は通常検索（/search/search?p=…）なので、
     * ここで落札相場（/closedsearch/closedsearch?p=…）に置き換える。
     */
    private fun toClosedSearch(u: Uri): Uri {
        if (u.host != "auctions.yahoo.co.jp" && u.host != "page.auctions.yahoo.co.jp") return u
        if ((u.path ?: "").startsWith("/closedsearch")) return u
        if (!(u.path ?: "").startsWith("/search")) return u
        val p = u.getQueryParameter("p") ?: return u
        return Uri.parse("https://auctions.yahoo.co.jp/closedsearch/closedsearch").buildUpon().appendQueryParameter("p", p).build()
    }

    /** メルコレのサイトのボタンの id → サイト（v1.2.18。サイト選びはメルコレ側だけ） */
    private fun siteOfId(id: String): Site? = when (id) {
        "mercari" -> Site.MERCARI
        "rakuma" -> Site.RAKUMA
        "yfleamarket" -> Site.YFLEA
        "yauction" -> Site.YAUCTION
        "surugaya" -> Site.SURUGAYA
        "bookoff" -> Site.BOOKOFF
        "hardoff" -> Site.HARDOFF
        "netoff" -> Site.NETOFF
        "iosys" -> Site.IOSYS
        "sofmap" -> Site.SOFMAP
        "geo" -> Site.GEO
        "ebay" -> Site.EBAY
        "other" -> Site.OTHER
        else -> null
    }

    /**
     * v1.2.18 メルコレのサイトのボタンから：そのサイトの検索を開き、開いたら自動で収集を始める。
     * 開き方は今まで通り（メルカリ・ラクマはアプリ、他は Chrome）。お店のサイトの URL はこちらで作る（ソフマップ・ゲオは Shift_JIS）
     */
    private fun collectFromMercolle(id: String, word0: String, url0: String) {
        val word = word0.trim()
        val site = siteOfId(id)
        // v1.2.23 eBay は検索ワードを使わない（日本から出品された物を分類ごとに広く集める）
        if (word.isEmpty() && site != Site.EBAY) { Toast.makeText(this, "検索ワードを入れてください", Toast.LENGTH_SHORT).show(); return }
        if (Collector.running || Collector.waitingSold) { Toast.makeText(this, "収集中です", Toast.LENGTH_SHORT).show(); return }
        val url = (if (site == Site.EBAY) ShopSites.ebayActiveUrl(ShopSites.ebaySoldUrl("", ShopSites.EBAY_SUBS.first().first))
            else if (site != null && site.shop) ShopSites.url(site, word) else null) ?: url0.trim()
        if (url.isEmpty()) { Toast.makeText(this, "検索のURLがありません", Toast.LENGTH_SHORT).show(); return }
        val svc = ScrollService.instance
        // v1.2.29 eBay：最初の分類の販売中を開く。収集はこの画面から始め、同じ URL をすぐ開き直さない
        Collector.preOpenedUrl = if (site == Site.EBAY) url else null
        openOutside(Uri.parse(url))
        // openOutside は検索ワードを消してから非同期で読み直すので、渡された言葉をここで覚え直す（eBay は言葉を使わない）
        FleaTarget.setKeyword(this, if (site == Site.EBAY) "(eBay 日本から出品・全分類)" else word)
        if (svc == null) { Toast.makeText(this, "ユーザー補助がオフなので開くだけです", Toast.LENGTH_LONG).show(); return }
        val me = packageName
        Thread({
            // 開くのを待つ（毎回違う時間）。このアプリが前のままなら、最大10秒まで待つ
            Thread.sleep(4500L + (Math.random() * 3000).toLong())
            var t = 0
            while (t < 20 && (svc.frontPackage() == null || svc.frontPackage() == me)) { Thread.sleep(500); t++ }
            if (svc.frontPackage() == me) {
                runOnUiThread { Toast.makeText(this, "サイトが開かなかったので収集を始めませんでした", Toast.LENGTH_LONG).show() }
                return@Thread
            }
            runOnUiThread { if (!Collector.running) Collector.start(svc) }
        }, "auto-collect").start()
    }

    private fun openOutside(u0: Uri) {
        // v1.2.10 ヤフーフリマは通常の検索（販売中）を開く。売り切れ（?status=sold）は収集の2回目で Collector が開く
        // v1.2.21 メルカリは Web 版の販売中（status=on_sale）を Chrome で開く
        val u = toClosedSearch(u0).let { x -> if (x.host == "jp.mercari.com") Uri.parse(FleaTarget.mercariStatus(x.toString(), "on_sale")) else x }
        try {
            val i = if (u.scheme == "intent") Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME)
            else Intent(Intent.ACTION_VIEW, u)
            i.addCategory(Intent.CATEGORY_BROWSABLE)
            i.component = null
            i.selector = null
            // ブラウザに「メルコレドロイドから開いた」と伝える（Chrome は同じタブを使い回す。撮影開始で同じ画面を出し直せるように）
            i.putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, packageName)
            // v1.2.1 http/https は Chrome を指定して開く（他のアプリに横取りされないように）。
            // v1.2.5 メルカリだけはメルカリのアプリで検索画面を開く（入っていなければ Chrome）
            val opener = FleaTarget.openerFor(this, u)
            if (opener != null) {
                i.setPackage(opener)
                try {
                    startActivity(i)
                } catch (_: ActivityNotFoundException) {
                    // メルカリのアプリが受けられなかった時は Chrome、それも無ければ端末の既定
                    i.setPackage(if (opener != FleaTarget.CHROME && FleaTarget.hasChrome(this)) FleaTarget.CHROME else null)
                    try { startActivity(i) } catch (_: ActivityNotFoundException) { i.setPackage(null); startActivity(i) }
                }
            } else startActivity(i)
            if (u.scheme == "https" || u.scheme == "http" || u.scheme == "intent") {
                FleaTarget.opened(this, u)
                ScrollService.instance?.refresh()   // 「開く」を押した時だけ「戻る」ボタンを出す
                // 検索画面の判定に使うため、メルコレの検索ワード欄の言葉を覚える（v1.1.3）
                try {
                    web.evaluateJavascript(KEYWORD_JS) { r ->
                        val w = try { org.json.JSONTokener(r).nextValue() as? String } catch (_: Throwable) { null }
                        FleaTarget.setKeyword(this, w)
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (e: Throwable) {
            showError(e, "開けませんでした: $u")
        }
    }

    private fun fileIntent(params: WebChromeClient.FileChooserParams): Intent {
        val accept = params.acceptTypes.joinToString(",").lowercase()
        val multi = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        when {
            accept.contains("image") -> {
                i.type = "image/*"
                // 撮った写真の保存先（Pictures/MercolleDroid）を最初に開く
                i.putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents",
                        "primary:${ShotSaver.folderLabel()}"
                    )
                )
            }
            accept.contains("video") -> i.type = "video/*"
            else -> i.type = "*/*"   // データの読み込み（.json）は種類の判定が端末ごとに違うので全部見せる
        }
        if (multi) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        return i
    }

    // ---------- 撮った写真をメルコレへ渡す ----------
    /**
     * 撮影が終わってこの画面に戻ったら、撮った写真をメルコレの「写真を選ぶ」に入れたのと同じ形で渡す。
     * 写真はこのアプリの中だけの URL（https://yosqiyuan-create.github.io/mercolle/__droid__/shot/番号）で
     * WebView に出し（ネットには出ない）、メルコレ側の JavaScript で File にして photoInput に入れる。
     */
    private fun maybeImport() {
        if (!pageReady || importing || CaptureState.isActive) return
        val shots = ShotHandoff.list(this)
        if (shots.isEmpty()) return
        importing = true
        servedShots = shots
        val names = JSONArray().also { a -> shots.forEach { a.put(it.name) } }
        val info = ShotHandoff.info(this) ?: "null"
        web.evaluateJavascript(importJs(shots.size, names.toString(), info), null)
    }

    private fun serveShot(url: String): WebResourceResponse? {
        if (!url.startsWith(SHOT_PREFIX)) return null
        val idx = url.removePrefix(SHOT_PREFIX).substringBefore('?').toIntOrNull()
        val shot = idx?.let { servedShots.getOrNull(it) }
        val headers = mapOf("Cache-Control" to "no-store")
        if (shot == null) {
            return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, ByteArrayInputStream(ByteArray(0)))
        }
        return try {
            val ins = contentResolver.openInputStream(shot.uri) ?: throw IllegalStateException("開けません: ${shot.uri}")
            WebResourceResponse("image/png", null, 200, "OK", headers, ins)
        } catch (e: Throwable) {
            val msg = App.fullText(e, "写真を読めませんでした").toByteArray()
            WebResourceResponse("text/plain", "utf-8", 500, "Error", headers, ByteArrayInputStream(msg))
        }
    }

    inner class Bridge {
        /** v1.2.18 メルコレのサイトのボタン：押したサイト（id）・検索ワード・メルコレが作った検索 URL */
        @JavascriptInterface
        fun collect(site: String, word: String, url: String) {
            runOnUiThread { collectFromMercolle(site, word, url) }
        }

        /** v1.2.18 メルコレが「ドロイドの中で動いているか」を確かめる用 */
        @JavascriptInterface
        fun version(): String = BuildConfig.VERSION_NAME

        @JavascriptInterface
        fun importDone(n: Int) {
            runOnUiThread {
                ShotHandoff.clear(this@MainActivity)
                importing = false
            }
        }

        @JavascriptInterface
        fun importFailed(text: String) {
            runOnUiThread {
                // 失敗した写真は Pictures/MercolleDroid に残っているので、「写真を選ぶ」から選べる
                ShotHandoff.clear(this@MainActivity)
                importing = false
                showErrorText(App.fullText(RuntimeException(text), "撮った写真をメルコレに渡せませんでした（写真は ${ShotSaver.folderLabel()} にあります）"))
            }
        }

        @JavascriptInterface
        fun dlBegin(name: String, mime: String): String = downloads.begin(name, mime)

        @JavascriptInterface
        fun dlChunk(id: String, base64: String) = downloads.chunk(id, base64)

        @JavascriptInterface
        fun dlEnd(id: String) {
            val where = downloads.end(id)
            runOnUiThread { Toast.makeText(this@MainActivity, "保存しました：$where", Toast.LENGTH_LONG).show() }
        }

        @JavascriptInterface
        fun dlFail(text: String) {
            downloads.abortAll()
            showErrorText(App.fullText(RuntimeException(text), "データを書き出せませんでした"))
        }
    }

    // ---------- 撮影開始 ----------
    private fun onStartPressed() {
        try {
            if (CaptureState.isActive || Collector.running) return
            if (!ScrollService.isEnabled(this) || ScrollService.instance == null) {
                openA11ySettings()
                return
            }
            if (Build.VERSION.SDK_INT < 29 &&
                checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingStart = true
                requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
                return
            }
            askScreenCapture()
        } catch (e: Throwable) {
            showError(e, "撮影を始められませんでした")
        }
    }

    private fun askScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Android 14 以降は「画面全体」を撮る形で許可を求める（1つのアプリだけの共有にしない）
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAPTURE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE && pendingStart) {
            pendingStart = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                try { askScreenCapture() } catch (e: Throwable) { showError(e, "撮影を始められませんでした") }
            } else {
                showError(SecurityException("写真の保存（ストレージ）が許可されませんでした"), "撮影を始められませんでした")
            }
        }
    }

    @Deprecated("Activity の結果受け取り")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            val cb = fileCallback
            fileCallback = null
            if (cb == null) return
            if (resultCode != RESULT_OK || data == null) { cb.onReceiveValue(null); return }
            val uris = mutableListOf<Uri>()
            val clip = data.clipData
            if (clip != null) for (k in 0 until clip.itemCount) clip.getItemAt(k).uri?.let { uris += it }
            if (uris.isEmpty()) data.data?.let { uris += it }
            cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
            return
        }
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) return  // 許可画面でキャンセル：何もしない
        try {
            shownError = null
            CaptureState.starting(ShotSaver.folderLabel())
            // 撮影が始まったら「戻る」ボタンは片付ける（写真に写らないように。撮影中は赤い「止める」）
            FleaTarget.endViewing(this)
            ScrollService.instance?.refresh()
            val svc = Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            startForegroundService(svc)
            // 「開く」で開いた検索画面を前に出す（v1.1.4）。撮影はその画面で進む。
            //  - 「開く」と同じ URL を同じ形でもう一度渡す（FleaTarget.bringBackIntent）。
            //    メルカリ等のアプリはその検索画面を出し、Chrome は「開く」と同じタブで検索画面を出す。
            //  - 「最近使ったアプリ」2回の切り替え（v1.0.8〜1.1.3）は、端末によって1つ前ではないアプリ
            //    （Facebook 等）が出たのでやめた。アプリの起動 Intent（トップ／登録画面になる）も使わない。
            //  - 「開く」をまだ使っていない時は、今までどおりこの画面を後ろに下げるだけ
            val back = FleaTarget.bringBackIntent(this)
            var shown = false
            if (back != null) {
                try { startActivity(back); shown = true } catch (_: Throwable) {}
            }
            if (!shown) moveTaskToBack(true)
        } catch (e: Throwable) {
            CaptureState.failed(App.fullText(e, "撮影を始められませんでした"))
            showError(e, "撮影を始められませんでした")
        }
    }

    companion object {
        @Volatile var current: MainActivity? = null

        /** メルコレの検索ワード欄の中身（無ければ localStorage の keyword） */
        private const val KEYWORD_JS = """(function(){try{var e=document.getElementById('keyword');if(e&&e.value)return e.value;for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);if(/keyword/i.test(k)){var v=localStorage.getItem(k);try{v=JSON.parse(v)}catch(_){}if(typeof v==='string'&&v)return v}}}catch(_){}return ''})()"""
        /** 画面が作られてから壊れるまでの間のこの画面（撮影開始で後ろに下げる時に使う） */
        @Volatile var live: MainActivity? = null

        const val MERCOLLE_HOST = "yosqiyuan-create.github.io"
        const val MERCOLLE_PATH = "/mercolle"
        const val MERCOLLE_URL = "https://$MERCOLLE_HOST$MERCOLLE_PATH/"
        const val SHOT_PREFIX = "${MERCOLLE_URL}__droid__/shot/"

        private const val REQ_CAPTURE = 1
        private const val REQ_STORAGE = 2
        private const val REQ_FILE = 3
        private const val REQ_STORAGE_FIRST = 4

        private fun importJs(n: Int, namesJson: String, infoJson: String): String = """
            (function (n, names, info) {
              var B = ${JSONArray().put(SHOT_PREFIX).toString().removePrefix("[").removeSuffix("]")};
              var wait = function (ms) { return new Promise(function (r) { setTimeout(r, ms); }); };
              (async function () {
                try {
                  var inp = null;
                  for (var t = 0; t < 200; t++) {
                    inp = document.getElementById('photoInput');
                    if (inp && window.__mercolle) break;
                    await wait(100);
                  }
                  if (!inp) throw new Error('メルコレの写真の入れ口（photoInput）が見つかりません');
                  var base = Date.now() - n * 1000;
                  var dt = new DataTransfer();
                  for (var i = 0; i < n; i++) {
                    var r = await fetch(B + i + '?t=' + Date.now(), { cache: 'no-store' });
                    if (!r.ok) throw new Error((i + 1) + '枚目の写真を読めません（' + r.status + '）\n' + (await r.text()));
                    var b = await r.blob();
                    dt.items.add(new File([b], names[i], { type: 'image/png', lastModified: base + i * 1000 }));
                  }
                  var tab = document.querySelector('button[data-tab="import"]');
                  if (tab) tab.click();
                  // 撮影の時間（v1.1.6）：メルコレがログと確認画面に出し、取り込み後に消す
                  if (info) window.__mercolleShotInfo = info;
                  inp.files = dt.files;
                  inp.dispatchEvent(new Event('change', { bubbles: true }));
                  MercolleDroid.importDone(n);
                } catch (e) {
                  MercolleDroid.importFailed(String((e && e.stack) || e));
                }
              })();
            })($n, $namesJson, $infoJson);
        """.trimIndent()
    }
}
