package jp.urushihara.mercolledroid

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 撮影の本体（フォアグラウンドサービス）。
 * MediaProjection で画面を写し、ScrollService でスクロールさせる、を繰り返す。
 */
class CaptureService : Service() {

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var worker: Thread? = null

    private val lock = Any()
    private var latest: Image? = null
    private var frameCount = 0L

    @Volatile private var stopRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            requestStop()
            return START_NOT_STICKY
        }
        if (worker != null) return START_NOT_STICKY

        // Android 14 以降は、許可をもらった後すぐにフォアグラウンドにしないと撮影できない
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        }

        stopRequested = false
        worker = Thread({ runCapture(resultCode, data) }, "mercolledroid-capture").also { it.start() }
        return START_NOT_STICKY
    }

    fun requestStop() {
        stopRequested = true
    }

    // ---------- 撮影の流れ ----------
    private fun runCapture(resultCode: Int, data: Intent?) {
        var endedByScreenEnd = false
        try {
            if (resultCode != Activity.RESULT_OK || data == null) {
                throw IllegalStateException("画面の撮影が許可されませんでした（resultCode=$resultCode）")
            }
            setUpProjection(resultCode, data)

            val a11y = ScrollService.instance
                ?: throw IllegalStateException("ユーザー補助の「メルコレドロイド」がオフです。設定 → ユーザー補助 でオンにしてください。")
            a11y.showOverlay { requestStop() }

            ShotHandoff.clear(this)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.JAPAN).format(Date())

            // フリマの検索画面が前に出るのを待つ。出たら、描画が落ち着くまで START_DELAY_MS 待ってから撮り始める。
            //  1. MainActivity が「1つ前のアプリに切り替え」をしている（今開いている検索画面がそのまま出る）
            //  2. SWITCH_WAIT_MS 待ってもフリマが出なければ、「開く」の URL を開き直す（FleaTarget.bringBackIntent）
            waitFirstFrame()
            bringFleaToFront()   // 確かめられなければ例外で止まる（違う画面は撮らない）
            if (stopRequested) return

            CaptureState.running()
            var prev: ScreenSig? = null
            var n = 0

            while (!stopRequested && n < MAX_SHOTS) {
                if (n > 0) {
                    val s = ScrollService.instance
                        ?: throw IllegalStateException("撮影中にユーザー補助の「メルコレドロイド」がオフになりました。")
                    s.swipeUpBlocking(SCROLL_FRACTION)
                    if (!sleepUnlessStopped(SCROLL_WAIT_MS)) break
                }

                var bmp = grab()
                var sig = ScreenSig.of(bmp)
                if (sig.isSameScreen(prev)) {
                    // 読み込み中かもしれないので、もう一度だけ待って見直す
                    bmp.recycle()
                    if (!sleepUnlessStopped(SCROLL_WAIT_MS)) break
                    bmp = grab()
                    sig = ScreenSig.of(bmp)
                    if (sig.isSameScreen(prev)) {
                        bmp.recycle()
                        endedByScreenEnd = true
                        break
                    }
                }

                n++
                val name = "${stamp}_${"%03d".format(n)}.png"
                val uri = ShotSaver.save(this, bmp, name, System.currentTimeMillis())
                ShotHandoff.add(this, uri, name)
                bmp.recycle()
                prev = sig
                CaptureState.shot(n)
                ScrollService.instance?.setOverlayCount(n)
            }
            CaptureState.finished(byEnd = endedByScreenEnd || n >= MAX_SHOTS)
            recordTiming(stopped = !(endedByScreenEnd || n >= MAX_SHOTS))
        } catch (e: Throwable) {
            CaptureState.failed(App.fullText(e, "撮影中のエラー"))
            recordTiming(stopped = true)
        } finally {
            // 開始待ちの途中で止めた時なども、「撮影中」のまま残さない（残ると「戻る」と「撮影開始」が出なくなる）
            if (CaptureState.isActive) CaptureState.finished(byEnd = false)
            FleaTarget.endViewing(this)  // 撮影が終わったら「フリマ画面を見ている」状態も終える
            tearDown()
            ScrollService.instance?.removeOverlay()
            ScrollService.instance?.bringAppToFront()
            worker = null
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
        }
    }

    private fun setUpProjection(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("画面の撮影を始められませんでした（MediaProjection が null）")
        projection = p

        val t = HandlerThread("mercolledroid-image").also { it.start() }
        imageThread = t
        val handler = Handler(t.looper)

        // 通知のチップ等から撮影が止められた時
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { requestStop() }
        }, handler)

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        val w = metrics.widthPixels
        val h = metrics.heightPixels

        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
            synchronized(lock) {
                latest?.close()
                latest = img
                frameCount++
            }
        }, handler)
        reader = r

        display = p.createVirtualDisplay(
            "mercolledroid", w, h, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, handler
        )
    }

    /**
     * 撮影前に、「開く」で開いた検索画面が前に出ているのを確かめる（v1.1.3）。
     * 確かめ方（検索画面の特徴。v1.1.5）：前のアプリがこのアプリでもホーム画面でもなく、次のどれかを満たす事
     *  - 検索ワード（「開く」を押した時のメルコレの検索ワード）＋並び替え・絞り込みの表示（SORT_WORDS）
     *  - 検索ワード＋値段の表示1個以上
     *  - 値段の表示 MIN_PRICES 個以上
     *    値段＝¥1,234・1,234円・数字だけの 2500 など画面の文字はユーザー補助で読む（この確認の時だけ。保存も送信もしない）。
     * v1.1.2 の「画面の指紋の一致率」は、端末の画面の撮り方の違いで 0% になり使えなかったのでやめた。
     * 前に出し方（v1.1.4）：「開く」と同じ URL をもう一度渡す（MainActivity が撮影開始の直後に1回、ここで出し直し）。
     * アプリの起動 Intent（メルカリのトップ／登録画面になる）と「最近使ったアプリ」2回（Facebook 等が出た）は使わない。
     * 関係ないアプリが出ても無視して出し直す。ROUNDS 回出し直しても確かめられなければ、撮影を始めずに止め、
     * 理由（何の画面が出ていたか）をエラー全文に書く。
     */
    private fun bringFleaToFront() {
        val ref = ScrollService.fleaRef
        val words = FleaTarget.keywords(this)
        val log = StringBuilder()
        for (round in 1..ROUNDS) {
            if (stopRequested) return
            val name = if (round == 1) "「開く」の検索画面を出す（撮影開始の直後）" else "「開く」の検索画面を出し直す（${round}回目）"
            if (round > 1) {
                // 関係ないアプリ（Facebook 等）が出ていても無視して、検索画面を出し直す
                FleaTarget.bringBackIntent(this)?.let { i -> try { startActivity(i) } catch (_: Throwable) {} }
            }
            waitFront(SWITCH_WAIT_MS) { fleaInFront() }
            // 読み込みに時間がかかるので、少し間をあけて何回か見る
            var res: Pair<Boolean, String> = false to "（見ていない）"
            for (look in 1..LOOKS) {
                if (!sleepUnlessStopped(SETTLE_MS)) return
                res = checkScreen(words)
                if (res.first) break
            }
            log.append("・").append(name).append(" → ").append(res.second).append('\n')
            if (res.first) return
        }
        val refText = if (ref == null) "「戻る」を押した時の画面の記録：なし（「戻る」ボタンでメルコレドロイドに戻っていない）"
        else "「戻る」を押した時の画面：${ref.pkg ?: "不明"} / ${ref.cls ?: "不明"}（${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.JAPAN).format(java.util.Date(ref.at))}）"
        throw IllegalStateException(
            "検索画面が前に出ているのを確かめられなかったので、撮影を始めずに止めました。\n" +
                "検索ワード：${if (words.isEmpty()) "不明" else words.joinToString("／")}\n" +
                "開いた URL：${FleaTarget.url(this) ?: "不明"}\n" +
                refText + "\n" + log.toString()
        )
    }

    /** 今の画面が検索画面か。結果と、何の画面が出ていたか（理由）を返す */
    private fun checkScreen(words: List<String>): Pair<Boolean, String> {
        val a = ScrollService.instance
        val pkg = a?.frontPackage()
        val cls = a?.frontClassName()
        val what = "前の画面: ${pkg ?: "不明"} / ${cls ?: "不明"}"
        if (!fleaInFront()) return false to "$what（メルコレドロイドかホーム画面、または不明）"
        val texts = a?.collectScreenTexts()
            ?: return false to "$what（画面の文字を読めない。ユーザー補助をオフ→オンにし直すと直る事があります）"
        val norm = texts.map { normalize(it) }
        val hit = words.firstOrNull { w ->
            val n = normalize(w)
            if (n.isEmpty()) false
            else if (norm.any { it.contains(n) }) true
            else {
                // 「Gショック 中古」のように複数の言葉の時は、全部の言葉がどこかに出ていれば良い
                val parts = w.split(Regex("[\\s　]+")).map { normalize(it) }.filter { it.isNotEmpty() }
                parts.size > 1 && parts.all { p -> norm.any { it.contains(p) } }
            }
        }
        // 値段：「¥7,500」「7,500円」はどこに出ていても数える（1つの文字の中に複数あれば全部）。
        // 「2500」「7,500」のような数字だけの表示（その文字全体が数字）も値段として数える
        val prices = texts.sumOf { t ->
            val n = PRICE.findAll(t).count()
            if (n > 0) n else if (BARE_PRICE.matches(t.trim())) 1 else 0
        }
        val sortWord = SORT_WORDS.firstOrNull { w -> norm.any { it.contains(normalize(w)) } }
        // 検索画面と認める条件（v1.1.5。どれか1つ）
        val a1 = hit != null && sortWord != null          // 検索ワード＋並び替え・絞り込みの表示
        val a2 = hit != null && prices >= 1               // 検索ワード＋値段1個以上
        val a3 = prices >= MIN_PRICES                     // 値段3個以上
        val ok = a1 || a2 || a3
        val sample = texts.asSequence().map { it.replace('\n', ' ').trim() }.filter { it.isNotEmpty() }
            .distinct().take(12).joinToString("｜") { if (it.length > 16) it.take(16) + "…" else it }
        val mark = { b: Boolean -> if (b) "○" else "×" }
        val detail = "$what、検索ワード${if (hit != null) "あり（$hit）" else "なし"}、" +
            "並び替え・絞り込みの表示${if (sortWord != null) "あり（$sortWord）" else "なし"}、値段の表示 ${prices}個。" +
            "判定の内訳：検索ワード＋並び替え ${mark(a1)}／検索ワード＋値段1個以上 ${mark(a2)}／値段${MIN_PRICES}個以上 ${mark(a3)}" +
            "（どれか○で検索画面）、画面の文字の例: $sample"
        return ok to detail
    }

    private fun normalize(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).lowercase().replace(Regex("[\\s　]+"), "")

    /**
     * 撮影の時間を残す（v1.1.6）：
     *  - メルコレへ渡す（ShotHandoff の info。メルコレが window.__mercolleShotInfo から読んでログと確認画面に出す）
     *  - このアプリの撮影ログ（最近 50 回分。上の帯の撮影結果を長押しでコピー）
     */
    private fun recordTiming(stopped: Boolean) {
        try {
            val st = CaptureState
            if (st.startedAt == 0L) return
            val info = org.json.JSONObject()
                .put("count", st.count)
                .put("startedAt", st.startedAt)
                .put("endedAt", st.endedAt)
                .put("ms", st.elapsedMs())
                .put("stopped", stopped)
            ShotHandoff.setInfo(this, info.toString())
            val f = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.JAPAN)
            ShotHandoff.appendLog(
                this,
                "${f.format(Date(st.startedAt))} 〜 ${f.format(Date(st.endedAt))}　${st.summary()}"
            )
        } catch (_: Throwable) {
        }
    }

    private fun fleaInFront(): Boolean = ScrollService.instance?.isOtherAppInFront() == true

    /** 前のアプリが ok になるまで待つ（最大 ms）。なれば true */
    private fun waitFront(ms: Long, ok: (String?) -> Boolean): Boolean {
        val until = SystemClock.uptimeMillis() + ms
        while (!stopRequested && SystemClock.uptimeMillis() < until) {
            if (ok(ScrollService.instance?.frontPackage())) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun waitFirstFrame() {
        val until = SystemClock.uptimeMillis() + 5000
        while (SystemClock.uptimeMillis() < until && !stopRequested) {
            synchronized(lock) { if (latest != null) return }
            Thread.sleep(50)
        }
    }

    /** 浮動ボタンを消してから、今の画面を1枚もらう */
    private fun grab(): Bitmap {
        val a11y = ScrollService.instance
        a11y?.setOverlayVisibleBlocking(false)
        try {
            Thread.sleep(OVERLAY_HIDE_MS)
            return synchronized(lock) {
                val img = latest ?: throw IllegalStateException("画面の映像が届いていません（撮影の許可が切れた可能性）")
                imageToBitmap(img)
            }
        } finally {
            a11y?.setOverlayVisibleBlocking(true)
        }
    }

    private fun imageToBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val paddedW = rowStride / pixelStride
        val buf = plane.buffer
        buf.rewind()
        val padded = Bitmap.createBitmap(paddedW, img.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buf)
        if (paddedW == img.width) return padded
        val exact = Bitmap.createBitmap(padded, 0, 0, img.width, img.height)
        padded.recycle()
        return exact
    }

    /** 止めるボタンが押されたら false を返す */
    private fun sleepUnlessStopped(ms: Long): Boolean {
        val until = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < until) {
            if (stopRequested) return false
            Thread.sleep(100)
        }
        return !stopRequested
    }

    private fun tearDown() {
        try { display?.release() } catch (_: Throwable) {}
        display = null
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        synchronized(lock) {
            try { latest?.close() } catch (_: Throwable) {}
            latest = null
        }
        try { reader?.close() } catch (_: Throwable) {}
        reader = null
        imageThread?.quitSafely()
        imageThread = null
    }

    override fun onDestroy() {
        stopRequested = true
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "撮影中", NotificationManager.IMPORTANCE_LOW))
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("メルコレドロイド")
            .setContentText("撮影中")
            .setOngoing(true)
            .build()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "jp.urushihara.mercolledroid.STOP"
        private const val CHANNEL = "capture"
        private const val NOTIF_ID = 1

        /**
         * スクロール量：画面の約4割。
         * 指示書の想定は約8割だったが、メルコレ v1.6.0 の写真取り込みは「前の写真とのずれ」を
         * 画面の高さの半分弱までしか探さない（js/vision.js の estimateShift）。8割・6割・5割では
         * 重なりを見つけられず、別の商品を重複として消してしまう事を疑似一覧で確かめたので、撮影側を4割に合わせた。
         */
        const val SCROLL_FRACTION = 0.4f
        /** スクロールしてから撮るまでの待ち（ページの読み込み待ち） */
        const val SCROLL_WAIT_MS = 2000L
        /** 撮影開始から1枚目までの待ち（フリマの画面に戻る時間） */
        const val START_DELAY_MS = 2500L
        /** フリマの画面が前に出るのを待つ上限 */
        const val FRONT_WAIT_MS = 8000L
        /** 「1つ前のアプリに切り替え」でフリマが出るのを待つ上限（出なければ URL を開き直す） */
        const val SWITCH_WAIT_MS = 3000L
        /** 「後ろに下げる」の後に待つ上限 */
        const val STEP_WAIT_MS = 2500L
        /** 画面が切り替わってから、描画が落ち着くまで待つ時間 */
        const val SETTLE_MS = 1500L
        /** 商品一覧と見る値段の表示の数 */
        const val MIN_PRICES = 3
        /** 検索画面を出す回数（1回目＋出し直し） */
        const val ROUNDS = 3
        /** 1回出すごとに画面を見る回数（SETTLE_MS おき） */
        const val LOOKS = 3
        /** 値段の表示（¥1,234・￥1234・1,234円） */
        val PRICE = Regex("[¥￥]\\s?[0-9][0-9,]*|[0-9][0-9,]*\\s?円")
        /** 数字だけの値段の表示（2500・7,500・12,000）。3桁以上 */
        val BARE_PRICE = Regex("[0-9]{1,3}(,[0-9]{3})+|[0-9]{3,7}")
        /** 検索結果の画面に出る並び替え・絞り込みの表示（メルカリ・Yahoo!フリマ・ラクマ・ヤフオク） */
        val SORT_WORDS = listOf(
            "絞り込み", "絞込み", "絞込", "並び替え", "並べ替え", "おすすめ順", "新しい順", "新着順", "人気順",
            "価格の安い順", "価格の高い順", "安い順", "高い順", "販売中のみ", "売り切れ", "販売状況", "検索結果",
            "検索条件", "入札件数", "残り時間", "落札"
        )
        /** 浮動ボタンを消してから撮るまでの待ち */
        const val OVERLAY_HIDE_MS = 250L
        /** 念のための上限（ずっと終わらない画面への備え） */
        const val MAX_SHOTS = 500
    }
}
