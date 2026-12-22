package jp.urushihara.mercolledroid

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.2.0 裏の文字で収集する。
 * 読む（ScrollService.readNodes）→ 取り出す（CollectParser）→ 1画面スクロール → 少し待つ、を繰り返す。
 * 新しい商品が3回続けて出なければ、ヤフーフリマ・ラクマ・ヤフオクは「次のページ」を押して続け、無ければ終わる。
 * 読んだ文字は外へ送らない。結果は端末の Download/MercolleDroid/ に保存するだけ。
 */
object Collector {
    @Volatile var running = false
        private set
    @Volatile private var stopReq = false

    private const val NO_NEW_LIMIT = 3

    private val rnd = java.util.Random()
    private fun rf(a: Float, b: Float) = a + rnd.nextFloat() * (b - a)
    private fun rl(a: Long, b: Long) = a + (rnd.nextDouble() * (b - a)).toLong()

    /** v1.2.11 エラー・確認画面の文字（出たらその場で止まる） */
    private val BLOCKED = Regex(
        "アクセスが集中|アクセスを制限|アクセスが制限|アクセス制限|しばらく時間を(おいて|空けて|置いて)|時間をおいて再度|" +
            "ロボットではありません|ロボットでない|reCAPTCHA|画像認証|不正なアクセス|不正アクセス|Too Many Requests|403 Forbidden|Access Denied|" +
            "エラーが発生しました|通信エラー|接続できません|ログインしてください|ログインが必要|パスワードを入力|パスワードをお忘れ|ログインして(続ける|ご利用)|再度ログイン|再ログイン|セッションが切れ|本人確認をお願い|利用を制限"
    )

    private fun blockedText(nodes: List<RNode>): String? =
        nodes.firstOrNull { it.text.length <= 80 && BLOCKED.containsMatchIn(it.text) }?.text?.trim()

    /**
     * v1.2.11 人が画面を見ている速さに落とす：
     *  - スクロールの間隔は毎回 1.5〜4秒の間で変える
     *  - たまに5〜15秒眺める・数十秒（20〜50秒）止まる、3〜7分に1回は1〜3分じっと見る。休憩中はログに「休憩◯秒」
     *  - たまに上へ戻る（v1.2.14：小さく／大きく、ゆっくり／速く。v1.2.15：戻った後は20〜60秒止まって見直し、新しい商品が出るまで下へ進む）
     *  - 速さが1分150件を超えそうなら待つ（「速さ調整◯秒」）
     *  - 「次のページ」はページの最後まで読んでから10〜30秒（毎回違う時間）置いて押す（v1.2.13）
     */
    private val pace = Pace()

    private class Pace {
        var nextLongBreakAt = 0L
        fun reset() { nextLongBreakAt = System.currentTimeMillis() + rl(3 * 60_000, 7 * 60_000) }

        fun beforeScroll(phaseItems: Int, phaseStart: Long) {
            val now = System.currentTimeMillis()
            if (nextLongBreakAt == 0L) reset()
            when {
                // 1〜3分じっと見ている（3〜7分に1回）
                now >= nextLongBreakAt -> { rest(rl(60_000, 180_000)); reset() }
                // 数十秒止まる
                rnd.nextDouble() < 0.05 -> rest(rl(20_000, 50_000))
                // 1つの商品を少し眺める
                rnd.nextDouble() < 0.10 -> rest(rl(5_000, 15_000))
            }
            // 速さの上限（1分 MAX_PER_MIN 件）
            val needMs = (phaseItems * 60_000.0 / MAX_PER_MIN).toLong()
            val elapsed = System.currentTimeMillis() - phaseStart
            if (needMs > elapsed + 1000) {
                val w = minOf(needMs - elapsed, 60_000L)
                CollectState.log("速さ調整${w / 1000}秒")
                sleepUnlessStopped(w)
            }
            val gap = rl(1500, 4000)
            lastGap = gap
            sleepUnlessStopped(gap)
        }

        var lastGap = 0L

        /**
         * v1.2.14 たまに上へ戻る。戻る距離も速さも毎回変える。
         *  - 小さく（10〜30%）／中くらい（30〜50%）／急にかなり上まで（55〜85%、2回続けてなぞる事も）
         *  - 速さは ゆっくり（800〜1300ms）／ふつう（450〜800ms）／速く（180〜400ms）
         *  - 戻った後は下へ数回進むまで次の戻りはしない。大きく戻るのは2分以上あける（同じ所を行き来しない）
         * 戻った距離（画面何枚分か）を返す。戻らなかった時は 0
         */
        private var forwardSinceBack = 0
        private var needForward = rl(3, 6).toInt()
        private var lastBigBackAt = 0L
        private var lastBack = 0f
        private var lastReview = 0L

        fun forwardDone() { forwardSinceBack++ }

        fun maybeScrollBack(svc: ScrollService): Float {
            if (forwardSinceBack < needForward) return 0f
            if (rnd.nextDouble() >= 0.15) return 0f
            val now = System.currentTimeMillis()
            val r = rnd.nextDouble()
            val bigOk = now - lastBigBackAt > 120_000
            var dist = when {
                bigOk && r < 0.20 -> { lastBigBackAt = now; rf(0.55f, 0.85f) }
                r < 0.55 -> rf(0.10f, 0.30f)
                else -> rf(0.30f, 0.50f)
            }
            // 前回と似た距離なら引き直す（同じ動きをしない）
            var tries = 0
            while (tries++ < 10 && kotlin.math.abs(dist - lastBack) < 0.04f) dist = (dist + rf(-0.12f, 0.12f)).coerceIn(0.10f, 0.85f)
            lastBack = dist
            // 大きく戻る時は2回に分けてなぞる事もある
            val parts = if (dist > 0.60f && rnd.nextDouble() < 0.5) listOf(dist * rf(0.45f, 0.60f)).let { it + (dist - it[0]) } else listOf(dist)
            var total = 0f
            for (d in parts) {
                if (stopReq) break
                val ms = when (rnd.nextInt(3)) { 0 -> rl(800, 1300); 1 -> rl(450, 800); else -> rl(180, 400) }
                val y0 = rf(0.10f, (0.92f - d).coerceAtLeast(0.11f))
                val y1 = (y0 + d).coerceAtMost(0.94f)
                val dd = y1 - y0
                CollectState.log("上 ${(dd * 100).toInt()}% ${ms}ms")
                svc.swipe(rf(0.18f, 0.62f), y0, y1, ms, rnd.nextDouble() < 0.6, rf(-0.04f, 0.04f), rf(-0.05f, 0.05f))
                total += dd
                sleepUnlessStopped(rl(400, 1200))
            }
            // v1.2.15 戻った所で数十秒止まって見直す（毎回違う時間。前回と2秒以上ずらす）
            var w: Long
            var t = 0
            do { w = rl(20_000, 60_000); t++ } while (t < 10 && kotlin.math.abs(w - lastReview) < 2000)
            lastReview = w
            CollectState.log("見直し${w / 1000}秒")
            sleepUnlessStopped(w)
            forwardSinceBack = 0
            needForward = rl(3, 7).toInt()
            return total
        }

        /** v1.2.13 「次のページ」の前は10〜30秒、毎回違う時間（前回と1秒以上ずらす）待つ */
        private var lastPageWait = 0L

        fun beforeNextPage() {
            var w: Long
            var tries = 0
            do { w = rl(10_000, 30_000); tries++ } while (tries < 10 && kotlin.math.abs(w - lastPageWait) < 1000)
            lastPageWait = w
            CollectState.log("次のページまで${w / 1000}秒")
            sleepUnlessStopped(w)
        }

        private fun rest(ms: Long) {
            CollectState.log("休憩${ms / 1000}秒")
            sleepUnlessStopped(ms)
        }
    }

    private const val MAX_PER_MIN = 150.0
    private val SALE_STATE = Regex("販売中|売り切れ|売切|SOLD|販売状況|すべての商品|販売済")
    /** スクロールの後、新しい商品が出るまで待つ最長（v1.2.3） */
    private const val WAIT_NEW_MAX_MS = 3000L
    private const val POLL_MS = 400L
    private const val WAIT_AFTER_PAGE_MS = 3500L
    private const val MAX_ROUNDS = 3000
    private const val MAX_PAGES = 200
    private const val MAX_MS = 3 * 60 * 60 * 1000L
    private const val READ_MAX_NODES = 20000

    private val NEXT_EXACT = Regex("^(次へ|次へ\\s?[>＞›»]|次のページ|次のページへ|次の[0-9]+件|次\\s?[>＞›»]|[>＞›»]|next|Next|NEXT|Next page|Go to next search page|次の検索ページへ移動)$")

    /** v1.2.10 1つの検索ワードを 販売中 → 売り切れ の2回に分けて集める。ONE＝1回だけ（ヤフオク落札相場・その他） */
    enum class Stage(val label: String) { ON_SALE("販売中"), SOLD("売り切れ"), ONE(""),
        /** v1.2.17 お店のサイト：1つの一覧に販売中と売り切れ（品切れ・在庫なし）が混ざる。印で分ける */
        SHOP(""),
        /** v1.2.17 ハードオフの2回目：販売終了の印がある物だけ取る */
        SOLD_MARKED("売り切れ") }

    /** 1回の収集（販売中＋売り切れ）で共通の物 */
    private class Ctx(val site: Site, val closed: Boolean, val word: String, val url: String?) {
        /** v1.2.23 eBay：今集めている分類の名前（保存に付ける）と、1つの分類で進むページの上限 */
        var cat = ""
        var maxPages = MAX_PAGES
        // v1.2.24 eBay の分類ごとの境目
        var catId = ""
        /** v1.2.31 販売中：New Listing の印の無い物を境目より古いとみなすか（初回・前回から24時間以内） */
        var newOnlyOld = true
        var edgeText = ""
        /** v1.2.32 測る：New Listing の印のある物（日本から）の数と、分類の打ち切り時刻 */
        var newSeen = 0
        var catDeadline = 0L
        /** v1.2.33 測る：読み取れた商品（日本から・重複なし）、検索結果の全体の件数（画面の「◯件」）、1分類の上限 */
        var readN = 0
        var totalText = ""
        /** v1.2.34 出品からの時間が読めた商品・読めなかった商品の数 */
        var ageSeen = 0
        var noAge = 0
        var catLimit = 0
        /** 売れた物：この日より前に売れた物まで来たら止める（yyyy-MM-dd） */
        var soldEdge = ""
        /** 販売中：前回集めた商品ID（ここまで来たら止める）。初回（空）は「New Listing」の物だけ */
        var activeKnown: Set<String> = emptySet()
        var firstRun = true
        val activeNew = ArrayList<String>()
        var soldOldest = ""
        var soldN = 0
        var activeN = 0
        var outside = 0
        // v1.2.27 ログイン画面が出た回（販売中／売り切れ）
        var loginStage: Stage? = null
        // v1.2.26 確かめ用（最初の分類で、記録に所在地＝日本・売れた日・商品IDが入っているか）
        var soldWithDate = 0
        var noId = 0
        var noLoc = 0
        var foreign = 0
        /** 今開いている検索の URL（ハードオフの2回目で変わる。次のページの URL を作る元） */
        var curUrl: String? = url
        val seen = HashSet<String>()
        val excludedKeys = HashSet<String>()
        val notes = HashSet<String>()
    }

    @Volatile private var ctx: Ctx? = null
    /** 販売中を集め終わり、売り切れへの切り替え（手で）を待っている */
    @Volatile var waitingSold = false
        private set

    private const val SWITCH_WAIT_MS = 4000L

    fun start(svc: ScrollService) {
        if (running || CaptureState.isActive) return
        val c0 = ctx
        if (waitingSold && c0 != null) { resumeSold(svc, c0); return }
        running = true
        stopReq = false
        val url = FleaTarget.url(svc)
        val site = Site.of(url, svc.frontPackage())
        val closed = url?.contains("closedsearch") == true
        val word = FleaTarget.keywords(svc).joinToString(" ")
        val stage = if (site == Site.MERCARI || site == Site.RAKUMA || site == Site.YFLEA) Stage.ON_SALE else Stage.ONE
        // 収集中は「戻る」「収集開始」を出さない（撮影と同じく、終わったらこのアプリへ戻る）
        FleaTarget.endViewing(svc)
        CollectState.begin(site.label, word)
        exTotal.clear()
        val c = Ctx(site, closed, word, url)
        ctx = c
        // v1.2.1 ログの先頭は前に出ているアプリ（Chrome で開けているか一目で分かるように）
        val front = svc.frontPackage()
        CollectState.log("アプリ ${front ?: "不明"} ${svc.appLabel(front)}")
        CollectState.log("開始 ${site.label} $word${if (closed) " 落札相場" else ""}")
        url?.let { CollectState.log("URL $it") }
        svc.showCollectOverlay { stopReq = true }
        svc.keepScreenOn(true)
        CollectState.log("収集中は画面を消さない")
        Thread({ session(svc, c, stage) }, "collector").start()
    }

    /** 手で売り切れに切り替えた後の「収集開始」 */
    private fun resumeSold(svc: ScrollService, c: Ctx) {
        waitingSold = false
        running = true
        stopReq = false
        svc.removeWaitOverlay()
        val front = svc.frontPackage()
        CollectState.log("切り替え 手で売り切れに切り替えた")
        CollectState.log("アプリ ${front ?: "不明"} ${svc.appLabel(front)}")
        svc.showCollectOverlay { stopReq = true }
        svc.keepScreenOn(true)
        Thread({ session(svc, c, Stage.SOLD) }, "collector").start()
    }

    /** 手での切り替えを待たずに終える（販売中だけ） */
    private fun finishWithoutSold(svc: ScrollService) {
        if (!waitingSold) return
        waitingSold = false
        svc.removeWaitOverlay()
        Thread({
            CollectState.log("切り替え 売り切れを集めずに終えた")
            finishUp(svc, "販売中だけで終えた（売り切れは集めていない）")
            svc.bringAppToFront()
        }, "collector-end").start()
    }

    /**
     * [first] から集める。販売中が終わったら売り切れに切り替えて続ける：
     * ヤフーフリマ＝?status=sold の URL を Chrome で開く。メルカリ・ラクマ＝アプリの「絞り込み」→「売り切れ」→適用を自動で押す。
     * 押せなければ浮動の案内を出して待つ（黙って販売中だけで終わらない）
     */
    private fun session(svc: ScrollService, c: Ctx, first: Stage) {
        var reason = ""
        var waiting = false
        try {
            if (c.site.shop) { reason = runShopSite(svc, c); return }
            reason = runPhase(svc, c, first)
            if (first == Stage.ON_SALE && !reason.startsWith("エラー") && !reason.startsWith("確認画面")) {
                stopReq = false
                CollectState.log("切り替え 売り切れへ")
                // v1.2.21 メルカリ Web は売り切れの URL（status=sold_out,trading）を開く。ラクマ Web は絞り込みで売り切れを選ぶ
                val ok = if (c.site == Site.YFLEA || c.site == Site.MERCARI) openSoldUrl(svc, c) else autoSwitchSold(svc, c)
                if (ok) reason = runPhase(svc, c, Stage.SOLD)
                else {
                    waiting = true
                    waitingSold = true
                    CollectState.log("切り替え待ち 売り切れに切り替えて収集開始を押す")
                    svc.removeOverlay()
                    svc.keepScreenOn(false)
                    svc.showWaitOverlay(
                        "売り切れに切り替えてから、\n収集開始を押してください",
                        { start(svc) },
                        { finishWithoutSold(svc) }
                    )
                }
            }
        } catch (t: Throwable) {
            val text = try { App.fullText(t, "収集中にエラーが起きました") } catch (_: Throwable) { t.toString() }
            reason = "エラー: ${t.javaClass.simpleName}: ${t.message ?: ""}"
            try { CollectState.errorText = text; CollectState.log("エラー\n$text") } catch (_: Throwable) {}
        } finally {
            running = false
            if (!waiting) {
                // v1.2.31 止めた時・終わった時は画面を消さない設定を元に戻す
                try { svc.keepScreenOn(false); CollectState.log("画面を消さない設定を元に戻した") } catch (_: Throwable) {}
                // ここで何が起きても、結果画面とログを出してこのアプリへ戻る（v1.2.2）
                finishUp(svc, reasonLabel(reason))
                try { svc.removeOverlay() } catch (_: Throwable) {}
                svc.bringAppToFront()
            }
        }
    }

    /** ヤフーフリマ：売れた商品だけの検索（?status=sold）を Chrome で開く */
    private fun openSoldUrl(svc: ScrollService, c: Ctx): Boolean {
        val u = FleaTarget.soldUrl(c.url ?: return false) ?: return false
        return try {
            val i = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u))
                .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, svc.packageName)
            if (FleaTarget.hasChrome(svc)) i.setPackage(FleaTarget.CHROME)
            svc.startActivity(i)
            CollectState.log("URL $u")
            sleepUnlessStopped(SWITCH_WAIT_MS)
            val front = svc.frontPackage()
            CollectState.log("アプリ ${front ?: "不明"} ${svc.appLabel(front)}")
            true
        } catch (t: Throwable) {
            CollectState.log("切り替え 売り切れの URL を開けず ${t.javaClass.simpleName}: ${t.message ?: ""}")
            false
        }
    }

    // v1.2.12 切り替えで押す物の候補（表示文字・説明文・中の文字・id のどれかに含まれる）
    private val FILTER_RX = Regex("絞り込|絞込|しぼりこ|フィルタ|条件を(指定|変更|設定)|詳細検索|検索条件|filter|refine|narrow|condition|search_?option|detail_?search", RegexOption.IGNORE_CASE)
    private val STATUS_RX = Regex("販売状況|販売状態|販売ステータス|商品の状況|在庫|ステータス|sales?_?status|item_?status|selling", RegexOption.IGNORE_CASE)
    private val SOLD_OPT_RX = Regex("売り切れ|売切|SOLD\\s?OUT|SOLD|sold|販売済|売れた|取引(済|中・売り切れ)|終了した", RegexOption.IGNORE_CASE)
    private val APPLY_RX = Regex("^(検索する|この条件で検索(する)?|この条件で(探す|表示)|適用(する)?|完了|決定|OK|結果を(見る|表示)|表示する|絞り込む|検索|.*件を(表示|見る)(する)?|.*件の商品を見る|apply|done|search)$", RegexOption.IGNORE_CASE)
    /** 押さない物（商品カード以外で紛らわしい物） */
    private val NOT_BUTTON = Regex("売り切れ(商品)?を(含|除)|お気に入り|いいね|保存|閉じる|キャンセル|クリア|リセット|戻る", RegexOption.IGNORE_CASE)

    /** 商品カード（値段の入った押せる部品）か */
    private val PRICE_IN = Regex("[¥￥]\\s?[0-9]|[0-9][0-9,]*\\s?円|[0-9]{1,3}(,[0-9]{3})+")

    /** 押せる部品から候補を選ぶ。商品カード（値段入り）は除く。画面の上の物・見えている物を先に */
    private fun pickClk(list: List<ScrollService.Clk>, rx: Regex, exact: Boolean = false): ScrollService.Clk? =
        list.filter { c ->
            !PRICE_IN.containsMatchIn(c.text) && !PRICE_IN.containsMatchIn(c.desc) &&
                !NOT_BUTTON.containsMatchIn(c.text + " " + c.desc) &&
                (if (exact) rx.matches(CollectParser.clean(c.text)) || rx.matches(CollectParser.clean(c.desc))
                else rx.containsMatchIn(CollectParser.clean(c.all))) &&
                c.right > c.left && c.bottom > c.top
        }.sortedWith(compareByDescending<ScrollService.Clk> { it.visible }.thenBy { it.top }).firstOrNull()

    /** 見つからなかった時に、画面の上の方（高さの35%まで）の押せる部品を全部ログに出す */
    private fun logTopClickables(svc: ScrollService, list: List<ScrollService.Clk>, title: String) {
        val (_, h) = svc.screenSize()
        val top = list.filter { it.top < h * 0.35 && it.visible }.take(40)
        CollectState.log("$title 画面の上の押せる部品 ${top.size}個")
        top.forEach { CollectState.log("押せる部品 ${it.describe()}") }
    }

    /** 画面の一番上へ戻る（絞り込みは上の帯にあることが多い。下までスクロールした後は隠れている） */
    private fun scrollToTop(svc: ScrollService) {
        repeat(4) {
            if (stopReq) return
            svc.swipe(rf(0.30f, 0.50f), rf(0.22f, 0.32f), rf(0.80f, 0.90f), rl(180, 300), false, rf(-0.03f, 0.03f), rf(-0.04f, 0.04f))
            sleepUnlessStopped(rl(500, 900))
        }
        sleepUnlessStopped(rl(800, 1500))
    }

    /**
     * メルカリ・ラクマのアプリ：「絞り込み」→（販売状況）→「売り切れ」→適用 を自動で押す。売り切れの画面になったら true。
     * v1.2.12：文字が「絞り込み」でなくても、説明文・中の文字・id から探す。見つからなければ一番上へ戻って探し直し、
     * それでも無ければ画面の上の押せる部品を全部ログに出す
     */
    private fun autoSwitchSold(svc: ScrollService, c: Ctx): Boolean {
        CollectState.log("切り替え 自動で絞り込みを試す")
        // 1. 絞り込み
        var list = svc.clickables()
        var filter = pickClk(list, FILTER_RX)
        if (filter == null) {
            CollectState.log("切り替え 絞り込みが見えないので一番上へ戻る")
            scrollToTop(svc)
            list = svc.clickables()
            filter = pickClk(list, FILTER_RX)
        }
        if (filter == null) {
            CollectState.log("切り替え「絞り込み」が見つからず")
            logTopClickables(svc, list, "切り替え")
            return false
        }
        if (!clickLog(svc, filter, "絞り込み")) return false
        sleepUnlessStopped(rl(1500, 2500))

        // 2. 売り切れ（無ければ販売状況を開いてから）
        list = svc.clickables()
        var sold = pickClk(list, SOLD_OPT_RX)
        if (sold == null) {
            val status = pickClk(list, STATUS_RX)
            if (status != null) {
                if (!clickLog(svc, status, "販売状況")) return false
                sleepUnlessStopped(rl(1200, 2000))
                list = svc.clickables()
                sold = pickClk(list, SOLD_OPT_RX)
            }
        }
        if (sold == null) {
            // 絞り込みの画面の中で下にある事もあるので、少し下へ送って探す
            repeat(3) {
                if (sold != null || stopReq) return@repeat
                svc.swipe(rf(0.30f, 0.50f), rf(0.70f, 0.80f), rf(0.35f, 0.45f), rl(400, 700), true)
                sleepUnlessStopped(rl(700, 1200))
                list = svc.clickables()
                sold = pickClk(list, SOLD_OPT_RX)
                if (sold == null) pickClk(list, STATUS_RX)?.let { st -> clickLog(svc, st, "販売状況"); sleepUnlessStopped(rl(1000, 1600)); list = svc.clickables(); sold = pickClk(list, SOLD_OPT_RX) }
            }
        }
        val soldBtn = sold
        if (soldBtn == null) {
            CollectState.log("切り替え「売り切れ」が見つからず")
            logClickables(list, "切り替え 絞り込みの画面")
            return false
        }
        if (!clickLog(svc, soldBtn, "売り切れ")) return false
        sleepUnlessStopped(rl(1000, 1800))

        // 3. 適用（無い画面もある＝押した時点で切り替わる）
        list = svc.clickables()
        val apply = pickClk(list, APPLY_RX, exact = true)
        if (apply != null) {
            clickLog(svc, apply, "適用")
        } else CollectState.log("切り替え「適用」なし")
        sleepUnlessStopped(rl(3000, 4500))

        // 売り切れの画面になったか確かめる（売り切れ表示が商品の半分以上）
        val rr = svc.readNodes(READ_MAX_NODES)
        val pr = CollectParser.parse(rr.nodes, c.site, c.closed)
        val okScreen = pr.items.isNotEmpty() && pr.soldShown * 2 >= pr.items.size
        CollectState.log("切り替え 確かめ 取出${pr.items.size} 売り切れ表示${pr.soldShown} ${if (okScreen) "売り切れの画面" else "売り切れの画面ではない"}")
        if (!okScreen) pr.samples.take(3).forEach { CollectState.log("切り替え後のカード例 ${it.take(160)}") }
        return okScreen
    }

    private fun clickLog(svc: ScrollService, c: ScrollService.Clk, what: String): Boolean {
        val ok = svc.clickClk(c)
        CollectState.log("切り替え $what を押した ${c.describe()} ${svc.lastTapDesc}${if (ok) "" else " (押せず)"}")
        return ok
    }

    private fun logClickables(list: List<ScrollService.Clk>, title: String) {
        val v = list.filter { it.visible }.take(40)
        CollectState.log("$title 押せる部品 ${v.size}個")
        v.forEach { CollectState.log("押せる部品 ${it.describe()}") }
    }

    fun stop() { stopReq = true }

    /** 画面が動いたかを見る目印：見えている文字とその縦位置 */
    private fun sig(rr: ScrollService.ReadResult): Int =
        rr.nodes.filter { it.visible }.joinToString("\u0001") { it.text + "@" + it.top }.hashCode()

    // ---------- v1.2.36 eBay：画面に見えている物だけで集める（Chrome は画面の外の商品も裏の文字に出すため） ----------
    @Volatile private var screenH = 0
    private val ITM_ID = Regex("/itm/(?:[^/?#]+/)?([0-9]{9,14})")
    /** 画面の中に見えている部品だけ */
    private fun onScreen(rr: ScrollService.ReadResult): ScrollService.ReadResult {
        val h = if (screenH > 0) screenH else Int.MAX_VALUE
        return ScrollService.ReadResult(rr.windows, rr.nodes.filter { it.visible && it.bottom > 0 && it.top < h && it.bottom > it.top }, rr.hitMax)
    }
    /** 画面に見えている商品ページへのリンク（商品ID → 一番上の縦位置） */
    private fun itmTops(rr: ScrollService.ReadResult): Map<String, Int> {
        val m = HashMap<String, Int>()
        onScreen(rr).nodes.forEach { n -> ITM_ID.find(n.url)?.groupValues?.get(1)?.let { id -> m[id] = minOf(m[id] ?: Int.MAX_VALUE, n.top) } }
        return m
    }
    /** 画面が実際に動いたか：同じ商品の縦位置が動いた、または見えている商品が入れ替わった。動いた量（ピクセル）を返す。動いていなければ 0 */
    private fun screenShift(a: Map<String, Int>, b: Map<String, Int>): Int {
        val common = a.keys intersect b.keys
        if (common.isNotEmpty()) {
            val d = common.map { kotlin.math.abs(a[it]!! - b[it]!!) }.sorted()[common.size / 2]
            return if (d >= 8) d else 0
        }
        return if (a.isNotEmpty() && b.isNotEmpty()) 1 else 0
    }

    private fun visibleCount(rr: ScrollService.ReadResult) = rr.nodes.count { it.visible }

    /**
     * スクロールのやり方（v1.2.3。効いた物を次から先に使う）。
     * スワイプは左寄り（浮動ボタンは右端）、縦は高さの8割→3割を600ミリ秒が基本。動かなければ位置・距離・速さを変える
     */
    private val MOVES = listOf(
        "スワイプ",
        "次へスクロール 1番大きい部品",
        "スワイプ 長め",
        "次へスクロール 2番目の部品",
        "スワイプ 短め",
        "次へスクロール 3番目の部品",
        "はじく",
    )

    private fun doMove(svc: ScrollService, i: Int): Boolean = when (i) {
        // v1.2.11 スワイプは全部ランダム（開始位置・距離・速さ・指のずれ・曲がり・最後の止め時間）。同じ動きは繰り返さない
        0 -> humanSwipe(svc, 0.72f, 0.86f, 0.22f, 0.40f, 450, 950, true)
        1 -> svc.scrollForwardAt(0)
        2 -> humanSwipe(svc, 0.80f, 0.90f, 0.15f, 0.28f, 700, 1200, true)
        3 -> svc.scrollForwardAt(1)
        4 -> humanSwipe(svc, 0.62f, 0.74f, 0.30f, 0.42f, 300, 550, true)
        5 -> svc.scrollForwardAt(2)
        else -> humanSwipe(svc, 0.74f, 0.86f, 0.15f, 0.28f, 150, 280, false)
    }

    private var lastSwipe = FloatArray(4)
    private var lastSwipeDesc = ""

    /** ランダムなスワイプ。前回と似過ぎていたら引き直す（同じ動きをしない） */
    private fun humanSwipe(svc: ScrollService, y0a: Float, y0b: Float, y1a: Float, y1b: Float, msA: Long, msB: Long, hold: Boolean): Boolean {
        var x: Float; var y0: Float; var y1: Float; var ms: Long
        var tries = 0
        do {
            x = rf(0.18f, 0.62f); y0 = rf(y0a, y0b); y1 = rf(y1a, y1b); ms = rl(msA, msB)
            tries++
        } while (tries < 10 && kotlin.math.abs(x - lastSwipe[0]) < 0.02f && kotlin.math.abs(y0 - lastSwipe[1]) < 0.02f && kotlin.math.abs(y1 - lastSwipe[2]) < 0.02f)
        lastSwipe = floatArrayOf(x, y0, y1, ms.toFloat())
        lastSwipeDesc = "下 ${((y0 - y1) * 100).toInt()}% ${ms}ms 横${(x * 100).toInt()}%"
        return svc.swipe(x, y0, y1, ms, hold, rf(-0.04f, 0.04f), rf(-0.05f, 0.05f))
    }

    /** まだ取っていない商品の数（スクロールで新しい商品が出たかを見る） */
    private fun unseen(rr: ScrollService.ReadResult, site: Site, closed: Boolean, seen: Set<String>): Int =
        CollectParser.parse((if (site == Site.EBAY) onScreen(rr) else rr).nodes, site, closed).items.map { it.key }.distinct().count { it !in seen }

    // ---------- v1.2.17 お店のサイト ----------
    /** 最初の画面の裏の文字（1行1つ：種類・押せるか・カード番号・文字）。読み取りの形を確かめる用。端末の中のログだけ */
    private fun logFirstScreen(site: Site, rr: ScrollService.ReadResult) {
        val list = rr.nodes.filter { it.kind != "ヒント" && it.text.isNotBlank() }
        CollectState.log("${site.label} 最初の画面の裏の文字 ${list.size}個${if (list.size > 400) "（先頭400個）" else ""}")
        list.take(400).forEachIndexed { i, n ->
            CollectState.log("裏 ${i + 1} ${n.kind} ${n.press}${if (n.card != 0) " c" + n.card else ""}${if (n.visible) "" else " 見えない"} ${CollectParser.clean(n.text).take(120)}${if (n.url.isNotEmpty()) " → " + n.url.take(100) else ""}")
        }
    }

    /** お店のサイト1つ分を集める。ハードオフは 販売中（exso=1）→ 販売終了も出る検索 の2回。ソフマップは先に「中古商品」タブを押す */
    private fun runShopSite(svc: ScrollService, c: Ctx): String {
        CollectState.siteStarted(c.site.label)
        if (c.site == Site.SOFMAP) pickUsedTab(svc)
        if (stopReq) return "止める"
        if (c.site == Site.EBAY) return runEbay(svc, c)
        if (c.site != Site.HARDOFF) return runPhase(svc, c, Stage.SHOP)
        val r = runPhase(svc, c, Stage.ON_SALE)
        if (r.startsWith("エラー") || r.startsWith("確認画面") || r == "止める" || r == "裏文字に商品名なし") return r
        val u = ShopSites.hardoffSoldUrl(c.curUrl) ?: return r
        stopReq = false
        CollectState.log("切り替え 売り切れへ（販売終了も出る検索）")
        sleepUnlessStopped(rl(4_000, 12_000))
        if (stopReq) return "止める"
        if (!openInChrome(svc, u)) return r
        c.curUrl = u
        sleepUnlessStopped(SWITCH_WAIT_MS + rl(0, 2000))
        return runPhase(svc, c, Stage.SOLD_MARKED)
    }

    /**
     * v1.2.19 eBay：売れた物（Sold listings・日本から）→ 販売中（同じ検索の Sold を外した物）の2回。混ぜない。
     * 売れた物で「裏文字に商品名なし」なら販売中も集めない
     */
    /**
     * v1.2.23 eBay は他のサイトと違う集め方（漆原さん指定）：検索ワードを使わず、日本から出品された物を
     * 一番上の分類（_sacat）ごとに広く集める。分類の順番は毎回ばらばら。分類ごとに 売れた物（新しい順）→ 販売中（新しい順）。
     * 売れた物は前回分に着いたら止め、1つの分類で進むのは数ページまで。分類の間は数十秒あける。
     * 「裏文字に商品名なし」の分類は飛ばす。エラー・確認画面・日本に絞れない時は全体を止める
     */
    private fun runEbay(svc: ScrollService, c: Ctx): String {
        ebayKnown = loadEbayKnown(svc)
        ebayScreenLogged = false
        CollectState.log("eBay 測る版：代表の分類だけで、直近24時間の新着の件数と、集めるのにかかる時間を測る")
        CollectState.log("eBay 販売中の新着だけ集める（新しく出た順。「○分前に出品」「○時間前に出品」で24時間以内か判定。「○日前に出品」など24時間より古い物が${KNOWN_STOP}件続けて出たら、その分類は終わり）。売れた物は開かない")
        CollectState.log("eBay ログインはしない（メールアドレス・パスワードは入れない・覚えない・自動ログインもしない）。ログイン画面が出たら止める")
        // v1.2.32 代表の分類（下の分類。順番に回る）
        val subs = MEASURE_CATS.mapNotNull { id -> ShopSites.EBAY_SUBS.firstOrNull { it.first == id } }
        CollectState.log("eBay 検索ワードなし・日本から出品・検索結果ページ（ebay.com/sch/）だけ・代表の下の分類 ${subs.size}個を順番に（${subs.joinToString("、") { "${it.third} > ${it.second}" }}）")
        CollectState.log("eBay 1つの分類は${MEASURE_LIMIT}件で打ち切る（打ち切った時はログに出す）")
        ebayForm = 0
        val results = ArrayList<String>()
        var totalMs = 0L
        var totalNew = 0
        var measured = 0
        try {
            for ((n, cat) in subs.withIndex()) {
                if (stopReq) return "止める"
                if (n > 0) {
                    val w = rl(25_000, 90_000)
                    CollectState.log("次の分類まで${w / 1000}秒")
                    sleepUnlessStopped(w)
                    if (stopReq) return "止める"
                }
                c.cat = "${cat.third} > ${cat.second}"
                prepareEbayCat(svc, c, cat.first)
                CollectState.log("分類 ${n + 1}/${subs.size} ${c.cat}（番号 ${cat.first}。直近24時間の新着まで）")
                val t0 = System.currentTimeMillis()
                c.catLimit = MEASURE_LIMIT
                val ra = ebayOpenPhase(svc, c, cat.first, Stage.ON_SALE, "")
                c.catLimit = 0
                val ms = System.currentTimeMillis() - t0
                val line = "${c.cat}\t全体${c.totalText.ifEmpty { "不明" }}\t読めた${c.readN}件\t新着を集めた${c.activeN}件\t${fmtMin(ms)}\t${ebayEndLabel(ra)}"
                CollectState.log("測った ${c.cat} 全体の件数 ${c.totalText.ifEmpty { "不明（画面に件数の表示なし）" }}")
                CollectState.log("測った ${c.cat} 読めた商品 ${c.readN}件（うち24時間より古い物 ${c.outside}件・日本以外 ${c.foreign}件）")
                CollectState.log("測った ${c.cat} 集めた件数（新着） ${c.activeN}件")
                CollectState.log("測った ${c.cat} 古くて集めなかった件数（24時間より古い物） ${c.outside}件・出品からの時間が読めず集めなかった件数 ${c.noAge}件")
                CollectState.log("測った ${c.cat} かかった時間 ${fmtMin(ms)}")
                CollectState.log("測った ${c.cat} 終わった理由 ${ebayEndLabel(ra)}")
                results += line
                if (ra.startsWith("前回分") || ra.startsWith("最後") || ra == "件数上限") { totalMs += ms; totalNew += c.activeN; measured++ }
                if (ebayFatal(ra)) return ra
                if (ra == "ログイン画面") {
                    CollectState.log("eBay ログイン画面が出たので止めた（ログインはしない・開き直さない）")
                    return "ログイン画面"
                }
                if (n == 0) {
                    val ng = ArrayList<String>()
                    if (ra == "分類ページ" || ra == "URL確認できず" || ra == "最上位カテゴリ") ng += "検索結果ページで集められない（${reasonLabel(ra)}）"
                    if (ra == "日本に絞れず") ng += "日本に絞れているか確かめられない"
                    if (ra == "裏文字に商品名なし") ng += "画面に商品が無い"
                    if (c.noId > 0) ng += "商品IDなしが${c.noId}件"
                    CollectState.log("確かめ ${c.cat} 最終のアドレス ${lastEbayUrl.ifEmpty { "(読めず)" }} → ${if (ng.isEmpty()) "合格。残りの分類を測る" else "不合格（" + ng.joinToString("・") + "）"}")
                    if (ng.isNotEmpty()) return "確かめ不合格: " + ng.joinToString("・")
                }
                stopReq = false
            }
            return "最後(全分類)"
        } finally {
            CollectState.log("測った結果まとめ（分類・全体の件数・読めた件数・新着を集めた件数・かかった時間・終わった理由）")
            results.forEach { CollectState.log("まとめ $it") }
            if (measured > 0) {
                val avg = totalMs / measured
                CollectState.log("まとめ 測れた${measured}分類の平均 新着を集めた${totalNew / measured}件・${fmtMin(avg)}（分類の間の待ち時間は含まない。${MEASURE_LIMIT}件で打ち切った分類は本当はもっと多い）")
                CollectState.log("まとめ 参考：434分類をこの平均で回ると ${fmtMin(avg * 434 + 57_500L * 433)}（分類の間の待ち 平均約1分を含む）")
            }
        }
    }

    /** v1.2.32 測る代表の下の分類（Collectibles > Advertising は確かめ済みなので最初） */
    private val MEASURE_CATS = listOf("34", "2536", "246", "139973", "69323", "260324")
    private const val MEASURE_LIMIT = 100
    /** v1.2.37 eBay の分類が終わった理由（100件／古い物が続いた／新しい商品が出ない 等） */
    private fun ebayEndLabel(r: String): String = when {
        r == "件数上限" -> "100件で打ち切り"
        r.startsWith("前回分") -> "24時間より古い物が${KNOWN_STOP}件続いた"
        r.startsWith("最後(新規なし") -> "スクロールしても新しい商品が出ない状態が続いた"
        r == "スクロール不可" -> "画面が動かない"
        else -> reasonLabel(r)
    }
    private fun fmtMin(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "${s / 3600}時間${s % 3600 / 60}分${s % 60}秒" else "${s / 60}分${s % 60}秒" }

    /** v1.2.30 下の分類をどこまで回ったか（files/ebay/next.txt。次はこの番号から） */
    private fun nextFile(c: Context) = File(File(c.filesDir, "ebay").apply { mkdirs() }, "next.txt")
    private fun loadEbayNext(c: Context): Int = try { nextFile(c).readText().trim().toInt() } catch (_: Throwable) { 1 }
    private fun saveEbayNext(c: Context, i: Int) { try { nextFile(c).writeText(i.toString()) } catch (_: Throwable) {} }
    /** v1.2.30 最後に開いた検索の最終のアドレス（アドレス欄） */
    @Volatile private var lastEbayUrl = ""

    /** v1.2.29 eBay を止める理由（ここで eBay 全体を止める物） */
    private fun ebayFatal(r: String) = r == "止める" || r.startsWith("エラー") || r.startsWith("確認画面") || r == "通信なし" || r == "窓を閉じられず"

    /** v1.2.29 うまく開けた検索結果の形（次の分類はこの形から試す） */
    @Volatile private var ebayForm = 0
    /** v1.2.29 メルコレのボタンで最初に開いた URL（同じ URL をすぐ開き直さない） */
    @Volatile var preOpenedUrl: String? = null

    /**
     * v1.2.29 eBay の1つの分類の販売中か売れた物：検索結果ページ（/sch/）の形を順に試す。
     * 分類ページ（/b/）へ飛ばされたら次の形（成功扱いにしない）。ログイン画面・通信なしはその場で止める（開き直さない）
     */
    private fun ebayOpenPhase(svc: ScrollService, c: Ctx, cat: String, stage: Stage, word: String): String {
        var last = ""
        val n = ShopSites.EBAY_FORMS
        for (k in 0 until n) {
            val form = (ebayForm + k) % n
            val sold = ShopSites.ebaySoldUrl(word, if (cat.startsWith("word:")) "0" else cat, form)
            val u = if (stage == Stage.SOLD) sold else ShopSites.ebayActiveUrl(sold) ?: sold
            if (k > 0) { sleepUnlessStopped(rl(8_000, 20_000)); if (stopReq) return "止める" }
            if (u == preOpenedUrl) {
                preOpenedUrl = null
                CollectState.log("URL $u（メルコレのボタンで開いた画面のまま）")
            } else {
                preOpenedUrl = null
                if (!openInChrome(svc, u)) return "エラー: URL を開けず"
                sleepUnlessStopped(SWITCH_WAIT_MS + rl(500, 3500))
            }
            if (stopReq) return "止める"
            c.curUrl = u
            c.loginStage = null
            last = runPhase(svc, c, stage)
            lastEbayUrl = svc.chromeUrl()
            CollectState.log("分類 ${c.cat} ${stage.label} 最終のアドレス ${lastEbayUrl.ifEmpty { "(読めず)" }}")
            if (last != "分類ページ") { if (last != "URL確認できず") ebayForm = form; break }
            CollectState.log("分類 ${c.cat} ${stage.label} 分類ページへ飛ばされた（形${form + 1}/$n）${if (k + 1 < n) "。別の形の検索結果ページを開く" else "。どの形も分類ページになった"}")
        }
        return last
    }

    @Volatile private var ebayScreenLogged = false

    // v1.2.24 分類ごとの境目（files/ebay/cats.json：{分類番号: {soldEdge, oldest, lastRun}}、files/ebay/active_分類番号.txt）
    private fun catsFile(c: Context) = File(File(c.filesDir, "ebay").apply { mkdirs() }, "cats.json")
    private fun activeFile(c: Context, id: String) = File(File(c.filesDir, "ebay").apply { mkdirs() }, "active_" + id.replace(Regex("[^A-Za-z0-9]"), "_").take(40) + ".txt")
    private fun loadCats(c: Context): org.json.JSONObject = try { org.json.JSONObject(catsFile(c).readText()) } catch (_: Throwable) { org.json.JSONObject() }

    private fun prepareEbayCat(svc: ScrollService, c: Ctx, id: String) {
        val st = loadCats(svc).optJSONObject(id)
        c.catId = id
        c.maxPages = MAX_PAGES
        // v1.2.31 販売中の境目＝前回この分類を最後まで集めた時の開始日時。初めては直近24時間
        val edge = st?.optLong("activeEdge", 0L) ?: 0L
        c.activeKnown = try { activeFile(svc, id).takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }?.toHashSet() } catch (_: Throwable) { null } ?: emptySet()
        c.firstRun = edge <= 0L
        val gap = CollectState.startedAt - edge
        // v1.2.35 新着は「○分前に出品」「○時間前に出品」で24時間以内か判定する
        c.newOnlyOld = c.firstRun || gap <= 24 * 3600_000L
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN)
        c.edgeText = if (c.firstRun) "初回：直近24時間に出た物（「○分前に出品」「○時間前に出品」）"
            else "前回の境目 ${f.format(Date(edge))}（前回集めた商品が出たら終わり）"
        c.activeNew.clear(); c.soldOldest = ""; c.soldN = 0; c.activeN = 0; c.outside = 0
        c.soldWithDate = 0; c.noId = 0; c.noLoc = 0; c.foreign = 0; c.newSeen = 0; c.readN = 0; c.totalText = ""; c.ageSeen = 0; c.noAge = 0
    }

    /** 分類の終わり：集めた件数と終わった理由をログに1行ずつ。最後（境目）まで来た時だけ境目を進める */
    private fun finishEbayCat(svc: ScrollService, c: Ctx, ra: String) {
        val name = c.cat.ifEmpty { c.catId }
        CollectState.log("分類 $name 販売中 ${c.activeN}件 終わった理由 ${reasonLabel(ra)}")
        if (c.outside > 0) CollectState.log("分類 $name 境目より古く集めなかった物 ${c.outside}件")
        val ok = ra.startsWith("最後") || ra.startsWith("前回分")
        if (!ok) { CollectState.log("分類 $name 境目は進めない（途中で止まったため。次回も前回の境目まで集める）"); return }
        try {
            val all = loadCats(svc)
            val o = all.optJSONObject(c.catId) ?: org.json.JSONObject()
            o.put("activeEdge", CollectState.startedAt)
                .put("lastRun", CollectState.startedAt)
                .put("lastRunText", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN).format(Date(CollectState.startedAt)))
            all.put(c.catId, o)
            catsFile(svc).writeText(all.toString())
            val keep = (c.activeNew + c.activeKnown).distinct().take(5000)
            activeFile(svc, c.catId).writeText(keep.joinToString("\n") + "\n")
        } catch (t: Throwable) {
            CollectState.log("分類 境目の保存エラー ${t.javaClass.simpleName}: ${t.message ?: ""}")
        }
    }

    // v1.2.20 eBay の売れた物の商品ID（前の収集の分。アプリの中の files/ebay/sold_ids.txt。消さない）
    @Volatile private var ebayKnown: Set<String> = emptySet()
    private const val KNOWN_STOP = 8
    private val JAPAN = Regex("Japan|日本", RegexOption.IGNORE_CASE)
    private val JP_FILTER = Regex("Located in:? ?Japan|Item [Ll]ocation:? ?Japan|Japan only|所在地[:：]? ?日本|日本(から|のみ|国内)", RegexOption.IGNORE_CASE)
    private val countedForeign = HashSet<String>()

    private fun ebayFile(c: Context) = File(File(c.filesDir, "ebay").apply { mkdirs() }, "sold_ids.txt")

    private fun loadEbayKnown(c: Context): Set<String> = try {
        countedForeign.clear()
        ebayFile(c).takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }?.toHashSet() ?: HashSet()
    } catch (_: Throwable) { HashSet() }

    private fun ebayRemember(c: Context, key: String) {
        try { ebayFile(c).appendText(key.replace('\n', ' ') + "\n") } catch (_: Throwable) {}
    }

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** ソフマップ：「中古商品」タブを押して中古だけにする */
    private fun pickUsedTab(svc: ScrollService) {
        sleepUnlessStopped(rl(1500, 3500))
        val list = svc.clickables()
        val cand = list.filter { k ->
            val a = CollectParser.clean(k.all)
            k.visible && "中古" in a && a.length <= 20 && !PRICE_IN.containsMatchIn(a) && k.right > k.left && k.bottom > k.top
        }.sortedBy { it.top }
        val k = cand.firstOrNull { "中古商品" in CollectParser.clean(it.all) } ?: cand.firstOrNull()
        if (k == null) {
            CollectState.log("ソフマップ 中古商品タブなし（このまま集める）")
            logTopClickables(svc, list, "ソフマップ")
            return
        }
        clickLog(svc, k, "中古商品タブ")
        sleepUnlessStopped(rl(3000, 5500))
    }

    /** URL を Chrome で開く（同じタブを使い回す） */
    private fun openInChrome(svc: ScrollService, u: String): Boolean = try {
        val i = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u))
            .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, svc.packageName)
        if (FleaTarget.hasChrome(svc)) i.setPackage(FleaTarget.CHROME)
        svc.startActivity(i)
        CollectState.log("URL $u")
        true
    } catch (t: Throwable) {
        CollectState.log("URL を開けず $u ${t.javaClass.simpleName}: ${t.message ?: ""}")
        false
    }

    // ---------- v1.2.16 たまに商品を1つ開いて少し見て戻る ----------
    private var forwardSincePeek = 0
    private var needPeek = 0
    private var peekBefore: Set<String> = emptySet()
    @Volatile private var peekRestored = true
    private var lastPeekName = ""
    private var lastPeekWait = 0L
    /** 商品カードの中でも押さない物（念のため） */
    private val PEEK_NG = Regex("購入|カートに|いいね|コメント|お気に入り|フォロー|入札|オファー|値下げ|ログイン|" +
        "Watch|watchlist|Sign in|Register|Buy It Now|Add to cart|Make offer|Place bid|Save|Follow|Share|Seller|Feedback|Contact", RegexOption.IGNORE_CASE)

    // v1.2.27 ログイン画面（ログインはしない。出たら止める）
    private val LOGIN_TEXT = Regex("Email or username|Sign in to your account|Hello! Sign in|Stay signed in|Continue with (Google|Apple|Facebook)|Use a passkey|メールアドレスまたはユーザー名|サインインしたままにする")
    // v1.2.29 ネットにつながっていない画面（Chrome のエラー画面）。出たら止める
    private val OFFLINE_TEXT = Regex("インターネットに接続されていません|インターネット接続がありません|オフラインです|ネットワークに接続|このサイトにアクセスできません|" +
        "No internet|You.re offline|You are offline|This site can.t be reached|ERR_INTERNET_DISCONNECTED|ERR_NAME_NOT_RESOLVED|ERR_NETWORK_CHANGED|ERR_CONNECTION_[A-Z_]+|ERR_TIMED_OUT|ERR_ADDRESS_UNREACHABLE|DNS_PROBE_[A-Z_]+", RegexOption.IGNORE_CASE)
    /** v1.2.34 画面の裏の文字にある eBay 商品ページへのリンク（/itm/数字）の数（商品IDで重複なし） */
    private fun itmLinks(rr: ScrollService.ReadResult): Int =
        rr.nodes.mapNotNull { Regex("/itm/(?:[^/?#]+/)?([0-9]{9,14})").find(it.url)?.groupValues?.get(1) }.toSet().size

    private fun offlineShown(rr: ScrollService.ReadResult): String? =
        rr.nodes.firstOrNull { it.text.length <= 120 && OFFLINE_TEXT.containsMatchIn(it.text) }?.text?.trim()

    // v1.2.30 eBay の「お届け先は530-0041ですか？」等の確認の窓（郵便番号は入れない。閉じるだけ）
    private val SHIP_DLG = Regex("お届け先は|お届け先の(郵便番号|住所)|郵便番号を(入力|確認)|配送先は|Ship(ping)? to [0-9]{3}-?[0-9]{4}|Deliver(ing)? to [0-9]{3}-?[0-9]{4}|Is this your (ZIP|postal)|Update your (ZIP|location|delivery)", RegexOption.IGNORE_CASE)
    private val CLOSE_BTN = Regex("^(閉じる|×|✕|✖|X|Close|Close dialog|Dismiss|いいえ|No|No thanks|Not now|キャンセル|Cancel|後で|スキップ|Skip)$|閉じる|Close", RegexOption.IGNORE_CASE)
    private val NO_PRESS_IN_DLG = Regex("適用|更新|保存|確定|はい|Yes|Apply|Update|Save|Done|Confirm|Continue|続ける|郵便番号|ZIP|postal|Sign in|ログイン", RegexOption.IGNORE_CASE)
    private var shipDlgTries = 0

    /** 0＝窓なし、1＝閉じた、2＝閉じられない（止める） */
    private fun dismissShipDialog(svc: ScrollService, rr: ScrollService.ReadResult): Int {
        val t = rr.nodes.firstOrNull { it.text.length <= 120 && SHIP_DLG.containsMatchIn(CollectParser.clean(it.text)) }?.text?.trim() ?: run { shipDlgTries = 0; return 0 }
        CollectState.log("eBay お届け先の確認の窓が出た「$t」（郵便番号は入れない。閉じてから集める）")
        if (shipDlgTries >= 2) {
            CollectState.log("eBay お届け先の確認の窓を2回閉じても消えないので止めた")
            return 2
        }
        shipDlgTries++
        sleepUnlessStopped(rl(1200, 3000))
        val list = svc.clickables()
        val btn = list.filter { k ->
            val a = CollectParser.clean(k.all).trim()
            k.visible && k.right > k.left && k.bottom > k.top && a.length <= 30 && CLOSE_BTN.containsMatchIn(a) && !NO_PRESS_IN_DLG.containsMatchIn(a)
        }.sortedBy { it.top }.firstOrNull()
        if (btn == null) {
            CollectState.log("eBay お届け先の確認の窓の「閉じる」が見つからないので止めた")
            logClickables(list, "eBay 確認の窓")
            return 2
        }
        val ok = svc.clickClk(btn)
        CollectState.log("eBay お届け先の確認の窓を閉じた ${btn.describe()} ${svc.lastTapDesc}${if (ok) "" else " (押せず)"}")
        sleepUnlessStopped(rl(1500, 3500))
        return 1
    }

    // v1.2.30 一番上の分類のままでは eBay が出さない（「最上位カテゴリを見ることはできません」）
    private val TOP_CAT = Regex("最上位カテゴリ|top.level categor", RegexOption.IGNORE_CASE)
    private fun topCatShown(rr: ScrollService.ReadResult): String? =
        rr.nodes.firstOrNull { it.text.length <= 200 && TOP_CAT.containsMatchIn(it.text) }?.text?.trim()

    private fun loginShown(svc: ScrollService, rr: ScrollService.ReadResult): String? {
        val ub = svc.chromeUrl()
        if ("signin." in ub || "/signin" in ub || "/login" in ub) return ub
        return rr.nodes.firstOrNull { it.text.length <= 60 && LOGIN_TEXT.containsMatchIn(it.text) }?.let { "「${it.text.trim()}」 ${ub}" }
    }

    private fun peekCount(svc: ScrollService, c: Ctx): Int {
        val rr = svc.readNodes(READ_MAX_NODES)
        return CollectParser.parse(rr.nodes, c.site, c.closed).items.count { it.key in c.seen }
    }

    /**
     * 下へ何回か（毎回違う回数）進んだら、時々、画面の商品を1つ（毎回違う物）指で押して開き、
     * 数秒〜数十秒（毎回違う時間）見て、端末の「戻る」で検索結果へ帰る。
     * 商品ページの中は押さない（見る間に縦になぞってスクロールするだけ。指を大きく動かすので押した事にはならない）。
     * 戻り値：null＝開かなかった、""＝開いて戻った、それ以外＝止める理由
     */
    private fun maybePeek(svc: ScrollService, c: Ctx, pr: ParsedRead): String? {
        // v1.2.22 人が気になった物を見るぐらいの回数（下へ8〜25回進んだ頃に、半分くらいの確率で）
        if (needPeek == 0) needPeek = rl(8, 25).toInt()
        if (forwardSincePeek < needPeek) return null
        if (rnd.nextDouble() < 0.5) return null  // 回数が来ても開かない時もある
        forwardSincePeek = 0
        needPeek = rl(8, 25).toInt()
        peekBefore = pr.items.map { it.key }.toSet()
        val (w, h) = svc.screenSize()
        val names = pr.items.map { CollectParser.clean(it.name).take(8) }.filter { it.length >= 4 }.distinct()
        if (names.isEmpty()) return null
        val list = svc.clickables()
        val cards = list.filter { k ->
            val all = CollectParser.clean(k.all)
            // v1.2.17 お店のサイトは商品名だけのリンクも開く（値段がリンクの外にある）
            k.visible && k.right - k.left > w * (if (c.site.shop) 0.10 else 0.15) && k.bottom - k.top > h * (if (c.site.shop) 0.02 else 0.06) &&
                k.top > h * 0.12 && k.bottom < h * 0.92 &&
                (c.site.shop || PRICE_IN.containsMatchIn(all)) && !PEEK_NG.containsMatchIn(all) &&
                names.any { it in all } && !(lastPeekName.isNotEmpty() && lastPeekName in all)
        }
        if (cards.isEmpty()) { CollectState.log("商品を開く 開ける商品なし"); return null }
        val k = cards[rnd.nextInt(cards.size)]
        val kName = names.firstOrNull { it in CollectParser.clean(k.all) } ?: ""
        val area = (k.right - k.left).toLong() * (k.bottom - k.top)
        // カードの中の小さいボタン（いいね等）は押さない
        val avoid = list.filter { o ->
            o !== k && o.left >= k.left && o.right <= k.right && o.top >= k.top && o.bottom <= k.bottom &&
                (o.right - o.left).toLong() * (o.bottom - o.top) < area * 0.15
        }.map { android.graphics.Rect(it.left, it.top, it.right, it.bottom) }
        val beforeSeen = pr.items.count { it.key in c.seen }
        val beforeSig = sig(svc.readNodes(READ_MAX_NODES))
        // 押す前に少し迷う
        sleepUnlessStopped(rl(400, 1800))
        if (stopReq) return null
        if (!svc.tapInside(k.left, k.top, k.right, k.bottom, avoid)) { CollectState.log("商品を開く 押せず「$kName」"); return null }
        val tap = svc.lastTapDesc
        // 開いたか：画面が変わり、検索結果の商品がほとんど見えなくなったら開いた
        var opened = false
        var rr: ScrollService.ReadResult? = null
        for (t in 0 until 12) {
            sleepUnlessStopped(500)
            rr = svc.readNodes(READ_MAX_NODES)
            val seenNow = CollectParser.parse(rr.nodes, c.site, c.closed).items.count { it.key in c.seen }
            if (sig(rr) != beforeSig && seenNow * 2 < beforeSeen.coerceAtLeast(2)) { opened = true; break }
        }
        if (!opened) { CollectState.log("商品を開く 開かず「$kName」 $tap"); return null }
        lastPeekName = kName
        sleepUnlessStopped(rl(800, 1500))
        rr = svc.readNodes(READ_MAX_NODES)
        blockedText(rr.nodes)?.let { CollectState.log("確認画面 「$it」"); return "確認画面: $it" }
        // 見る時間：数秒〜数十秒、毎回違う（前回と2秒以上ずらす）
        var look: Long
        var t = 0
        // v1.2.22 短く見る時・少し見る時・2〜3分考える時を混ぜる（毎回違う時間、前回と2秒以上ずらす）
        do {
            val r = rnd.nextDouble()
            look = when { r < 0.40 -> rl(4_000, 20_000); r < 0.70 -> rl(20_000, 75_000); else -> rl(120_000, 180_000) }
            t++
        } while (t < 10 && kotlin.math.abs(look - lastPeekWait) < 2000)
        lastPeekWait = look
        val end = System.currentTimeMillis() + look
        // 見ている間、時々ゆっくり下へなぞって写真の下や説明を読む・少し上へ戻る（押さない）
        val moves = ArrayList<String>()
        while (!stopReq && System.currentTimeMillis() < end - 2500) {
            sleepUnlessStopped(minOf(rl(1500, 6000), end - System.currentTimeMillis() - 2000).coerceAtLeast(0))
            if (stopReq || System.currentTimeMillis() >= end - 2000) break
            if (rnd.nextDouble() < 0.45) {
                val up = moves.isNotEmpty() && rnd.nextDouble() < 0.25
                val d = rf(0.25f, 0.50f)
                val y0 = if (up) rf(0.25f, 0.35f) else rf(0.65f, 0.80f)
                val y1 = if (up) y0 + d else y0 - d
                val ms = rl(450, 1200)
                svc.swipe(rf(0.25f, 0.50f), y0, y1.coerceIn(0.10f, 0.92f), ms, true, rf(-0.03f, 0.03f), rf(-0.04f, 0.04f))
                moves += "${if (up) "上" else "下"} ${(d * 100).toInt()}% ${ms}ms"
            }
        }
        sleepUnlessStopped((end - System.currentTimeMillis()).coerceAtLeast(0))
        if (stopReq) { svc.pressBack(); return "止める" }
        // 端末の「戻る」で検索結果へ
        for (attempt in 0 until 2) {
            svc.pressBack()
            for (q in 0 until 12) {
                sleepUnlessStopped(500)
                if (peekCount(svc, c) >= 1) {
                    // v1.2.22 開く前に見えていた商品がまた見えていれば、元の場所に戻れている
                    // v1.2.37 eBay は画面に見えている商品で比べる（裏の文字にはページの全部の商品があるため）
                    val rrNow = svc.readNodes(READ_MAX_NODES)
                    val nowKeys = CollectParser.parse(if (c.site == Site.EBAY) onScreen(rrNow).nodes else rrNow.nodes, c.site, c.closed).items.map { it.key }.toSet()
                    peekRestored = nowKeys.any { it in peekBefore }
                    if (!peekRestored) CollectState.log("商品から戻った位置が開く前と違う（集めた所まで下へ進んで続ける）")
                    CollectState.log("商品を開いた 見た${look / 1000}秒「$kName」 $tap${if (moves.isEmpty()) "" else " 商品ページで " + moves.joinToString("、")}${if (attempt > 0) " (戻る2回)" else ""}")
                    sleepUnlessStopped(rl(600, 2000))
                    return ""
                }
            }
        }
        CollectState.log("商品を開いた 見た${look / 1000}秒「$kName」 戻れず")
        return "エラー: 商品ページから検索結果へ戻れなかった"
    }

    /** 1回分（販売中・売り切れ・1回だけ）を集める。止まった理由を返す */
    private fun runPhase(svc: ScrollService, c: Ctx, stage: Stage): String {
        screenH = try { svc.screenSize().second } catch (_: Throwable) { 0 }
        val site = c.site
        val closed = c.closed
        val seen = c.seen
        val excludedKeys = c.excludedKeys
        val notes = c.notes
        var reason = ""
        val n0 = CollectState.count()
        val p0 = System.currentTimeMillis()
        CollectState.stage = stage.label
        if (stage != Stage.ONE) CollectState.log("収集 ${stage.label} 開始")
        pace.reset()
        run {
            Thread.sleep(700)  // 浮動ボタンが出るのを待つ
            var prev = HashMap<String, Int>()
            var noNew = 0
            var page = 1
            var newSincePage = 0
            var round = 0
            var everMoved = false
            // v1.2.14 上へ戻った後、新しい商品が出る所まで下へ進む間は「新規なし」に数えない回数
            var recover = 0
            // v1.2.20 eBay の売れた物：前の収集で集めた商品が続けて出た数（KNOWN_STOP 件で「前回分に到達」）
            var knownRun = 0
            var reachedPrev = false
            // v1.2.34 eBay：出品からの時間が読めない商品が続いた数
            var noAgeRun = 0
            var noAgeStop = false
            // v1.2.37 画面が実際に動いたスクロールの回数
            var scrolls = 0
            var preferred = 0
            val t0 = System.currentTimeMillis()
            var rr = svc.readNodes(READ_MAX_NODES)
            // v1.2.25 eBay：分類ページ（/b/…）へ飛ばされていないか、アドレス欄で確かめる
            if (site == Site.EBAY) {
                sleepUnlessStopped(rl(800, 1600))
                rr = svc.readNodes(READ_MAX_NODES)
                offlineShown(rr)?.let {
                    CollectState.log("eBay ネットにつながっていない画面が出たので止めた（${stage.label}の最初の画面）「$it」 アドレス欄 ${svc.chromeUrl().ifEmpty { "(読めず)" }}")
                    reason = "通信なし"; return@run
                }
                // v1.2.30 「お届け先は○○ですか？」の窓は閉じてから集める（郵便番号は入れない）
                when (dismissShipDialog(svc, rr)) {
                    1 -> rr = svc.readNodes(READ_MAX_NODES)
                    2 -> { reason = "窓を閉じられず"; return@run }
                }
                loginShown(svc, rr)?.let {
                    CollectState.log("eBay ログイン画面が出た（${stage.label.ifEmpty { "1回" }}の最初の画面。ログインはしない）$it")
                    c.loginStage = stage
                    reason = "ログイン画面"; return@run
                }
                val ub = svc.chromeUrl()
                CollectState.log("eBay 開いているページ ${ub.ifEmpty { "(アドレス欄を読めず)" }}")
                if ("/b/" in ub || (ub.isNotEmpty() && "/sch/" !in ub)) {
                    CollectState.log("eBay 分類ページへ飛んだ（成功扱いにしない）最終表示URL $ub")
                    reason = "分類ページ"; return@run
                }
                if (ub.isEmpty()) {
                    CollectState.log("eBay アドレス欄を読めないので検索結果の形（/sch/）か確かめられない（成功扱いにしない）")
                    reason = "URL確認できず"; return@run
                }
                CollectState.log("eBay 検索結果の形（/sch/）で集める 最終表示URL $ub")
                topCatShown(rr)?.let {
                    CollectState.log("eBay 「$it」と出た（上の分類のままでは集められない。この分類は止める）最終表示URL $ub")
                    reason = "最上位カテゴリ"; return@run
                }
            }
            // v1.2.17 お店のサイト：最初の画面の裏の文字をログに出し、商品名と値段の組が取れなければそのサイトは止める
            // v1.2.21 メルカリ・ラクマ（Web）も同じ
            if ((site.shop || site == Site.MERCARI || site == Site.RAKUMA) && stage != Stage.SOLD_MARKED) {
                var pr0 = CollectParser.parse(rr.nodes, site, closed)
                var tries = 0
                while (pr0.items.isEmpty() && tries < 3 && !stopReq && blockedText(rr.nodes) == null) {
                    sleepUnlessStopped(2000)
                    rr = svc.readNodes(READ_MAX_NODES)
                    pr0 = CollectParser.parse(rr.nodes, site, closed)
                    tries++
                }
                // v1.2.23 eBay は分類が多いので、裏の文字は最初の分類の分だけ出す
                if (site != Site.EBAY || !ebayScreenLogged) logFirstScreen(site, rr)
                if (site == Site.EBAY) ebayScreenLogged = true
                if (stopReq) { reason = "止める"; return@run }
                if (pr0.items.isEmpty() && blockedText(rr.nodes) == null) {
                    CollectState.log("${site.label} 裏文字に商品名なし")
                    reason = "裏文字に商品名なし"
                    return@run
                }
                if (pr0.items.none { it.id.isNotEmpty() }) CollectState.log("${site.label} 商品IDなし")
                if (site == Site.EBAY && stage == Stage.SOLD && pr0.items.none { it.soldDate.isNotEmpty() })
                    CollectState.log("eBay 売れた日なし（集めた日時で代用）")
                // v1.2.20 eBay：日本から出品された物に絞れているか確かめる。確かめられなければ止める（世界中の物を日本分にしない）
                if (site == Site.EBAY) {
                    val withLoc = pr0.items.filter { it.loc.isNotEmpty() }
                    val ub = svc.chromeUrl()
                    // アドレス欄が検索結果（/sch/）で、日本の絞り込み（_salic=104 と LH_LocatedIn=1）が残っていれば日本に絞れている
                    val urlJapan = "/sch/" in ub && "salic=104" in ub && "LH_LocatedIn=1" in ub
                    val jpLoc = withLoc.count { JAPAN.containsMatchIn(it.loc) }
                    val filterText = rr.nodes.map { CollectParser.clean(it.text) }.firstOrNull { it.length <= 80 && JP_FILTER.containsMatchIn(it) }
                    CollectState.log("eBay 所在地 表示あり${withLoc.size}件（日本$jpLoc 他${withLoc.size - jpLoc}） / 取出${pr0.items.size}件 / 日本の絞り込み表示 ${filterText?.let { "「$it」" } ?: "なし"}")
                    withLoc.map { it.loc }.distinct().take(5).forEach { CollectState.log("eBay 所在地の例 $it") }
                    if (stage == Stage.ON_SALE) CollectState.log("eBay 出品からの時間が読めた ${pr0.items.count { it.ageMin >= 0 }}件（24時間以内 ${pr0.items.count { it.ageMin in 0 until 1440 }}件） / 取出${pr0.items.size}件 / 商品ページへのリンク ${itmLinks(rr)}個")
                    c.totalText = pr0.notes.firstOrNull { Regex("[0-9]").containsMatchIn(it) } ?: ""
                    CollectState.log("eBay 全体の件数 ${c.totalText.ifEmpty { "(画面に件数の表示が見つからない)" }}")
                    pr0.items.take(3).forEach { CollectState.log("eBay 取出の例 ID ${it.id.ifEmpty { "なし" }} 「${it.name.take(60)}」 ${it.currency} ${it.amount} 送料 ${it.ship.ifEmpty { "なし" }} 発送元 ${it.loc.ifEmpty { "なし" }} 出品から ${if (it.ageMin >= 0) "${it.ageMin}分" else "読めず"}") }
                    pr0.samples.take(3).forEach { CollectState.log("eBay カードの文字 ${it.take(200)}") }
                    val ok = (withLoc.size * 2 >= pr0.items.size && jpLoc * 2 >= withLoc.size) || filterText != null || urlJapan
                    if (!ok) {
                        CollectState.log("eBay 日本に絞れているか確かめられないので、この分類は集めない（商品の所在地の表示も、日本に絞った表示も裏の文字に無い）")
                        reason = "日本に絞れず"
                        return@run
                    }
                    CollectState.log("eBay 日本に絞れている（${if (withLoc.size * 2 >= pr0.items.size && jpLoc * 2 >= withLoc.size) "商品の所在地" else if (filterText != null) "絞り込みの表示" else "アドレス欄の日本の絞り込み"}で確認。所在地が日本以外と出た物は除外）")
                }
            }
            while (true) {
                if (stopReq) { reason = "止める"; break }
                round++
                // v1.2.11 エラー・確認画面（ログイン確認、アクセス制限など）が出たら、その場で止まる（やり直さない）
                blockedText(rr.nodes)?.let { reason = "確認画面: $it"; CollectState.log("確認画面 「$it」"); return@run }
                if (site == Site.EBAY) {
                    val d = dismissShipDialog(svc, rr)
                    if (d == 2) { reason = "窓を閉じられず"; return@run }
                    if (d == 1) rr = svc.readNodes(READ_MAX_NODES)
                }
                if (site == Site.EBAY) offlineShown(rr)?.let {
                    CollectState.log("eBay ネットにつながっていない画面が出たので止めた（${stage.label}の${page}ページ目の途中）「$it」")
                    reason = "通信なし"; return@run
                }
                if (site == Site.EBAY) loginShown(svc, rr)?.let {
                    CollectState.log("eBay ログイン画面が出た（${stage.label}の${page}ページ目の途中。ログインはしない）$it")
                    c.loginStage = stage
                    reason = "ログイン画面"; return@run
                }
                // v1.2.36 eBay は画面に見えている商品だけを取る（スクロールして出てきた物を集める）
                val pr = CollectParser.parse(if (site == Site.EBAY) onScreen(rr).nodes else rr.nodes, site, closed)
                if (site == Site.EBAY && round <= 2) CollectState.log("eBay 画面に見えている商品 ${itmTops(rr).size}件（裏の文字の商品 ${itmLinks(rr)}件。見えている物だけ集める）")

                // 同じ読みの中で同じ物が何個あるか。前の読みにも同じ数あれば、同じ物を読み直しただけ
                val cur = LinkedHashMap<String, MutableList<Item>>()
                pr.items.forEach { cur.getOrPut(it.key) { ArrayList() } += it }
                var nNew = 0
                var nDup = 0
                for ((k, list) in cur) {
                    val extra = list.size - (prev[k] ?: 0)
                    if (extra <= 0) continue
                    // v1.2.17 ハードオフの2回目は販売終了の印のある物だけ（販売中は1回目で取ってある）
                    if (stage == Stage.SOLD_MARKED && list.none { "売り切れ" in it.mark }) continue
                    if (site == Site.EBAY) {
                        val e = list.first()
                        // v1.2.20 所在地が日本以外と出ている物は日本分にしない（除外）
                        if (e.loc.isNotEmpty() && !JAPAN.containsMatchIn(e.loc)) { if (excludedKeys.add("foreign\t$k")) c.foreign++; continue }
                        if (k !in seen) c.readN++
                        // v1.2.24 境目より古い物（売れた物＝前回の境目の日より前・前に集めた商品ID、販売中＝前に集めた商品ID・初回は New Listing でない物）は
                        // 集めず、続けて出たら「境目に到達」で止める
                        val old = when (stage) {
                            Stage.SOLD -> k in ebayKnown || (e.soldDate.isNotEmpty() && c.soldEdge.isNotEmpty() && e.soldDate < c.soldEdge)
                            // v1.2.34 測る版：「○分前に出品」「○時間前に出品」で24時間以内か判定（New Listing の印では判定しない）
                            Stage.ON_SALE -> e.ageMin >= 1440
                            else -> false
                        }
                        // v1.2.34 出品からの時間が読めない物は集めない（新着か分からないため）。続いたら理由を出して終える
                        if (stage == Stage.ON_SALE && !old && e.ageMin < 0) {
                            if (seen.add(k)) {
                                c.noAge++; noAgeRun++
                                if (c.noAge <= 3) CollectState.log("eBay 出品からの時間が読めない商品 ID ${e.id.ifEmpty { "なし" }} 「${e.name.take(50)}」")
                            } else nDup += extra
                            if (noAgeRun >= 20) noAgeStop = true
                            continue
                        }
                        if (stage == Stage.ON_SALE && e.ageMin >= 0) { c.ageSeen++; noAgeRun = 0 }
                        if (old) {
                            if (seen.add(k)) { knownRun++; c.outside++; if (stage == Stage.ON_SALE && c.outside <= 3) CollectState.log("eBay 24時間より古い物 ID ${e.id.ifEmpty { "なし" }} 出品から${if (e.ageMin >= 0) "${e.ageMin / 60}時間" else "不明"}") } else nDup += extra
                            if (knownRun >= KNOWN_STOP) reachedPrev = true
                            continue
                        }
                        if (k !in seen) knownRun = 0
                    }
                    if (seen.add(k)) {
                        val it = list.first()
                        val mk = markFor(stage, it.mark).let { m -> if ("ベストオファー" in it.mark && "ベストオファー" !in m) "$m・ベストオファー" else m }
                        if (site == Site.EBAY && stage == Stage.SOLD) {
                            ebayRemember(svc, k)
                            c.soldN++
                            if (it.soldDate.isNotEmpty()) c.soldWithDate++
                            val d = it.soldDate.ifEmpty { today() }
                            if (c.soldOldest.isEmpty() || d < c.soldOldest) c.soldOldest = d
                        }
                        if (site == Site.EBAY && stage == Stage.ON_SALE) { c.activeNew += k; c.activeN++; if (it.newListing) c.newSeen++ }
                        if (site == Site.EBAY) {
                            if (it.id.isEmpty()) c.noId++
                            if (it.loc.isEmpty()) c.noLoc++
                        }
                        CollectState.add(it.name, it.price, mk, it.site.ifEmpty { site.label }, it.cond, it.high, it.stock, it.id,
                            it.currency, it.amount, it.ship,
                            // v1.2.19 eBay の売れた物で売れた日が読めない時は、集めた日で代用
                            it.soldDate.ifEmpty { if (site == Site.EBAY && stage == Stage.SOLD) today() else "" },
                            c.cat, it.loc)
                        nNew++
                        nDup += extra - 1
                    } else {
                        nDup += extra
                    }
                }
                prev = HashMap(cur.mapValues { it.value.size })
                var nEx = 0
                val exNow = LinkedHashMap<String, Int>()
                // v1.2.20 eBay で所在地が日本以外の物（上で excludedKeys に入れた物）も除外に数える
                (excludedKeys.filter { it.startsWith("foreign\t") } - countedForeign).forEach {
                    countedForeign += it
                    nEx++
                    exNow["海外の所在地"] = (exNow["海外の所在地"] ?: 0) + 1
                    exTotal["海外の所在地"] = (exTotal["海外の所在地"] ?: 0) + 1
                }
                pr.excluded.forEach {
                    if (excludedKeys.add(it)) {
                        nEx++
                        val cat = exLabel(it.substringBefore('\t'))
                        exNow[cat] = (exNow[cat] ?: 0) + 1
                        exTotal[cat] = (exTotal[cat] ?: 0) + 1
                    }
                }
                if (exNow.isNotEmpty()) CollectState.log("除外内訳 " + exNow.entries.joinToString(" ") { "${it.key}${it.value}" })
                CollectState.dup += nDup
                CollectState.addSiteDup(site.label, nDup)
                CollectState.addSiteEx(site.label, nEx)
                CollectState.excluded = excludedKeys.size
                pr.notes.forEach { if (notes.add(it)) CollectState.log("件数 $it") }
                val marks = pr.items.map { markFor(stage, it.mark) }
                val sold = marks.count { "売り切れ" in it || "落札" in it }
                val auc = marks.count { "オークション" in it }
                val normal = marks.count { it.startsWith("販売中") || it.isEmpty() }
                CollectState.log(
                    "読み$round${if (stage != Stage.ONE) "(${stage.label})" else ""} 文字${rr.nodes.size} 見える${visibleCount(rr)} カード${pr.cards} 取出${pr.items.size}" +
                        "(販売中$normal 売切$sold オク$auc) 未取出${pr.missed.size} 新規$nNew 重複$nDup 除外$nEx 計${CollectState.count()}"
                )
                // v1.2.37 スクロールごとに 回数・新しく集めた件数・合計
                CollectState.log("スクロール${scrolls}回目 新しく集めた${nNew}件 合計${CollectState.count()}件")
                pr.missed.take(3).forEach { CollectState.log("未取出 ${it.take(160)}") }
                // v1.2.6 取れなかった1つ目は、後ろの方の文字を文字コードでも出す（目に見えない文字や変わった ￥ を確かめる用）
                pr.missed.firstOrNull()?.let { m -> CollectState.log("未取出の文字コード " + m.takeLast(14).map { "%04X".format(it.code) }.joinToString(" ")) }
                // 最初の読みでは、商品カードの文字の例を5つまで出す（画面の文字の形・売り切れの表し方を確かめる用）
                if (round == 1 && stage == Stage.SOLD && pr.soldShown == 0) CollectState.log("売り切れ表示なし 売り切れの画面になっていない恐れ")
                if (round == 1) pr.samples.forEach { CollectState.log("カード例 ${it.take(200)}") }
                // v1.2.8 ヤフーフリマ Web：売れた商品が出る画面かどうかを最初の読みで確かめてログに出す
                if (round == 1 && site == Site.YFLEA) {
                    val st = rr.nodes.map { it.text.trim() }.filter { SALE_STATE.containsMatchIn(it) && it.length <= 30 }.distinct().take(6)
                    CollectState.log(
                        if (st.isEmpty()) "販売状況の表示 見つからず"
                        else "販売状況の表示 " + st.joinToString(" | ") { "「$it」" }
                    )
                    if (pr.soldShown == 0 && stage != Stage.SOLD) CollectState.log("売り切れ表示なし この画面では売れた商品が出ていない")
                }
                // v1.2.5 1件も取れなかった時は画面の文字数を出す（アプリの画面の形が違う時に「戻る」長押しで確かめる目安）
                if (pr.items.isEmpty()) CollectState.log("取れず 文字${rr.nodes.size} 見える${visibleCount(rr)} カード${pr.cards} 窓${rr.windows.size}")
                // v1.2.34 eBay：取り出せなかった理由をはっきり出す（黙って0件にしない）
                if (site == Site.EBAY && pr.items.isEmpty()) {
                    val links = itmLinks(rr)
                    CollectState.log("eBay 商品を取り出せず：${when {
                        links == 0 -> "画面の裏の文字に商品ページへのリンク（ebay.com/itm/）が無い"
                        pr.missed.isNotEmpty() -> "商品ページへのリンク${links}個はあるが、値段か商品名が読めない（未取出${pr.missed.size}件）"
                        else -> "商品ページへのリンク${links}個はあるが、値段の文字が見つからない"
                    }}")
                }
                // v1.2.4 売り切れの読み取り漏れを確かめる用：画面の中の「売り切れ」表示の数と、売り切れの印を付けた数
                CollectState.log("売り切れ表示${pr.soldShown}(カード外${pr.soldOutside}) 売切取出$sold")
                pr.soldMissed.take(3).forEach { CollectState.log("売り切れ漏れ ${it.take(160)}") }
                svc.setCollectCount(CollectState.count())

                if (site == Site.EBAY && c.catLimit > 0 && c.activeN >= c.catLimit) {
                    CollectState.log("eBay この分類は${c.catLimit}件で打ち切った（新着はまだある）")
                    reason = "件数上限"; return@run
                }
                if (noAgeStop) {
                    CollectState.log("eBay 出品からの時間（「○分前に出品」等）が読めない商品が20件続いたので、この分類は終える（新着か分からないため集めない）")
                    reason = "出品時刻なし"; return@run
                }
                if (reachedPrev) {
                    CollectState.log("${if (site == Site.EBAY) "24時間より古い物" else "境目より古い物"}が${KNOWN_STOP}件続いた${if (round == 1) "（最初の画面で終わったのでスクロールはしていない）" else ""}")
                    reason = "前回分に到達"
                    return@run
                }
                // v1.2.17 ハードオフの2回目：販売終了の表示が無ければ売り切れは集めない
                if (round == 1 && stage == Stage.SOLD_MARKED && pr.soldShown == 0) {
                    CollectState.log("${site.label} 売り切れ表示なし")
                    reason = "最後(売り切れ表示なし)"
                    return@run
                }
                if (nNew > 0) { noNew = 0; newSincePage += nNew; recover = 0 }
                else if (recover > 0) recover--
                else noNew++
                if (round >= MAX_ROUNDS || System.currentTimeMillis() - t0 > MAX_MS) { reason = "上限"; break }
                if (stopReq) { reason = "止める"; break }

                // 画面が動いた上で新規が3回続けて出なかったら最後。画面が動かせなかった時は最後とは言わない（v1.2.3）
                val noMoreNew = noNew >= NO_NEW_LIMIT
                var stuck = false
                if (!noMoreNew) {
                    // スクロールして、画面が動いたか（見えている文字と位置が変わったか、新しい商品が出たか）を確かめる。
                    // 新しい商品が出るまで最大3秒待ち、出たらすぐ次を読む。動かなければやり方を変えて試す
                    // v1.2.11 人が見る速さ：速さの上限・たまの休憩・毎回違う間隔・たまに少し戻る
                    pace.beforeScroll(CollectState.count() - n0, p0)
                    if (stopReq) { reason = "止める"; break }
                    // v1.2.16 たまに商品を開いて少し見て戻る
                    val pk = maybePeek(svc, c, pr)
                    if (pk != null && pk.isNotEmpty()) { reason = pk; return@run }
                    if (pk != null && site == Site.EBAY && !peekRestored) {
                        CollectState.log("eBay 商品から一覧に戻ったが、開く前の位置に戻れなかった（開く前に見えていた商品が画面に無い）。止める")
                        reason = "一覧に戻れず"; return@run
                    }
                    if (pk != null) {
                        prev = HashMap()
                        // v1.2.22 元の場所に戻れていれば少しだけ、ページの上に戻っていたら集めた所まで下へ進む間は「新規なし」に数えない
                        recover = maxOf(recover, if (peekRestored) 3 else 40)
                        rr = svc.readNodes(READ_MAX_NODES)
                        continue
                    }
                    val back = pace.maybeScrollBack(svc)
                    if (back > 0f) {
                        // 戻った分＋2回は新規なしでも止めない（戻った所の商品は重複として数える）
                        recover = kotlin.math.ceil(back / 0.35f).toInt() + 2
                        prev = HashMap()
                        if (stopReq) { reason = "止める"; break }
                    }
                    val before = sig(rr)
                    val beforeTops = if (site == Site.EBAY) itmTops(rr) else emptyMap()
                    val beforeN = rr.nodes.size
                    var moved = false
                    for (t in 0 until MOVES.size) {
                        if (stopReq) break
                        val i = (preferred + t) % MOVES.size
                        // v1.2.36 eBay は指でなぞるスワイプだけ（裏の操作の「次へスクロール」は画面が動かない事があるため使わない）
                        if (site == Site.EBAY && i % 2 == 1) continue
                        val ev0 = svc.scrolledEvents
                        val accepted = doMove(svc, i)
                        val waitStart = System.currentTimeMillis()
                        var after: ScrollService.ReadResult
                        var fresh: Int
                        var changed: Boolean
                        do {
                            sleepUnlessStopped(rl(300, 650))
                            after = svc.readNodes(READ_MAX_NODES)
                            fresh = unseen(after, site, closed, seen)
                            // v1.2.36 eBay：画面の商品の位置が実際に動いた時だけ「動いた」（裏の文字の変化では判定しない）
                            changed = if (site == Site.EBAY) screenShift(beforeTops, itmTops(after)) > 0 else sig(after) != before
                        } while (!stopReq && (if (site == Site.EBAY) !changed else fresh == 0) && System.currentTimeMillis() - waitStart < WAIT_NEW_MAX_MS)
                        val waited = System.currentTimeMillis() - waitStart
                        val ev = svc.scrolledEvents - ev0
                        rr = after
                        if (site == Site.EBAY && changed) {
                            val tops = itmTops(after)
                            CollectState.log("eBay 画面が動いた ${screenShift(beforeTops, tops)}px 見えている商品 ${beforeTops.size}→${tops.size}件 新しく見えた商品 ${(tops.keys - beforeTops.keys).size}件")
                        }
                        if (if (site == Site.EBAY) changed else (changed || fresh > 0)) {
                            pace.forwardDone()
                            forwardSincePeek++
                            CollectState.log("${if (i % 2 == 0) lastSwipeDesc else "下 " + MOVES[i]} 間隔${pace.lastGap}ms 動いた 文字$beforeN→${after.nodes.size} 新しい商品$fresh 待ち${waited}ms 通知$ev")
                            preferred = i
                            moved = true
                            everMoved = true
                            scrolls++
                            // v1.2.37 eBay：新しく出た商品の読み込みを待ってから読み直す（毎回違う時間）
                            if (site == Site.EBAY) {
                                sleepUnlessStopped(rl(700, 1900))
                                rr = svc.readNodes(READ_MAX_NODES)
                            }
                            break
                        }
                        CollectState.log("${if (i % 2 == 0) lastSwipeDesc else "下 " + MOVES[i]} 動かず${if (accepted) "" else "(受け付けず)"} 文字$beforeN→${after.nodes.size} 新しい商品0 待ち${waited}ms 通知$ev")
                    }
                    if (stopReq) { reason = "止める"; break }
                    if (moved) continue
                    stuck = true
                    if (site == Site.EBAY) CollectState.log("eBay 画面が動かない（スワイプしても画面の商品の位置が変わらなかった。見えている商品 ${beforeTops.size}件）。画面に「次のページ」が見えていれば次のページへ、無ければ止める")
                }

                // 次のページへ（前のページで1件も増えなかった時は進まない）
                if (site.paged && page < c.maxPages && !(page > 1 && newSincePage == 0)) {
                    // v1.2.37 eBay は画面に見えている「次のページ」だけ（ページの一番下まで来た時だけ進む）
                    val next = findNext(if (site == Site.EBAY) onScreen(rr).nodes else rr.nodes)
                    val pageUrl = if (next == null) ShopSites.pageUrl(site, c.curUrl, page + 1) else null
                    if (next == null && pageUrl != null) {
                        // v1.2.17 「次へ」が見つからないお店のサイトは、ページ番号の付いた URL を同じ Chrome で開く
                        pace.beforeNextPage()
                        if (stopReq) { reason = "止める"; break }
                        if (openInChrome(svc, pageUrl)) {
                            page++
                            CollectState.log("次のページ $page URL $pageUrl")
                            newSincePage = 0
                            noNew = 0
                            prev = HashMap()
                            sleepUnlessStopped(WAIT_AFTER_PAGE_MS + rl(500, 2500))
                            rr = svc.readNodes(READ_MAX_NODES)
                            continue
                        }
                        CollectState.log("次のページ URL を開けず")
                    } else if (next == null) CollectState.log("次のページ なし")
                    else if (pace.beforeNextPage().let { !stopReq } && svc.clickNode(next)) {
                        page++
                        CollectState.log("次のページ $page「${next.text}」 ${svc.lastTapDesc}")
                        newSincePage = 0
                        noNew = 0
                        prev = HashMap()
                        sleepUnlessStopped(WAIT_AFTER_PAGE_MS)
                        rr = svc.readNodes(READ_MAX_NODES)
                        continue
                    } else CollectState.log("次のページ 押せず「${next.text}」")
                }
                reason = if (stuck) "スクロール不可" else "最後(新規なし${NO_NEW_LIMIT}回)"
                break
            }
        }
        val n = CollectState.count() - n0
        val ms = System.currentTimeMillis() - p0
        CollectState.log("${if (stage != Stage.ONE) stage.label + " " else ""}${n}件 ${CaptureState.duration(ms)} ${"%.1f".format(if (ms > 0) n * 60000.0 / ms else 0.0)}件/分 止まった理由 ${reasonLabel(reason)}")
        return reason
    }

    /** 収集の段階で印を付ける：販売中の回は売り切れ表示の無い物を「販売中」、売り切れの回は全部「売り切れ」 */
    private fun markFor(stage: Stage, base: String): String {
        val auc = "オークション" in base
        return when (stage) {
            Stage.SOLD -> if (auc) "売り切れ・オークション" else "売り切れ"
            Stage.ON_SALE -> if ("売り切れ" in base) base else if (auc) "販売中・オークション" else "販売中"
            Stage.ONE -> base
            Stage.SHOP -> if ("売り切れ" in base) "売り切れ" else "販売中"
            Stage.SOLD_MARKED -> "売り切れ"
        }
    }

    /** 除外の種類ごとの数（この収集の合計） */
    private val exTotal = LinkedHashMap<String, Int>()

    private fun exLabel(k: String) = when (k) {
        "auction" -> "ヤフオク差し込み"
        "ad" -> "広告"
        "reco" -> "おすすめ"
        "banner" -> "アプリ案内"
        "catalog" -> "製品カタログ"
        "summary" -> "落札相場まとめ"
        else -> k
    }

    /** 止まった理由（ログの最後と結果画面に出す） */
    private fun reasonLabel(r: String): String = when {
        r == "止める" -> "止めるを押した"
        r == "スクロール不可" -> "スクロールが動かなかった"
        r.startsWith("最後") -> "最後まで集めた" + r.removePrefix("最後")
        r.startsWith("確認画面") -> "エラー・確認画面が出た（${r.removePrefix("確認画面: ")}）"
        r == "ログイン画面" -> "ログイン画面が出た（ログインはしない。出た時の URL と場所はログ）"
        r == "分類ページ" -> "eBay が分類ページ（/b/）へ飛んだ（最終表示URLはログ）"
        r == "URL確認できず" -> "eBay のアドレス欄を読めず、検索結果の形か確かめられなかった"
        r == "一覧に戻れず" -> "商品を開いた後、一覧の元の位置に戻れなかった"
        r == "出品時刻なし" -> "出品からの時間（「○分前に出品」等）が読めなかった"
        r == "件数上限" -> "${MEASURE_LIMIT}件で打ち切った（新着はまだある）"
        r == "通信なし" -> "ネットにつながっていない画面が出た（出た文字はログ）"
        r == "最上位カテゴリ" -> "「最上位カテゴリを見ることはできません」と出た（上の分類のままでは集められない）"
        r == "窓を閉じられず" -> "お届け先の確認の窓を閉じられなかった（郵便番号は入れない）"
        r == "売れた物は開かない" -> "売れた物は開かなかった（続けてログイン画面が出たため）"
        r == "日本に絞れず" -> "日本から出品の物に絞れているか確かめられなかった"
        r.startsWith("前回分") -> "24時間より古い物が続けて出た"
        r == "上限" -> "上限（${MAX_ROUNDS}回または3時間）"
        r.isEmpty() -> "不明"
        else -> r
    }

    /** 終わりの処理：理由→保存→件数→「終了」の順にログへ。1つ失敗しても残りは続ける */
    private fun finishUp(c: Context, label: String) {
        try { CollectState.setReason(label) } catch (_: Throwable) {}
        try { CollectState.finish() } catch (_: Throwable) {}
        try { save(c) } catch (_: Throwable) {}
        try { CollectState.log("件数 " + CollectState.summary()) } catch (_: Throwable) {}
        try { if (exTotal.isNotEmpty()) CollectState.log("除外の合計 " + exTotal.entries.joinToString(" ") { "${it.key}${it.value}" }) } catch (_: Throwable) {}
        try { CollectState.log("停止理由 $label") } catch (_: Throwable) {}
        try { CollectState.log("終了") } catch (_: Throwable) {}
    }

    /**
     * v1.2.2 前の収集が途中のまま（アプリが落ちた・端末に止められた）なら、残っていた結果とログで締めくくる。
     * 締めくくった時は true（呼んだ側がこのアプリの画面を出す）。
     */
    fun recoverIfInterrupted(c: Context): Boolean {
        if (running) return false
        CollectState.init(c)
        if (!CollectState.restoreIfNeeded()) return false
        CollectState.log("中断 アプリが途中で止まった（端末に止められた、または落ちた）")
        val crash = try { c.getSharedPreferences("mercolledroid", Context.MODE_PRIVATE).getString("last_crash", null) } catch (_: Throwable) { null }
        if (crash != null) { CollectState.errorText = crash; CollectState.log("エラー\n$crash") }
        finishUp(c, "中断（アプリが途中で止まった）")
        return true
    }

    private fun sleepUnlessStopped(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (!stopReq && System.currentTimeMillis() < end) Thread.sleep(100)
    }

    /** 「次へ」「次のページ」の文字（一番下の物） */
    private fun findNext(nodes: List<RNode>): RNode? {
        val c = nodes.filter {
            val t = it.text.trim()
            NEXT_EXACT.matches(t) || t.contains("次のページ") || t.startsWith("次へ")
        }
        return c.lastOrNull()
    }

    private fun save(c: Context) {
        val text = CollectState.tsv()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(CollectState.startedAt))
        if (text.isEmpty()) { CollectState.log("保存 0件のため保存なし"); return }
        writeDownload(c, "collect_$stamp.tsv", text, true)
        // v1.2.23 eBay のまとめ（分類ごと・よく売れている物と値段）。データ蔵に渡す用
        val sum = try { CollectState.ebaySummary() } catch (_: Throwable) { "" }
        if (sum.isNotEmpty()) writeDownload(c, "ebay_summary_$stamp.tsv", sum, false)
    }

    private fun writeDownload(c: Context, name: String, text: String, main: Boolean) {
        try {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val label = "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER/$name"
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/tab-separated-values")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
                }
                val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert null")
                c.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
                dir.mkdirs()
                File(dir, name).writeBytes(bytes)
            }
            if (main) CollectState.savedPath = label
            CollectState.log("保存 $label")
        } catch (t: Throwable) {
            CollectState.log("保存エラー $name\n" + android.util.Log.getStackTraceString(t))
        }
    }

    private const val FOLDER = "MercolleDroid"
}
