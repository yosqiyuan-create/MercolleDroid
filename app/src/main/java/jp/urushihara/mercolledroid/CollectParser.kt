package jp.urushihara.mercolledroid

import java.text.Normalizer

/**
 * v1.2.0 裏の文字で収集する：画面の裏の文字（ユーザー補助で読める文字）から商品を1件ずつ取り出す。
 * Android に頼らない（パソコンで模型データを流して確かめられるように）。
 */

/** 読めた文字1つ（v1.1.7 のダンプの1行と同じ中身） */
class RNode(
    val kind: String,          // 表示文字・説明文・ヒント・状態 など
    val text: String,
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val press: String,         // 押せる・長押し可・押せる部品の中・押せない
    val visible: Boolean,
    val cls: String,
    val id: String,
    /** 一番近い「押せる」部品（自分を含む）の番号。0＝無し。同じ番号の文字は同じ商品カード */
    val card: Int,
    /** 窓の番号（ダンプの見出し用） */
    val window: Int,
    /** 元の部品（押す時に使う。パソコンの確認では null） */
    val ref: Any? = null,
    /** v1.2.20 一番近いリンクの行き先（Chrome の Web 版だけ。無ければ空） */
    val url: String = "",
)

enum class Site(val label: String) {
    MERCARI("メルカリ"), YFLEA("ヤフーフリマ"), RAKUMA("ラクマ"), YAUCTION("ヤフオク"),
    // v1.2.17 お店のサイト（Chrome の Web 版）。販売中と売り切れ（品切れ・在庫なし）が1つの一覧に混ざる
    SURUGAYA("駿河屋"), BOOKOFF("ブックオフ"), HARDOFF("ハードオフ"), NETOFF("ネットオフ"),
    IOSYS("イオシス"), SOFMAP("ソフマップ中古"), GEO("ゲオモバイル"),
    // v1.2.19 eBay（日本から出品された物。売れた物と販売中を別々に）
    EBAY("eBay"),
    OTHER("その他");

    /** v1.2.17 お店のサイト（読み方が違う） */
    val shop: Boolean get() = this in SHOPS

    /** 「次のページ」を押して続けるサイト（ソフマップはスクロールで続きが出る） */
    val paged: Boolean get() = this == MERCARI || this == YFLEA || this == RAKUMA || this == YAUCTION || (shop && this != SOFMAP)

    companion object {
        val SHOPS = listOf(SURUGAYA, BOOKOFF, HARDOFF, NETOFF, IOSYS, SOFMAP, GEO, EBAY)

        fun of(url: String?, pkg: String?): Site {
            val u = (url ?: "").lowercase()
            return when {
                "mercari.com" in u -> MERCARI
                "paypayfleamarket" in u -> YFLEA
                "fril.jp" in u || "rakuma" in u -> RAKUMA
                "auctions.yahoo.co.jp" in u -> YAUCTION
                "suruga-ya.jp" in u -> SURUGAYA
                "bookoff.co.jp" in u -> BOOKOFF
                "hardoff.co.jp" in u -> HARDOFF
                "netoff.co.jp" in u -> NETOFF
                "iosys.co.jp" in u -> IOSYS
                "sofmap.com" in u -> SOFMAP
                "geo-online.co.jp" in u -> GEO
                "ebay." in u -> EBAY
                pkg == "com.kouzoh.mercari" -> MERCARI
                pkg == "jp.co.yahoo.android.paypayfleamarket" -> YFLEA
                pkg == "jp.co.fablic.fril" -> RAKUMA
                pkg == "jp.co.yahoo.android.yauction" -> YAUCTION
                else -> OTHER
            }
        }
    }
}

/** site：空＝開いたサイトのまま。ヤフオク落札相場のヤフーフリマ分は「ヤフオク(ヤフーフリマ)」 */
/** v1.2.17 cond＝区分（新品・中古・状態ランク等）、high＝値段が範囲の時の高い方、stock＝在庫数、id＝商品ID（お店のサイトだけ） */
class Item(val name: String, val price: Int, val mark: String, val site: String = "",
           val cond: String = "", val high: Int = 0, val stock: String = "", val id: String = "",
           /** v1.2.19 eBay：通貨（USD・JPY 等）、元の通貨のままの金額（"123.45"）、送料（"+$20.00"・"Free"）、売れた日（yyyy-MM-dd） */
           val currency: String = "", val amount: String = "", val ship: String = "", val soldDate: String = "",
           /** v1.2.20 eBay：商品の所在地（「from Japan」等。無ければ空） */
           val loc: String = "",
           /** v1.2.24 eBay：「New Listing」（新しく出た物）の印 */
           val newListing: Boolean = false,
           /** v1.2.34 eBay：出品からの分数（「5分前に出品」→5、「3時間前に出品」→180、「2日前に出品」→2880）。読めなければ -1 */
           val ageMin: Int = -1) {
    /**
     * 同じ物の目印。v1.2.20 eBay は商品IDだけ（売れた日が違っても同じ商品IDは同じ物）。
     * 商品IDが読めない時だけ 商品名＋金額＋売れた日
     */
    val key: String get() = if (currency.isNotEmpty()) (if (id.isNotEmpty()) "id:$id" else norm(name) + "\t" + amount + "\t" + soldDate)
        else norm(name) + "\t" + price
}

class ParsedRead(
    val items: List<Item>,
    /** 値段らしい数字がある商品カード（押せる部品）の数。取出の数と比べる用 */
    val cards: Int,
    /** 値段らしい数字があるのに商品を取り出せなかったカードの文字（ログで確かめる用） */
    val missed: List<String>,
    /** v1.2.4 画面の中の「売り切れ」表示の数（カード単位）と、そのうち商品カードの外にあった数 */
    val soldShown: Int = 0,
    val soldOutside: Int = 0,
    /** 「売り切れ」表示があるのに売り切れの印が付かなかったカードの文字（確かめる用） */
    val soldMissed: List<String> = emptyList(),
    /** v1.2.6 商品カードの文字の例（最初の読みでログに出し、画面の文字の形を確かめる用） */
    val samples: List<String> = emptyList(),
    /** 除外した物（ヤフーフリマのヤフオク差し込み、ヤフオクの製品カタログ欄など）。重複を除くための鍵 */
    val excluded: List<String>,
    /** 件数表示など（ログに出す） */
    val notes: List<String>,
)

fun norm(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFKC).replace(Regex("\\s+"), " ").trim().lowercase()

object CollectParser {

    private val PRICE = Regex("(現在\\s*)?[¥￥]\\s?([0-9][0-9,]*)|(現在\\s*)?([0-9][0-9,]*)\\s?円(\\s*[〜～~])?")
    internal val COUNT_NOTE = Regex("約?\\s?[0-9][0-9,]*\\s?件中|[0-9][0-9,]*\\s?件(の|が)?(検索結果|見つかりました|ヒット)")
    private val SUMMARY = Regex("落札相場|(最安|平均|最高)(値|価格|落札価格)?\\s*[:：]?\\s*[¥￥]?\\s?[0-9]|^(最安|平均|最高)(値|価格)?$")
    private val YFLEA_IN_AUCTION = Regex("ヤフーフリマ|PayPayフリマ|Yahoo!フリマ")
    private val SOLD = Regex("売り切れ|売切|SOLD|[Ss]old")
    /** 値段と間違えない行（送料・開始価格・即決・ポイント等） */
    private val NOT_PRICE = Regex("送料|開始|即決|ポイント|%|％|入札|残り|還元|クーポン|最大|あと|OFF|off|割引|値下げ|円引")
    /** 商品名にしない行 */
    private val NOT_NAME = Regex(
        "^(いいね！?|いいね\\s?[0-9]+|[0-9]+\\s?いいね|SOLD|sold|売り切れ|売切|送料込み?|送料無料|送料別|PR|広告|新着|値下げ|" +
            "オークション|入札.*|落札(価格|日|日時)?.*|開始(価格)?|即決(価格)?|現在(価格)?|価格|送料.*|終了.*|あなたのお探しの製品|商品の画像|画像|もっと見る|すべて見る|次へ|前へ|次のページ|" +
            "絞り込み|並び替え|おすすめ順|新しい順|検索|戻る|メニュー|ホーム|お気に入り|" +
            "[0-9]+件出品中|[0-9,]+\\s?件中.*|約.*件中.*|最大.*|.*ポイント.*|.*%.*|.*対象|.*カウントダウン.*|残り.*|[0-9:/ 　.-]+)$"
    )
    private val CUT_TAIL = Regex("\\s*(いいね！?|最大[0-9]+%|[0-9]+\\s?[%％]\\s?対象|[0-9]*\\s?カウントダウン|ボーナス対象|送料|PayPay|ポイント|残り|入札).*$")

    /** v1.2.8 広告・案内（商品ではない） */
    internal val AD = Regex("(^|\\s|\\|)(PR|広告|スポンサー|Sponsored|AD)(\\s|\\||$)")
    internal val BANNER = Regex("アプリをダウンロード|アプリで開く|アプリで見る|アプリなら|アプリをインストール|インストールする|ダウンロードする")
    /** ヤフーフリマの中のヤフオクの差し込み（入札中の値段で、売れた値段ではない） */
    private val AUCTION_IN_FLEA = Regex("ヤフオク|Yahoo!オークション|オークション|入札|残り\\s?[0-9]+\\s?(日|時間|分)")
    /** おすすめ等、検索結果ではない商品の列の見出し。この後の商品カードは次の検索結果の見出しまで除外 */
    internal val RECO_HEAD = Regex("^((あなたへの|こちらも|その他の|ほかの)?おすすめ(の)?(商品|アイテム)?|最近(見た|チェックした|閲覧した)(商品|アイテム)?|閲覧履歴|この商品を見た人.*|この商品をチェックした人.*|関連(する)?(商品|アイテム)|人気の(商品|アイテム).*|PR商品|注目の(商品|アイテム).*|ピックアップ.*)$")
    internal val RESULT_HEAD = Regex("検索結果|件中|並び替え|並べ替え|絞り込み|おすすめ順|新着順|新しい順|安い順|高い順|次のページ|次へ")

    /** 商品の URL から商品ID（メルカリ /item/m123…・/shops/product/…、ラクマ item.fril.jp/英数字）。読めなければ URL のまま */
    fun itemId(url: String): String =
        Regex("/item/(m[0-9]+)|/shops/product/([A-Za-z0-9]+)|item\\.fril\\.jp/([A-Za-z0-9]+)").find(url)?.let { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } } ?: url

    fun price(s: String): Int? = s.replace(",", "").toIntOrNull()

    private val INVISIBLE = Regex("[\\u00AD\\u034F\\u061C\\u115F\\u1160\\u17B4\\u17B5\\u180E\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFE00-\\uFE0F\\uFEFF]")
    private val ODD_SPACE = Regex("[\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\t\\r\\n]+")
    /** 「10%OFF」等の割引表示（値段の前に付く。値段でも商品名でもない） */
    private val DISCOUNT = Regex("[0-9]+\\s?[%％]\\s?(OFF|Off|off|ＯＦＦ|オフ|引き?)")

    /**
     * v1.2.6 読んだ文字を整える：目に見えない文字（メルカリのアプリは「￥」と数字の間等に入る）を取り、
     * 変わった空白をふつうの空白に、「10%OFF」を落とす
     */
    fun clean(raw: String): String =
        raw.replace(INVISIBLE, "").replace(ODD_SPACE, " ").replace(DISCOUNT, " ").replace(Regex(" {2,}"), " ").trim()

    fun parse(nodes: List<RNode>, site: Site, closed: Boolean): ParsedRead {
        if (site.shop) return ShopParser.parse(nodes, site)
        val items = ArrayList<Item>()
        val excluded = ArrayList<String>()
        val notes = LinkedHashSet<String>()

        // 商品カードごと（押せる部品ごと）にまとめる。押せる部品の外の文字は1つずつ
        val groups = LinkedHashMap<String, MutableList<String>>()
        val groupUrl = HashMap<String, String>()
        var solo = 0
        for (n in nodes) {
            if (n.kind == "ヒント") continue
            val t = clean(n.text)
            if (t.isEmpty()) continue
            COUNT_NOTE.find(t)?.let { notes += it.value.trim() }
            val g = if (n.card != 0) "c${n.card}" else "s${solo++}"
            val list = groups.getOrPut(g) { ArrayList() }
            if (n.url.isNotEmpty() && groupUrl[g] == null) groupUrl[g] = n.url
            if (t !in list) list += t
        }

        var cards = 0
        val missed = ArrayList<String>()
        var inReco = false
        for ((g, raw) in groups) {
            val strs = mergeYen(raw, site)
            val i0 = items.size
            val e0 = excluded.size
            val joined0 = strs.joinToString(" ")
            val priced = PRICE.containsMatchIn(joined0) || BARE_IN.containsMatchIn(joined0)
            if (!g.startsWith("c")) {
                // 押せない見出し：おすすめ等の列の始まり・検索結果の見出し
                if (RECO_HEAD.matches(joined0)) inReco = true
                else if (RESULT_HEAD.containsMatchIn(joined0)) inReco = false
            }
            // v1.2.8 広告・アプリの案内・おすすめの列・ヤフーフリマの中のヤフオクは商品として取らない（除外に数える）
            when {
                priced && BANNER.containsMatchIn(joined0) -> excluded += "banner\t" + norm(joined0)
                priced && AD.containsMatchIn(joined0) -> excluded += "ad\t" + norm(joined0)
                priced && inReco && g.startsWith("c") -> excluded += "reco\t" + norm(joined0)
                priced && site == Site.YFLEA && AUCTION_IN_FLEA.containsMatchIn(joined0) -> excluded += "auction\t" + norm(joined0)
                else -> parseGroup(strs, site, closed, items, excluded)
            }
            // v1.2.21 Chrome の Web 版：カードのリンクの行き先（商品の URL）を商品IDとして付ける
            if (items.size > i0) {
                val gu = groupUrl[g]
                if (!gu.isNullOrEmpty()) for (k in i0 until items.size) { val x = items[k]; if (x.id.isEmpty()) items[k] = Item(x.name, x.price, x.mark, x.site, x.cond, x.high, x.stock, itemId(gu)) }
            }
            if (g.startsWith("c")) {
                val joined = strs.joinToString(" ")
                if (PRICE.containsMatchIn(joined) || BARE_IN.containsMatchIn(joined)) {
                    cards++
                    if (items.size == i0 && excluded.size == e0) missed += joined
                }
            }
        }
        // v1.2.4 売り切れ表示の数（カードごとに1つ）。カードの外にある物は別に数える
        var soldShown = 0
        var soldOutside = 0
        val soldMissed = ArrayList<String>()
        for ((g, raw) in groups) {
            if (raw.none { SOLD.containsMatchIn(it) }) continue
            soldShown++
            if (!g.startsWith("c")) { soldOutside++; continue }
        }
        // 売り切れ表示のあるカードなのに、取り出した商品に売り切れの印が無い物
        val soldItems = items.count { "売り切れ" in it.mark }
        if (soldShown - soldOutside > soldItems) {
            for ((g, raw) in groups) {
                if (!g.startsWith("c") || raw.none { SOLD.containsMatchIn(it) }) continue
                val j = raw.joinToString(" ")
                val nm = items.firstOrNull { norm(j).contains(norm(it.name)) }
                if (nm == null || "売り切れ" !in nm.mark) soldMissed += j
            }
        }
        return ParsedRead(items, cards, missed, excluded = excluded, notes = notes.toList(), soldShown = soldShown, soldOutside = soldOutside, soldMissed = soldMissed,
            samples = groups.filterKeys { it.startsWith("c") }.values.map { it.joinToString(" | ") }
                .filter { PRICE.containsMatchIn(it) || BARE_IN.containsMatchIn(it) }.take(5))
    }

    private val BARE = Regex("^[0-9]{1,3}(,[0-9]{3})+$")
    private val BARE_IN = Regex("[0-9]{1,3}(,[0-9]{3})+")

    /**
     * 「¥」と「4,800」が別々の文字になっている時はつなげる（間に1つ挟まっていてもよい）。
     * メルカリで値段が「4,800」だけ（¥ が画面の飾りで文字に無い）の時は、そのカードに他の値段が無ければ値段と見る（v1.2.1）
     */
    private fun mergeYen(raw: List<String>, site: Site): List<String> {
        val out = ArrayList<String>()
        val used = HashSet<Int>()
        for (i in raw.indices) {
            if (i in used) continue
            val s = raw[i]
            if (s == "¥" || s == "￥") {
                val j = (i + 1..minOf(i + 2, raw.size - 1)).firstOrNull { it !in used && raw[it].matches(Regex("[0-9][0-9,]*")) }
                if (j != null) { used += j; out += "¥" + raw[j]; continue }
            }
            out += s
        }
        if (site == Site.MERCARI && out.none { PRICE.containsMatchIn(it) }) {
            val k = out.indexOfFirst { BARE.matches(it.trim()) }
            if (k >= 0) out[k] = "¥" + out[k].trim()
        }
        return out
    }

    private class P(val str: Int, val start: Int, val end: Int, val value: Int, val current: Boolean, val tilde: Boolean, val skip: Boolean, val rakusatsu: Boolean)

    private fun parseGroup(strs: List<String>, site: Site, closed: Boolean, items: MutableList<Item>, excluded: MutableList<String>) {
        val prices = ArrayList<P>()
        strs.forEachIndexed { si, s ->
            for (m in PRICE.findAll(s)) {
                val yen = m.groups[2]?.value ?: m.groups[4]?.value ?: continue
                val v = price(yen) ?: continue
                if (v <= 0) continue
                val current = m.groups[1] != null || m.groups[3] != null || s.trimStart().startsWith("現在")
                val tilde = m.groups[5] != null
                // 値段の前の短い見出し（「送料 700円」「開始価格 1円」）で値段かどうかを決める
                val before = s.substring(0, m.range.first)
                val head = before.takeLast(8)
                // 見出しが別の文字になっている時（「開始」「1,000円」）は1つ前の文字を見る
                val label = if (before.isBlank()) strs.getOrNull(si - 1)?.takeIf { it.length <= 10 && it.none { c -> c.isDigit() } } ?: "" else ""
                val skip = NOT_PRICE.containsMatchIn(head) || (before.length <= 8 && NOT_PRICE.containsMatchIn(before)) ||
                    NOT_PRICE.containsMatchIn(label) || NOT_PRICE.containsMatchIn(s.substring(m.range.last + 1).take(4))
                val raku = ("落札" in head || "落札" in before.takeLast(12) || "落札" in label) && "開始" !in head && "開始" !in label
                prices += P(si, m.range.first, m.range.last + 1, v, current, tilde, skip, raku)
            }
        }
        if (prices.isEmpty()) return
        val joined = strs.joinToString(" ")
        val sold = SOLD.containsMatchIn(joined)

        // ---- 除外 ----
        if (site == Site.YAUCTION && (prices.any { it.tilde } || Regex("[0-9]+\\s?件出品中").containsMatchIn(joined))) {
            excluded += "catalog\t" + norm(joined); return
        }
        // ヤフオク落札相場の上のまとめ（180日間の落札相場・最安・平均・最高）は商品ではない
        if (site == Site.YAUCTION && SUMMARY.containsMatchIn(joined)) {
            excluded += "summary\t" + norm(joined); return
        }

        val good = prices.filter { !it.skip }
        if (good.isEmpty()) return

        // 1つのカードに値段が2つ以上・商品名らしい行も2つ以上 → カードの区切りが取れていないので、上から順に組にする
        val names = strs.indices.filter { nameOf(strs[it]) != null && prices.none { p -> p.str == it } }
        val distinctGood = good.map { it.str }.distinct()
        if (distinctGood.size >= 2 && names.size >= 2 && site != Site.YAUCTION) {
            var lastName: String? = null
            strs.forEachIndexed { si, s ->
                val ps = good.filter { it.str == si }
                if (ps.isEmpty()) { nameOf(s)?.let { lastName = it }; return@forEachIndexed }
                val p = ps.last()
                val inline = nameOf(s.substring(0, p.start))
                val nm = inline ?: lastName
                if (nm != null) add(nm, p, s, site, closed, SOLD.containsMatchIn(s), items, excluded)
                lastName = null
            }
            return
        }

        // 1件として読む
        val p = when {
            // 落札相場は「落札◯円」だけ（「開始◯円」は NOT_PRICE で外してある）
            site == Site.YAUCTION && closed -> good.firstOrNull { it.rakusatsu } ?: good.firstOrNull { !it.current } ?: good.first()
            site == Site.YAUCTION -> good.firstOrNull { it.current } ?: good.first()
            // ヤフーフリマは1行の末尾の値段
            else -> good.last()
        }
        val s = strs[p.str]
        if (p.current && site == Site.YFLEA) { excluded += "auction\t" + norm(joined); return }
        val inline = nameOf(s.substring(0, p.start))
        val nm = inline ?: strs.indices.filter { it != p.str }.mapNotNull { nameOf(strs[it]) }.maxByOrNull { it.length } ?: return
        val siteLabel = if (site == Site.YAUCTION && YFLEA_IN_AUCTION.containsMatchIn(joined)) "ヤフオク(ヤフーフリマ)" else ""
        add(nm, p, s, site, closed, sold, items, excluded, siteLabel)
    }

    private fun add(name: String, p: P, s: String, site: Site, closed: Boolean, sold: Boolean, items: MutableList<Item>, excluded: MutableList<String>, siteLabel: String = "") {
        if (p.current && site == Site.YFLEA) { excluded += "auction\t" + norm(name) + "\t" + p.value; return }
        val marks = ArrayList<String>()
        if (site == Site.YAUCTION && closed) marks += "落札"
        else if (sold) marks += "売り切れ"
        if (p.current && site == Site.MERCARI) marks += "オークション"
        items += Item(name, p.value, marks.joinToString("・"), siteLabel)
    }

    /** 商品名にできる文字なら整えて返す */
    fun nameOf(raw: String): String? {
        var s = raw.replace(Regex("[\\r\\n]+"), " ").trim()
        // メルカリ Web 版の「◯◯の画像 売り切れ」等の飾りを外す（v1.2.1）
        s = s.replace(Regex("の?(サムネイル|画像)(画像)?"), " ").replace(Regex("(商品)?画像$"), "")
        // v1.2.4 名前の後ろに付いた値段（「◯◯のサムネイル ¥5,999」）から後ろは落とす。値段は値段の欄にある
        PRICE.find(s)?.let { m -> if (m.range.first > 0) s = s.substring(0, m.range.first) }
        s = s.replace(Regex("売り切れ|SOLD OUT|SOLD|sold"), " ").replace(Regex("\\s+"), " ").trim()
        s = s.replace(CUT_TAIL, "").trim()
        s = s.trim(' ', '　', '|', '｜', '/', '・', ',', '、')
        if (s.length < 3) return null
        if (NOT_NAME.matches(s)) return null
        if (PRICE.matches(s)) return null
        if (s.all { it.isDigit() || it in ",.:/ -¥￥円" }) return null
        return s
    }
}
