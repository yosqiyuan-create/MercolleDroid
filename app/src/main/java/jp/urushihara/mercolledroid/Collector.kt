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
        CollectState.log("開始 ${site.label} $word${if (closed) " 落札相場" else ""}")
        url?.let { CollectState.log("URL $it") }
        svc.frontPackage()?.let { CollectState.log("アプリ $it") }
        svc.showCollectOverlay { stopReq = true }
        Thread({ run(svc, site, closed) }, "collector").start()
    }

    fun stop() { stopReq = true }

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
            val t0 = System.currentTimeMillis()
            while (true) {
                if (stopReq) { reason = "止める"; break }
                round++
                val rr = svc.readNodes(READ_MAX_NODES)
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
                CollectState.log("読み$round 文字${rr.nodes.size} 取出${pr.items.size} 新規$nNew 重複$nDup 除外$nEx 計${CollectState.count()}")
                svc.setCollectCount(CollectState.count())

                if (nNew == 0) noNew++ else { noNew = 0; newSincePage += nNew }
                if (round >= MAX_ROUNDS || System.currentTimeMillis() - t0 > MAX_MS) { reason = "上限"; break }
                if (stopReq) { reason = "止める"; break }

                if (noNew >= NO_NEW_LIMIT) {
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
                            continue
                        } else CollectState.log("次のページ 押せず「${next.text}」")
                    }
                    reason = "最後"
                    break
                }

                val how = if (svc.scrollForward()) "" else if (svc.swipeUpBlocking(0.8f)) "スワイプ" else "スクロール不可"
                if (how.isNotEmpty()) CollectState.log("スクロール $how")
                sleepUnlessStopped(WAIT_AFTER_SCROLL_MS)
            }
        } catch (t: Throwable) {
            reason = "エラー"
            CollectState.log("エラー\n" + android.util.Log.getStackTraceString(t))
        } finally {
            CollectState.log("停止 $reason")
            CollectState.finish()
            save(svc)
            CollectState.log(CollectState.summary())
            CollectState.log("終了")
            running = false
            svc.removeOverlay()
            svc.bringAppToFront()
        }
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
        if (text.isEmpty()) { CollectState.log("保存 0件"); return }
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
