package jp.urushihara.mercolledroid

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.2.0 裏の文字で集めた結果とログ。
 * v1.2.2：アプリが途中で落ちたり端末に止められたりしても結果とログを出し直せるよう、
 * 1件・1行ごとにアプリの中のファイル（files/collect/）にも書く（外へは送らない。次の収集開始で書き直す）。
 */
object CollectState {
    enum class Phase { IDLE, RUNNING, DONE }

    /** v1.2.17 cond＝区分（新品・中古・状態ランク）、high＝範囲の高い方、stock＝在庫数、id＝商品ID（お店のサイト） */
    class CItem(val name: String, val price: Int, val mark: String, val site: String, val word: String, val at: Long,
                val cond: String = "", val high: Int = 0, val stock: String = "", val id: String = "",
                /** v1.2.19 eBay：通貨・元の通貨のままの金額・送料・売れた日 */
                val currency: String = "", val amount: String = "", val ship: String = "", val soldDate: String = "",
                /** v1.2.23 eBay：分類（eBay のカテゴリ）・所在地 */
                val cat: String = "", val loc: String = "")

    /** v1.2.17 サイトごとの重複・除外の数（結果にサイトごとの件数を出す） */
    private val siteDup = LinkedHashMap<String, Int>()
    private val siteEx = LinkedHashMap<String, Int>()
    fun addSiteDup(site: String, n: Int) { if (n > 0) synchronized(this) { siteDup[site] = (siteDup[site] ?: 0) + n } }
    fun addSiteEx(site: String, n: Int) { if (n > 0) synchronized(this) { siteEx[site] = (siteEx[site] ?: 0) + n } }
    /** 収集したサイト（件数0でも結果に出す） */
    private val sitesRun = LinkedHashSet<String>()
    fun siteStarted(site: String) { synchronized(this) { sitesRun += site } }

    @Volatile var phase = Phase.IDLE
        private set
    @Volatile var site = ""
        private set
    @Volatile var word = ""
        private set
    @Volatile var startedAt = 0L
        private set
    @Volatile var endedAt = 0L
        private set
    @Volatile var dup = 0
    @Volatile var excluded = 0
    @Volatile var savedPath: String? = null
    /** 止まった理由（最後まで集めた／止めるを押した／スクロールが動かなかった／エラー…） */
    @Volatile var reason = ""
        private set
    /** エラーで止まった時の全文（画面のエラー欄に出す） */
    @Volatile var errorText: String? = null
    /** v1.2.10 今集めている回（販売中／売り切れ。1回だけの時は空） */
    @Volatile var stage = ""

    /** 結果画面を「閉じる」で閉じたか・ログを「隠す」で隠したか（開き直しても覚えておく） */
    @Volatile var resultClosed = false
        private set
    @Volatile var logHidden = false
        private set

    fun closeResult() { resultClosed = true; writeState(); changed() }
    fun hideLog() { logHidden = true; writeState(); changed() }
    fun showLog() { logHidden = false; writeState(); changed() }

    /** 表示を作り直すかどうかの目印（増えたら変わった） */
    @Volatile var version = 0
        private set

    private val items = ArrayList<CItem>()
    private val log = ArrayList<String>()

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() {
        version++
        main.post { listeners.toList().forEach { it() } }
    }

    private val timeFmt get() = SimpleDateFormat("HH:mm:ss", Locale.JAPAN)
    private val dateFmt get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN)

    // ---------- アプリの中のファイル ----------
    @Volatile private var dir: File? = null

    fun init(c: Context) {
        if (dir == null) dir = File(c.applicationContext.filesDir, "collect").apply { mkdirs() }
    }

    private fun f(name: String): File? = dir?.let { File(it, name) }

    private fun writeState() {
        try {
            val o = JSONObject()
                .put("phase", phase.name).put("site", site).put("word", word)
                .put("startedAt", startedAt).put("endedAt", endedAt)
                .put("dup", dup).put("excluded", excluded)
                .put("savedPath", savedPath ?: "").put("reason", reason).put("error", errorText ?: "")
                .put("resultClosed", resultClosed).put("logHidden", logHidden)
                .put("siteDup", JSONObject(synchronized(this) { HashMap(siteDup) } as Map<*, *>))
                .put("siteEx", JSONObject(synchronized(this) { HashMap(siteEx) } as Map<*, *>))
                .put("sitesRun", org.json.JSONArray(synchronized(this) { sitesRun.toList() }))
            f("state.json")?.writeText(o.toString())
        } catch (_: Throwable) {
        }
    }

    private fun appendFile(name: String, line: String) {
        try { f(name)?.appendText(line + "\n") } catch (_: Throwable) {}
    }

    private fun esc(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    /**
     * 前の収集の結果とログを読み直す（アプリが開き直された時）。
     * 収集中のまま終わっていなければ true（途中で落ちた・止められた）。
     */
    fun restoreIfNeeded(): Boolean = synchronized(this) {
        if (phase != Phase.IDLE) return false
        val st = f("state.json") ?: return false
        if (!st.exists()) return false
        try {
            val o = JSONObject(st.readText())
            site = o.optString("site"); word = o.optString("word")
            startedAt = o.optLong("startedAt"); endedAt = o.optLong("endedAt")
            dup = o.optInt("dup"); excluded = o.optInt("excluded")
            savedPath = o.optString("savedPath").ifEmpty { null }
            reason = o.optString("reason")
            errorText = o.optString("error").ifEmpty { null }
            resultClosed = o.optBoolean("resultClosed")
            logHidden = o.optBoolean("logHidden")
            items.clear(); log.clear()
            siteDup.clear(); siteEx.clear(); sitesRun.clear()
            o.optJSONObject("siteDup")?.let { j -> j.keys().forEach { k -> siteDup[k] = j.optInt(k) } }
            o.optJSONObject("siteEx")?.let { j -> j.keys().forEach { k -> siteEx[k] = j.optInt(k) } }
            o.optJSONArray("sitesRun")?.let { a -> for (i in 0 until a.length()) sitesRun += a.optString(i) }
            f("items.tsv")?.takeIf { it.exists() }?.readLines()?.forEach { l ->
                val p = l.split('\t')
                if (p.size >= 6) items += CItem(p[0], p[1].toIntOrNull() ?: 0, p[2], p[3], p[4], p[5].toLongOrNull() ?: 0,
                    p.getOrElse(6) { "" }, p.getOrNull(7)?.toIntOrNull() ?: 0, p.getOrElse(8) { "" }, p.getOrElse(9) { "" },
                    p.getOrElse(10) { "" }, p.getOrElse(11) { "" }, p.getOrElse(12) { "" }, p.getOrElse(13) { "" },
                    p.getOrElse(14) { "" }, p.getOrElse(15) { "" })
            }
            f("log.txt")?.takeIf { it.exists() }?.readLines()?.let { log += it }
            val wasRunning = o.optString("phase") == Phase.RUNNING.name
            // v1.2.37 途中で止まった時はエラー扱いなのでログを出す
            if (wasRunning) { resultClosed = false; logHidden = false }
            phase = Phase.DONE
            changed()
            return wasRunning
        } catch (_: Throwable) {
            return false
        }
    }

    // ---------- 収集 ----------
    fun begin(site: String, word: String) {
        synchronized(this) {
            items.clear(); log.clear()
            siteDup.clear(); siteEx.clear(); sitesRun.clear()
            try { f("items.tsv")?.delete(); f("log.txt")?.delete() } catch (_: Throwable) {}
        }
        this.site = site
        this.word = word
        dup = 0
        excluded = 0
        savedPath = null
        reason = ""
        errorText = null
        resultClosed = false
        // v1.2.37 普段はログを出さない（「ログを表示」で出す。エラーの時は自動で出す）
        logHidden = true
        startedAt = System.currentTimeMillis()
        endedAt = 0
        phase = Phase.RUNNING
        writeState()
        changed()
    }

    fun add(name: String, price: Int, mark: String, itemSite: String = "", cond: String = "", high: Int = 0, stock: String = "", id: String = "",
            currency: String = "", amount: String = "", ship: String = "", soldDate: String = "", cat: String = "", loc: String = "") {
        synchronized(this) {
            val it = CItem(name, price, mark, itemSite.ifEmpty { site }, word, System.currentTimeMillis(), cond, high, stock, id, currency, amount, ship, soldDate, cat, loc)
            items += it
            appendFile("items.tsv", "${esc(it.name)}\t${it.price}\t${it.mark}\t${it.site}\t${esc(it.word)}\t${it.at}\t${esc(it.cond)}\t${it.high}\t${esc(it.stock)}\t${esc(it.id)}\t${it.currency}\t${it.amount}\t${esc(it.ship)}\t${it.soldDate}\t${esc(it.cat)}\t${esc(it.loc)}")
        }
    }

    fun count(): Int = synchronized(this) { items.size }

    fun log(line: String) {
        val t = timeFmt.format(Date())
        synchronized(this) {
            line.split('\n').forEach { val l = "$t $it"; log += l; appendFile("log.txt", l) }
            writeState()
        }
        changed()
    }

    fun setReason(r: String) { reason = r; writeState() }

    fun finish() {
        if (endedAt == 0L) endedAt = System.currentTimeMillis()
        phase = Phase.DONE
        writeState()
        changed()
    }

    fun elapsedMs(): Long = when {
        startedAt == 0L -> 0
        endedAt > 0 -> endedAt - startedAt
        else -> System.currentTimeMillis() - startedAt
    }

    fun perMinute(): Double {
        val ms = elapsedMs()
        return if (ms <= 0) 0.0 else count() * 60000.0 / ms
    }

    /** 新規12件(通常8 売切3 オク1) 重複3件 除外2件 3分12秒 45.0件/分 */
    fun summary(): String {
        val parts = synchronized(this) {
            val onSale = items.count { it.mark.startsWith("販売中") }
            val sold = items.count { "売り切れ" in it.mark }
            val raku = items.count { "落札" in it.mark }
            val other = items.count { it.mark.isEmpty() }
            val auc = items.count { "オークション" in it.mark }
            listOfNotNull(
                if (onSale > 0 || sold > 0) "販売中${onSale}件" else null,
                if (onSale > 0 || sold > 0) "売り切れ${sold}件" else null,
                if (raku > 0) "落札${raku}件" else null,
                if (other > 0) "印なし${other}件" else null,
                if (auc > 0) "うちオークション${auc}件" else null,
            ).joinToString(" ")
        }
        return "新規${count()}件($parts) 重複${dup}件 除外${excluded}件 ${CaptureState.duration(elapsedMs())} ${"%.1f".format(perMinute())}件/分" + siteLines()
    }

    /** v1.2.17 サイトごとの 新規・販売中・売り切れ・重複・除外（2サイト以上か、お店のサイトの時） */
    private fun siteLines(): String = synchronized(this) {
        val sites = LinkedHashSet<String>()
        sites += sitesRun
        items.forEach { sites += it.site }
        val shop = Site.SHOPS.any { it.label in sites }
        if (sites.size < 2 && !shop) return ""
        sites.joinToString("") { st ->
            val l = items.filter { it.site == st }
            "\n$st 新規${l.size} 販売中${l.count { it.mark.startsWith("販売中") }} 売り切れ${l.count { "売り切れ" in it.mark }}" +
                (l.count { "落札" in it.mark }.takeIf { it > 0 }?.let { " 落札$it" } ?: "") +
                " 重複${siteDup[st] ?: 0} 除外${siteEx[st] ?: 0}"
        }
    }

    private fun markLabel(m: String) = m.ifEmpty { "通常" }

    /** 画面に出す一覧（商品名 / 値段 / 通常・売り切れ・オークション・落札 / サイト / 検索ワード） */
    fun listText(): String = synchronized(this) {
        items.joinToString("\n") {
            (if (it.currency.isNotEmpty()) "${it.name} / ${it.currency} ${it.amount}${if (it.high > 0) "〜" + it.high else ""}${if (it.ship.isNotEmpty()) " 送料" + it.ship else ""}${if (it.soldDate.isNotEmpty()) " 売れた日" + it.soldDate else ""} / ${markLabel(it.mark)}"
            else "${it.name} / ¥${"%,d".format(it.price)}${if (it.high > 0) "〜¥" + "%,d".format(it.high) else ""} / ${markLabel(it.mark)}") +
                "${if (it.cond.isNotEmpty()) " / " + it.cond else ""}${if (it.stock.isNotEmpty()) " / 在庫" + it.stock else ""} / ${it.site} / ${it.word}"
        }
    }

    /**
     * 1件1行・タブ区切り（商品名、値段、売り切れ、サイト、検索ワード、日時）。コピーとファイル保存で同じ。
     * v1.2.17 後ろに 区分、高い値段（範囲の時）、在庫、商品ID を足した（前の6列は今までどおり）
     * v1.2.19 さらに後ろに 通貨、元の通貨のままの金額、送料、売れた日（eBay。他のサイトは空）
     */
    fun tsv(): String = synchronized(this) {
        items.joinToString("") {
            "${esc(it.name)}\t${it.price}\t${markLabel(it.mark)}\t${it.site}\t${esc(it.word)}\t${dateFmt.format(Date(it.at))}" +
                "\t${esc(it.cond)}\t${if (it.high > 0) it.high.toString() else ""}\t${esc(it.stock)}\t${esc(it.id)}" +
                "\t${it.currency}\t${it.amount}\t${esc(it.ship)}\t${it.soldDate}\t${esc(it.cat)}\t${esc(it.loc)}\n"
        }
    }

    /**
     * v1.2.23 eBay のまとめ（データ蔵に渡す用）。2つの表をタブ区切りで：
     *  1) 分類ごと：分類、通貨、売れた数、販売中の数、売れた値段の中央値・最安・最高
     *  2) よく売れている物：商品名の頭の5語が同じ物をまとめ、売れた数の多い順（2件以上）。分類、通貨、売れた数、中央値・最安・最高、例の商品名
     * 値段は元の通貨のまま（通貨ごとに分ける）。円換算はデータ蔵
     */
    fun ebaySummary(): String = synchronized(this) {
        val eb = items.filter { it.site == "eBay" && it.currency.isNotEmpty() }
        if (eb.isEmpty()) return ""
        fun num(x: CItem) = x.amount.toDoubleOrNull() ?: x.price.toDouble()
        fun med(l: List<Double>): Double { val s = l.sorted(); return if (s.isEmpty()) 0.0 else if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }
        fun f(d: Double) = if (d == Math.floor(d)) d.toLong().toString() else "%.2f".format(Locale.US, d)
        val sb = StringBuilder()
        sb.append("# 分類ごと\n分類\t通貨\t売れた数\t販売中の数\t売れた値段の中央値\t最安\t最高\n")
        eb.groupBy { it.cat to it.currency }.entries.sortedByDescending { e -> e.value.count { "売り切れ" in it.mark } }.forEach { (k, l) ->
            val sold = l.filter { "売り切れ" in it.mark }.map(::num)
            sb.append("${esc(k.first)}\t${k.second}\t${sold.size}\t${l.count { it.mark.startsWith("販売中") }}\t${f(med(sold))}\t${f(sold.minOrNull() ?: 0.0)}\t${f(sold.maxOrNull() ?: 0.0)}\n")
        }
        sb.append("\n# よく売れている物（商品名の頭の5語が同じ物、売れた数2件以上）\n分類\t通貨\t売れた数\t中央値\t最安\t最高\t例の商品名\n")
        fun head5(n: String) = n.lowercase(Locale.US).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().split(' ').filter { it.isNotEmpty() }.take(5).joinToString(" ")
        eb.filter { "売り切れ" in it.mark }.groupBy { Triple(it.cat, it.currency, head5(it.name)) }.filter { it.value.size >= 2 }
            .entries.sortedByDescending { it.value.size }.take(300).forEach { (k, l) ->
                val p = l.map(::num)
                sb.append("${esc(k.first)}\t${k.second}\t${l.size}\t${f(med(p))}\t${f(p.min())}\t${f(p.max())}\t${esc(l.first().name)}\n")
            }
        sb.toString()
    }

    fun logText(): String = synchronized(this) { log.joinToString("\n") }

    fun hasLog(): Boolean = synchronized(this) { log.isNotEmpty() }
}
