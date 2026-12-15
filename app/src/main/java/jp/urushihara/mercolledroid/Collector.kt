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
    private val SALE_STATE = Regex("販売中|売り切れ|売切|SOLD|販売状況|すべての商品|販売済")
    /** スクロールの後、新しい商品が出るまで待つ最長（v1.2.3） */
    private const val WAIT_NEW_MAX_MS = 3000L
    private const val POLL_MS = 400L
    private const val WAIT_AFTER_PAGE_MS = 3500L
    private const val MAX_ROUNDS = 3000
    private const val MAX_PAGES = 200
    private const val MAX_MS = 3 * 60 * 60 * 1000L
    private const val READ_MAX_NODES = 20000

    private val NEXT_EXACT = Regex("^(次へ|次へ\\s?[>＞›»]|次のページ|次のページへ|次の[0-9]+件|次\\s?[>＞›»]|[>＞›»]|next|Next|NEXT)$")

    fun start(svc: ScrollService) {
        if (running || CaptureState.isActive) return
        running = true
        stopReq = false
        val url = FleaTarget.url(svc)
        val site = Site.of(url, svc.frontPackage())
        val closed = url?.contains("closedsearch") == true
        soldOnly = site == Site.YFLEA && url?.contains("status=sold") == true
        val word = FleaTarget.keywords(svc).joinToString(" ")
        // 収集中は「戻る」「収集開始」を出さない（撮影と同じく、終わったらこのアプリへ戻る）
        FleaTarget.endViewing(svc)
        CollectState.begin(site.label, word)
        exTotal.clear()
        // v1.2.1 ログの先頭は前に出ているアプリ（Chrome で開けているか一目で分かるように）
        val front = svc.frontPackage()
        CollectState.log("アプリ ${front ?: "不明"} ${svc.appLabel(front)}")
        CollectState.log("開始 ${site.label} $word${if (closed) " 落札相場" else ""}${if (soldOnly) " 売れた商品だけ" else ""}")
        url?.let { CollectState.log("URL $it") }
        svc.showCollectOverlay { stopReq = true }
        Thread({ run(svc, site, closed) }, "collector").start()
    }

    fun stop() { stopReq = true }

    /** 画面が動いたかを見る目印：見えている文字とその縦位置 */
    private fun sig(rr: ScrollService.ReadResult): Int =
        rr.nodes.filter { it.visible }.joinToString("\u0001") { it.text + "@" + it.top }.hashCode()

    private fun visibleCount(rr: ScrollService.ReadResult) = rr.nodes.count { it.visible }

    /**
     * スクロールのやり方（v1.2.3。効いた物を次から先に使う）。
     * スワイプは左寄り（浮動ボタンは右端）、縦は高さの8割→3割を600ミリ秒が基本。動かなければ位置・距離・速さを変える
     */
    private val MOVES = listOf(
        "スワイプ 横35% 80→30% 600ms",
        "次へスクロール 1番大きい部品",
        "スワイプ 横45% 85→25% 900ms",
        "次へスクロール 2番目の部品",
        "スワイプ 横30% 70→35% 400ms",
        "次へスクロール 3番目の部品",
        "はじく 横40% 80→20% 200ms",
    )

    private fun doMove(svc: ScrollService, i: Int): Boolean = when (i) {
        0 -> svc.swipe(0.35f, 0.80f, 0.30f, 600, true)
        1 -> svc.scrollForwardAt(0)
        2 -> svc.swipe(0.45f, 0.85f, 0.25f, 900, true)
        3 -> svc.scrollForwardAt(1)
        4 -> svc.swipe(0.30f, 0.70f, 0.35f, 400, true)
        5 -> svc.scrollForwardAt(2)
        else -> svc.swipe(0.40f, 0.80f, 0.20f, 200, false)
    }

    /** まだ取っていない商品の数（スクロールで新しい商品が出たかを見る） */
    private fun unseen(rr: ScrollService.ReadResult, site: Site, closed: Boolean, seen: Set<String>): Int =
        CollectParser.parse(rr.nodes, site, closed).items.map { it.key }.distinct().count { it !in seen }

    /** v1.2.9 売れた商品だけの検索（ヤフーフリマ ?status=sold）なら、取れた商品は全部「売り切れ」 */
    @Volatile private var soldOnly = false

    private fun run(svc: ScrollService, site: Site, closed: Boolean) {
        var reason = ""
        try {
            Thread.sleep(700)  // 浮動ボタンが出るのを待つ
            val seen = HashSet<String>()
            val excludedKeys = HashSet<String>()
            val notes = HashSet<String>()
            var prev = HashMap<String, Int>()
            var noNew = 0
            var page = 1
            var newSincePage = 0
            var round = 0
            var everMoved = false
            var preferred = 0
            val t0 = System.currentTimeMillis()
            var rr = svc.readNodes(READ_MAX_NODES)
            while (true) {
                if (stopReq) { reason = "止める"; break }
                round++
                val pr = CollectParser.parse(rr.nodes, site, closed)

                // 同じ読みの中で同じ物が何個あるか。前の読みにも同じ数あれば、同じ物を読み直しただけ
                val cur = LinkedHashMap<String, MutableList<Item>>()
                pr.items.forEach { cur.getOrPut(it.key) { ArrayList() } += it }
                var nNew = 0
                var nDup = 0
                for ((k, list) in cur) {
                    val extra = list.size - (prev[k] ?: 0)
                    if (extra <= 0) continue
                    if (seen.add(k)) {
                        val it = list.first()
                        CollectState.add(it.name, it.price, if (soldOnly && "売り切れ" !in it.mark) listOf("売り切れ", it.mark).filter { m -> m.isNotEmpty() }.joinToString("・") else it.mark, it.site)
                        nNew++
                        nDup += extra - 1
                    } else {
                        nDup += extra
                    }
                }
                prev = HashMap(cur.mapValues { it.value.size })
                var nEx = 0
                val exNow = LinkedHashMap<String, Int>()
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
                CollectState.excluded = excludedKeys.size
                pr.notes.forEach { if (notes.add(it)) CollectState.log("件数 $it") }
                val sold = if (soldOnly) pr.items.size else pr.items.count { "売り切れ" in it.mark || "落札" in it.mark }
                val auc = pr.items.count { "オークション" in it.mark }
                val normal = if (soldOnly) 0 else pr.items.size - pr.items.count { it.mark.isNotEmpty() }
                CollectState.log(
                    "読み$round 文字${rr.nodes.size} 見える${visibleCount(rr)} カード${pr.cards} 取出${pr.items.size}" +
                        "(通常$normal 売切$sold オク$auc) 未取出${pr.missed.size} 新規$nNew 重複$nDup 除外$nEx 計${CollectState.count()}"
                )
                pr.missed.take(3).forEach { CollectState.log("未取出 ${it.take(160)}") }
                // v1.2.6 取れなかった1つ目は、後ろの方の文字を文字コードでも出す（目に見えない文字や変わった ￥ を確かめる用）
                pr.missed.firstOrNull()?.let { m -> CollectState.log("未取出の文字コード " + m.takeLast(14).map { "%04X".format(it.code) }.joinToString(" ")) }
                // 最初の読みでは、商品カードの文字の例を5つまで出す（画面の文字の形・売り切れの表し方を確かめる用）
                if (round == 1) pr.samples.forEach { CollectState.log("カード例 ${it.take(200)}") }
                // v1.2.8 ヤフーフリマ Web：売れた商品が出る画面かどうかを最初の読みで確かめてログに出す
                if (round == 1 && site == Site.YFLEA) {
                    val st = rr.nodes.map { it.text.trim() }.filter { SALE_STATE.containsMatchIn(it) && it.length <= 30 }.distinct().take(6)
                    CollectState.log(
                        if (st.isEmpty()) "販売状況の表示 見つからず"
                        else "販売状況の表示 " + st.joinToString(" | ") { "「$it」" }
                    )
                    if (pr.soldShown == 0 && !soldOnly) CollectState.log("売り切れ表示なし この画面では売れた商品が出ていない")
                }
                // v1.2.5 1件も取れなかった時は画面の文字数を出す（アプリの画面の形が違う時に「戻る」長押しで確かめる目安）
                if (pr.items.isEmpty()) CollectState.log("取れず 文字${rr.nodes.size} 見える${visibleCount(rr)} カード${pr.cards} 窓${rr.windows.size}")
                // v1.2.4 売り切れの読み取り漏れを確かめる用：画面の中の「売り切れ」表示の数と、売り切れの印を付けた数
                CollectState.log("売り切れ表示${pr.soldShown}(カード外${pr.soldOutside}) 売切取出$sold")
                pr.soldMissed.take(3).forEach { CollectState.log("売り切れ漏れ ${it.take(160)}") }
                svc.setCollectCount(CollectState.count())

                if (nNew == 0) noNew++ else { noNew = 0; newSincePage += nNew }
                if (round >= MAX_ROUNDS || System.currentTimeMillis() - t0 > MAX_MS) { reason = "上限"; break }
                if (stopReq) { reason = "止める"; break }

                // 画面が動いた上で新規が3回続けて出なかったら最後。画面が動かせなかった時は最後とは言わない（v1.2.3）
                val noMoreNew = noNew >= NO_NEW_LIMIT
                var stuck = false
                if (!noMoreNew) {
                    // スクロールして、画面が動いたか（見えている文字と位置が変わったか、新しい商品が出たか）を確かめる。
                    // 新しい商品が出るまで最大3秒待ち、出たらすぐ次を読む。動かなければやり方を変えて試す
                    val before = sig(rr)
                    val beforeN = rr.nodes.size
                    var moved = false
                    for (t in 0 until MOVES.size) {
                        if (stopReq) break
                        val i = (preferred + t) % MOVES.size
                        val ev0 = svc.scrolledEvents
                        val accepted = doMove(svc, i)
                        val waitStart = System.currentTimeMillis()
                        var after: ScrollService.ReadResult
                        var fresh: Int
                        var changed: Boolean
                        do {
                            sleepUnlessStopped(POLL_MS)
                            after = svc.readNodes(READ_MAX_NODES)
                            fresh = unseen(after, site, closed, seen)
                            changed = sig(after) != before
                        } while (!stopReq && fresh == 0 && System.currentTimeMillis() - waitStart < WAIT_NEW_MAX_MS)
                        val waited = System.currentTimeMillis() - waitStart
                        val ev = svc.scrolledEvents - ev0
                        rr = after
                        if (changed || fresh > 0) {
                            CollectState.log("スクロール ${MOVES[i]} 動いた 文字$beforeN→${after.nodes.size} 新しい商品$fresh 待ち${waited}ms 通知$ev")
                            preferred = i
                            moved = true
                            everMoved = true
                            break
                        }
                        CollectState.log("スクロール ${MOVES[i]} 動かず${if (accepted) "" else "(受け付けず)"} 文字$beforeN→${after.nodes.size} 新しい商品0 待ち${waited}ms 通知$ev")
                    }
                    if (stopReq) { reason = "止める"; break }
                    if (moved) continue
                    stuck = true
                }

                // 次のページへ（前のページで1件も増えなかった時は進まない）
                if (site.paged && page < MAX_PAGES && !(page > 1 && newSincePage == 0)) {
                    val next = findNext(rr.nodes)
                    if (next == null) CollectState.log("次のページ なし")
                    else if (svc.clickNode(next)) {
                        page++
                        CollectState.log("次のページ $page「${next.text}」")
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
        } catch (t: Throwable) {
            val text = try { App.fullText(t, "収集中にエラーが起きました") } catch (_: Throwable) { t.toString() }
            reason = "エラー: ${t.javaClass.simpleName}: ${t.message ?: ""}"
            try { CollectState.errorText = text; CollectState.log("エラー\n$text") } catch (_: Throwable) {}
        } finally {
            // ここで何が起きても、結果画面とログを出してこのアプリへ戻る（v1.2.2）
            finishUp(svc, reasonLabel(reason))
            running = false
            try { svc.removeOverlay() } catch (_: Throwable) {}
            svc.bringAppToFront()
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
        if (text.isEmpty()) { CollectState.log("保存 0件のため保存なし"); return }
        val name = "collect_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(CollectState.startedAt)) + ".tsv"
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
            CollectState.savedPath = label
            CollectState.log("保存 $label")
        } catch (t: Throwable) {
            CollectState.log("保存エラー $name\n" + android.util.Log.getStackTraceString(t))
        }
    }

    private const val FOLDER = "MercolleDroid"
}
