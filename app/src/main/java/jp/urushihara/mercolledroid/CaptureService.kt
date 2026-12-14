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
            bringFleaToFront()
            if (stopRequested) return
            if (!sleepUnlessStopped(START_DELAY_MS)) return
            // 描画が落ち着くまで待つ間に別の画面になっていないか、もう一度だけ確かめる
            if (!fleaInFront()) {
                bringFleaToFront()
                if (stopRequested) return
                if (!sleepUnlessStopped(START_DELAY_MS)) return
            }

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
        } catch (e: Throwable) {
            CaptureState.failed(App.fullText(e, "撮影中のエラー"))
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
     * 撮影前に、「開く」で開いたままのフリマの画面（検索画面）を前に出す（v1.1.0）。
     * 「前に出た」＝このアプリでもホーム画面でもないアプリが前にいる（浮動ボタンの知らせは数えない）。
     * アプリの起動し直し（メルカリのトップ画面になる）を避けるため、起動し直さない方法から順に試す：
     *  1. 1つ前のアプリへ切り替え（MainActivity が既に1回やっている。「最近使ったアプリ」2回）
     *  2. メルコレドロイドの画面を後ろに下げる（moveTaskToBack）
     *  3. もう一度「1つ前のアプリへ切り替え」
     *  4. 最後の手段：「開く」と同じ URL を開き直す
     * それでも出なければ、違う画面を撮らないようにエラーで止める。
     */
    private fun bringFleaToFront() {
        if (fleaInFront() || waitFront(SWITCH_WAIT_MS) { fleaInFront() }) return
        if (stopRequested) return

        MainActivity.live?.let { a -> a.runOnUiThread { try { a.moveTaskToBack(true) } catch (_: Throwable) {} } }
        if (waitFront(STEP_WAIT_MS) { fleaInFront() } || stopRequested) return

        ScrollService.instance?.switchToPreviousApp()
        if (waitFront(SWITCH_WAIT_MS) { fleaInFront() } || stopRequested) return

        FleaTarget.bringBackIntent(this)?.let { i -> try { startActivity(i) } catch (_: Throwable) {} }
        if (waitFront(FRONT_WAIT_MS) { fleaInFront() } || stopRequested) return

        throw IllegalStateException(
            "フリマの画面を前に出せませんでした（今前にあるアプリ: ${ScrollService.instance?.frontPackage() ?: "不明"}）。\n" +
                "違う画面を撮らないように止めました。フリマの検索画面を出してから、もう一度「撮影開始」を押してください。"
        )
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
        /** 浮動ボタンを消してから撮るまでの待ち */
        const val OVERLAY_HIDE_MS = 250L
        /** 念のための上限（ずっと終わらない画面への備え） */
        const val MAX_SHOTS = 500
    }
}
