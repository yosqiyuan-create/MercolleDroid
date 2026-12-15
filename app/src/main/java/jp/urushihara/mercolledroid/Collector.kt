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
    private const val WAIT_AFTER_SCROLL_MS = 1300L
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
        val word = FleaTarget.keywords(svc).joinToString(" ")
        // 収集中は「戻る」「収集開始」を出さない（撮影と同じく、終わったらこのアプリへ戻る）
        FleaTarget.endViewing(svc)
        CollectState.begin(site.label, word)
        // v1.2.1 ログの先頭は前に出ているアプリ（Chrome で開けているか一目で分かるように）
        val front = svc.frontPackage()
        CollectState.log("アプリ ${svc.appLabel(front)} (${front ?: "不明"})${if (front == FleaTarget.CHROME) "" else " Chromeではない"}")
        CollectState.log("開始 ${site.label} $word${if (closed) " 落札相場" else ""}")
        url?.let { CollectState.log("URL $it") }
        svc.showCollectOverlay { stopReq = true }
        Thread({ run(svc, site, closed) }, "collector").start()
    }

    fun stop() { stopReq = true }

    /** 画面が動いたかを見る目印：見えている文字とその縦位置 */
    private fun sig(rr: ScrollService.ReadResult): Int =
        rr.nodes.filter { it.visible }.joinToString("\u0001") { it.text + "@" + it.top }.hashCode()

    private fun visibleCount(rr: ScrollService.ReadResult) = rr.nodes.count { it.visible }

    /** スクロールのやり方（効いた物を次から先に使う） */
    private val MOVES = listOf("次へスクロール", "スワイプ6割", "スワイプ8.5割", "はじく")

    private fun doMove(svc: ScrollService, i: Int): Boolean = when (i) {
        0 -> svc.scrollForward()
        1 -> svc.swipeUpBlocking(0.6f)
        2 -> svc.swipeUpBlocking(0.85f)
        else -> svc.flingUp()
    }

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
                        CollectState.add(it.name, it.price, it.mark, it.site)
                        nNew++
                        nDup += extra - 1
                    } else {
                        nDup += extra
                    }
                }
                prev = HashMap(cur.mapValues { it.value.size })
                var nEx = 0
                pr.excluded.forEach { if (excludedKeys.add(it)) nEx++ }
                CollectState.dup += nDup
                CollectState.excluded = excludedKeys.size
                pr.notes.forEach { if (notes.add(it)) CollectState.log("件数 $it") }
                val sold = pr.items.count { "売り切れ" in it.mark || "落札" in it.mark }
                val auc = pr.items.count { "オークション" in it.mark }
                val normal = pr.items.size - pr.items.count { it.mark.isNotEmpty() }
                CollectState.log(
                    "読み$round 文字${rr.nodes.size} 見える${visibleCount(rr)} カード${pr.cards} 取出${pr.items.size}" +
                        "(通常$normal 売切$sold オク$auc) 未取出${pr.missed.size} 新規$nNew 重複$nDup 除外$nEx 計${CollectState.count()}"
                )
                pr.missed.take(3).forEach { CollectState.log("未取出 ${it.take(160)}") }
                svc.setCollectCount(CollectState.count())

                if (nNew == 0) noNew++ else { noNew = 0; newSincePage += nNew }
                if (round >= MAX_ROUNDS || System.currentTimeMillis() - t0 > MAX_MS) { reason = "上限"; break }
                if (stopReq) { reason = "止める"; break }

                // 画面が動いた上で新規が3回続けて出なかった、または画面がもう動かない（一番下）
                var atEnd = noNew >= NO_NEW_LIMIT
                if (!atEnd) {
                    // スクロールして、前後の読みで画面が動いたか確かめる。動かなければやり方を変えて試す
                    val before = sig(rr)
                    val beforeN = rr.nodes.size
                    var moved = false
                    for (t in 0 until MOVES.size) {
                        if (stopReq) break
                        val i = (preferred + t) % MOVES.size
                        val accepted = doMove(svc, i)
                        sleepUnlessStopped(WAIT_AFTER_SCROLL_MS)
                        val after = svc.readNodes(READ_MAX_NODES)
                        if (sig(after) != before) {
                            CollectState.log("スクロール ${MOVES[i]} 文字$beforeN→${after.nodes.size}")
                            rr = after
                            preferred = i
                            moved = true
                            everMoved = true
                            break
                        }
                        CollectState.log("スクロール ${MOVES[i]} 動かず${if (accepted) "" else "(受け付けず)"} 文字$beforeN→${after.nodes.size}")
                        rr = after
                    }
                    if (stopReq) { reason = "止める"; break }
                    if (!moved) {
                        if (!everMoved) { reason = "スクロール不可"; break }
                        atEnd = true
                    }
                }
                if (!atEnd) continue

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
                reason = if (noNew >= NO_NEW_LIMIT) "最後(新規なし${NO_NEW_LIMIT}回)" else "最後(一番下)"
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
