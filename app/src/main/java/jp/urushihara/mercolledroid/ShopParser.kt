package jp.urushihara.mercolledroid

/**
 * v1.2.17 お店のサイト（駿河屋・ブックオフ・ハードオフ・ネットオフ・イオシス・ソフマップ・ゲオ）の取り出し。
 * Chrome の Web 版は商品カード全体が1つのリンクとは限らない（商品名だけがリンクで値段は外、等）ので、
 * 画面の上から順に読み、「リンクの中の長い文字＝商品名」→ その後の値段・在庫・区分を同じ商品に付ける。
 * 値段が出た後に次の商品名が出たら、前の商品を締める。
 * Android に頼らない（パソコンで模型データを流して確かめられるように）。
 */
object ShopParser {
    /** 値段（¥1,980 / 1,980円）。「～ ¥2,980」の範囲も取る */
    private val PRICE = Regex("[¥￥]\\s?([0-9][0-9,]*)|([0-9][0-9,]*)\\s?円")
    private val RANGE = Regex("[¥￥]?\\s?([0-9][0-9,]*)\\s?円?\\s?[〜～~\\-－]\\s?[¥￥]?\\s?([0-9][0-9,]*)\\s?円?")
    /** 値段の前に付いていたら値段に数えない物（定価・送料・ポイント等。定価の併記は取らない） */
    private val NOT_PRICE_HEAD = Regex("定価|参考|希望小売|メーカー|送料|ポイント|pt|還元|割引|OFF|引き|クーポン|手数料|以上|税抜|下取|買取")
    /** 売り切れ（品切れ・在庫なし・販売終了・入荷メール＆予約・限定数終了） */
    val SOLD = Regex("品切れ|品切|在庫なし|在庫切れ|在庫がありません|売り切れ|売切|SOLD\\s?OUT|Sold\\s?out|販売終了|販売を終了|入荷メール|再入荷|入荷待ち|限定数終了|取り扱い終了|取扱終了|お取り寄せ不可")
    /** 販売中の印（あれば販売中に倒す） */
    private val ON_SALE = Regex("在庫あり|残り\\s?[0-9]+\\s?点|カートに入れる|カートへ")
    /** 区分（新品・中古・状態ランク等） */
    private val COND = Regex("(新品|未使用品?|中古|マケプレ|ジャンク|訳あり)\\s?([A-ZＡ-Ｚ][+＋\\-]?)?(ランク)?|(状態|ランク|コンディション)\\s?[:：]?\\s?([A-ZＡ-Ｚ][+＋\\-]?|[SＳ])|^([A-DＡ-ＤSＳ][+＋\\-]?)\\s?ランク$|^([SＳA-DＡ-Ｄ][+＋\\-]?)$")
    private val STOCK = Regex("(総在庫数|在庫数|在庫)\\s?[:：]?\\s?([0-9,]+)\\s?(点|個|台)?|残り\\s?([0-9]+)\\s?点")
    private val ID = Regex("(管理番号|商品番号|商品コード|商品ID|アイテム番号|JANコード|JAN|SKU)\\s?[:：#]?\\s?([0-9A-Za-z][0-9A-Za-z\\-_]{3,})")
    /** 商品名にしないリンク（画面の案内・並び替え・ページ番号等） */
    private val NAV = Regex(
        "ログイン|会員登録|新規登録|マイページ|カート|ヘルプ|お問い合わせ|よくある質問|ご利用ガイド|トップ|ホーム|カテゴリ|メニュー|" +
            "並び替え|並べ替え|絞り込|表示件数|前へ|次へ|次のページ|前のページ|もっと見る|すべて見る|一覧|検索|閉じる|戻る|" +
            "お気に入り|ほしい物|ほしいもの|入荷メール|予約|店舗|送料|キャンペーン|クーポン|ポイント|アプリ|ランキング|特集|新着|おすすめ|" +
            "買取|売る|中古商品$|新品商品$|すべての商品|在庫あり|在庫なし|品切れ|画像|ページトップ|会社概要|利用規約|プライバシー"
    )

    private class Cur {
        var name = ""
        var nameIsLink = false
        val prices = ArrayList<Triple<String, Int, Int>>()   // 区分, 値段, 高い方（範囲でなければ0）
        var soldAll = false
        val soldConds = HashSet<String>()
        var onSale = false
        var cond = ""
        var stock = ""
        var id = ""
        var ad = false
        var banner = false
        val texts = ArrayList<String>()
    }

    fun parse(nodes: List<RNode>, site: Site): ParsedRead {
        if (site == Site.EBAY) return EbayParser.parse(nodes)
        val items = ArrayList<Item>()
        val excluded = ArrayList<String>()
        val notes = LinkedHashSet<String>()
        val missed = ArrayList<String>()
        val samples = ArrayList<String>()
        var cards = 0
        var soldShown = 0
        var soldNoPrice = 0
        var inReco = false
        var cur = Cur()
        var pendingCond = ""
        var lastText = ""

        fun flush() {
            val c = cur
            cur = Cur()
            if (c.prices.isEmpty()) {
                if (c.name.isNotEmpty() && c.soldAll) soldNoPrice++
                return
            }
            cards++
            val joined = c.texts.joinToString(" | ")
            if (samples.size < 5) samples += joined
            val key = norm(c.name.ifEmpty { joined })
            when {
                c.name.isEmpty() && (c.ad || c.banner) -> { excluded += (if (c.ad) "ad\t" else "banner\t") + key; return }
                c.name.isEmpty() -> { missed += joined; return }
                c.banner -> { excluded += "banner\t$key"; return }
                c.ad -> { excluded += "ad\t$key"; return }
                inReco -> { excluded += "reco\t$key"; return }
            }
            // 区分の付いた値段がある時（駿河屋の「中古：￥」「新品：￥」）は区分ごとに1件。無ければ一番安い値段（取り消し線の元値を取らない）
            val labeled = c.prices.filter { it.first.isNotEmpty() }
            val use = if (labeled.isNotEmpty()) labeled.distinctBy { it.first + it.second }
            else listOf(c.prices.firstOrNull { it.third > 0 } ?: c.prices.minByOrNull { it.second }!!)
            var anySold = false
            for ((cd, v, hi) in use) {
                val condText = cd.ifEmpty { c.cond }
                val sold = c.soldAll || (cd.isNotEmpty() && c.soldConds.any { cd.startsWith(it) || it.startsWith(cd) })
                if (sold) anySold = true
                items += Item(c.name, v, if (sold) "売り切れ" else "", "", condText, hi, c.stock, c.id)
            }
            if (anySold) soldShown++
        }

        for (n in nodes) {
            if (n.kind == "ヒント") continue
            val t = CollectParser.clean(n.text)
            if (t.isEmpty() || t == lastText) continue
            lastText = t
            CollectParser.COUNT_NOTE.find(t)?.let { notes += it.value.trim() }
            val link = n.press != "押せない"
            // おすすめ等の列の見出し（この後は次の検索結果の見出しまで除外）
            if (!link && t.length <= 30 && CollectParser.RECO_HEAD.matches(t)) { flush(); inReco = true; continue }
            if (!link && t.length <= 30 && CollectParser.RESULT_HEAD.containsMatchIn(t) && inReco) { flush(); inReco = false; continue }

            // 値段
            val ps = prices(t)
            if (ps.isNotEmpty()) {
                // 「商品名 ￥1,980」の1行（前の商品に値段が付いていれば、前の商品を締めて新しい商品）
                val m = PRICE.find(t)
                val inline = if (m != null && m.range.first > 0) CollectParser.nameOf(t.substring(0, m.range.first))?.takeIf { it.length >= 5 && !NAV.containsMatchIn(it) } else null
                if (inline != null && cur.prices.isNotEmpty()) flush()
                if (inline != null && cur.name.isEmpty()) cur.name = stripId(inline)
                ID.find(t)?.let { cur.id = it.groups[2]!!.value }
                cur.prices += ps
                if (cur.cond.isEmpty()) COND.find(t)?.let { cur.cond = it.value.trim() }
                cur.texts += t
                if (SOLD.containsMatchIn(t)) markSold(cur, t)
                continue
            }
            // 売り切れ・販売中の印
            if (t.length <= 40 && SOLD.containsMatchIn(t)) {
                if (cur.name.isNotEmpty() || cur.prices.isNotEmpty()) markSold(cur, t)
                cur.texts += t
                continue
            }
            if (t.length <= 30 && ON_SALE.containsMatchIn(t)) cur.onSale = true
            STOCK.find(t)?.let { m -> if (t.length <= 30) { cur.stock = (m.groups[2]?.value ?: m.groups[4]?.value ?: "").replace(",", "") } }
            // 区分（短い文字だけ）
            if (t.length <= 16) COND.find(t)?.let { m ->
                val v = m.value.trim()
                if (cur.prices.isEmpty() && cur.name.isEmpty()) pendingCond = v else if (cur.cond.isEmpty()) cur.cond = v
            }
            // 広告の印：値段の付いた商品の後なら、そこで締めて次の商品を広告にする
            if (t.length <= 12 && CollectParser.AD.containsMatchIn(" $t ")) {
                if (cur.prices.isNotEmpty()) flush()
                cur.ad = true
                cur.texts += t
                continue
            }
            if (CollectParser.BANNER.containsMatchIn(t)) cur.banner = true
            // 商品名（リンクの中の長めの文字）
            val nm = if (link && t.length >= 6) CollectParser.nameOf(t)?.takeIf { it.length >= 6 && !NAV.containsMatchIn(it) && !it.contains("件") } else null
            if (nm != null) {
                if (cur.prices.isNotEmpty()) flush()
                // v1.2.20 商品名のリンクの行き先（Chrome）を商品のURLとして持つ（商品番号が画面に無い時）
                if (cur.id.isEmpty() && n.url.startsWith("http")) cur.id = n.url
                if (cur.name.isEmpty() || nm.length > cur.name.length && !cur.name.contains(nm)) {
                    cur.name = stripId(nm)
                    if (pendingCond.isNotEmpty() && cur.cond.isEmpty()) { cur.cond = pendingCond; pendingCond = "" }
                }
            }
            // 商品ID（商品名の後に出た物はその商品の物）
            ID.find(t)?.let { m -> if (cur.name.isNotEmpty()) cur.id = m.groups[2]!!.value }
            cur.texts += t
        }
        flush()
        if (soldNoPrice > 0) notes += "値段なしの売り切れ${soldNoPrice}件（値段が無いので取らない）"
        return ParsedRead(items, cards, missed, soldShown = soldShown, soldOutside = 0, samples = samples, excluded = excluded, notes = notes.toList())
    }

    private fun stripId(name: String): String = name.replace(ID, " ").replace(Regex("\\s+"), " ").trim()

    private fun markSold(c: Cur, t: String) {
        // 「新品：品切れ」のように区分が付いていれば、その区分だけ売り切れ
        val cd = Regex("新品|中古|マケプレ").find(t)?.value
        if (cd != null) c.soldConds += cd else c.soldAll = true
    }

    /** 1つの文字の中の値段（区分・範囲付き）。定価・送料等は除く */
    fun prices(t: String): List<Triple<String, Int, Int>> {
        val out = ArrayList<Triple<String, Int, Int>>()
        RANGE.find(t)?.let { m ->
            val lo = CollectParser.price(m.groupValues[1]); val hi = CollectParser.price(m.groupValues[2])
            val head = t.substring(0, m.range.first).takeLast(10)
            if (lo != null && hi != null && lo > 0 && hi > lo && !NOT_PRICE_HEAD.containsMatchIn(head) && (t.contains('¥') || t.contains('￥') || t.contains('円'))) {
                out += Triple(condIn(head), lo, hi)
                return out
            }
        }
        for (m in PRICE.findAll(t)) {
            val v = CollectParser.price(m.groups[1]?.value ?: m.groups[2]?.value ?: continue) ?: continue
            if (v <= 0) continue
            val head = t.substring(0, m.range.first).takeLast(10)
            if (NOT_PRICE_HEAD.containsMatchIn(head)) continue
            if (NOT_PRICE_HEAD.containsMatchIn(t.substring(m.range.last + 1).take(3))) continue
            out += Triple(condIn(head), v, 0)
        }
        return out
    }

    private fun condIn(head: String): String = Regex("(新品|中古|マケプレ|未使用)[^：:]*[：:]?\\s*$").find(head)?.groupValues?.get(1) ?: ""
}
