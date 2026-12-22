package jp.urushihara.mercolledroid

/**
 * v1.2.19 eBay（Chrome の Web 版）の検索結果を上から順に読む。
 * 1件の形（推測。実機の「裏 …」ログで確かめる）：[Sold 日付] [商品名リンク] [状態] [値段] [+送料] [from Japan]
 * 売れた日は商品名より前に出るので、売れた日が出たら新しい商品の始まりとして扱う。
 * 値段は元の通貨のまま（USD 123.45 等）。円換算はしない（データ蔵の仕事）。
 */
object EbayParser {
    /** 通貨＋金額（US $123.45 / $1,234 / JPY 12,345 / ¥12,345 / £50.00 / EUR 20,00 は対象外） */
    private val MONEY = Regex("(US\\s?\\$|C\\s?\\$|AU\\s?\\$|HK\\s?\\$|NT\\s?\\$|\\$|£|€|EUR|GBP|USD|JPY|CAD|AUD|¥|￥)\\s?([0-9][0-9,]*(?:\\.[0-9]{1,2})?)|([0-9][0-9,]*)\\s?円")
    private val RANGE_WORD = Regex("\\s(to|〜|～|-)\\s")
    private val SHIP = Regex("shipping|delivery|postage|送料|配送", RegexOption.IGNORE_CASE)
    private val FREE_SHIP = Regex("free\\s+(international\\s+)?(shipping|delivery|postage)|送料無料", RegexOption.IGNORE_CASE)
    /** 売れた日（Sold  Dec 3, 2025 / Sold 3 Dec 2025 / 売却済み 2025/12/03） */
    private val SOLD_DATE = Regex("^(Sold|SOLD|売却済み|落札済み|販売済み)\\s*(.*)$")
    private val MONTHS = mapOf("jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6, "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12)
    private val COND = Regex("^(Brand New|New|New \\(Other\\)|New with tags|New without tags|Open Box|Pre-Owned|Preowned|Used|Refurbished|Certified - Refurbished|Seller refurbished|For parts or not working|Parts Only|新品|未使用|中古|ジャンク)(\\s*[·|・].*)?$", RegexOption.IGNORE_CASE)
    private val ID = Regex("(Item number|Item ID|eBay item number|商品番号)\\s?[:：#]?\\s?([0-9]{9,14})", RegexOption.IGNORE_CASE)
    /** 商品名から外す飾り */
    // v1.2.33 日本語の画面の書き方も（新規出品・新着出品・新着・新しい出品）
    private val NEWL = Regex("^(New Listing|NEW LISTING|Newly listed|新規出品|新着出品|新しい出品|新着)", RegexOption.IGNORE_CASE)
    private val NAME_JUNK = Regex("^(New Listing|NEW LISTING|Newly listed|新規出品|新着出品|新しい出品|新着)\\s*|\\s*(Opens in a new window or tab|新しいウィンドウまたはタブに表示されます)\\s*$")
    /** 商品ではない物（eBay の案内カード等） */
    private val NOT_ITEM = Regex("^(Shop on eBay|eBay で買い物)$", RegexOption.IGNORE_CASE)
    private val NAV = Regex(
        "^(Sign in|Register|Daily Deals|Help & Contact|Sell|Watchlist|My eBay|Cart|Search|Advanced|Filter|Sort|Best Match|All Filters|Save this search|" +
            "Buy It Now|Auction|All Listings|Accepts Offers|Condition|Price|Item Location|Shipping|Delivery Options|Show only|More filters|Next|Previous|" +
            "Go to next search page|Go to previous search page|Results matching fewer words|See all|Shop by category|Feedback|Ship to|Located in.*|from .*)$", RegexOption.IGNORE_CASE
    )
    /** ここから後は検索ワードに合っていない物（「言葉の少ない結果」）なので除外 */
    private val FEWER = Regex("Results matching fewer words|言葉の少ない|一致する語が少ない", RegexOption.IGNORE_CASE)
    private val ITM = Regex("/itm/(?:[^/?#]+/)?([0-9]{9,14})")
    private val OFFER = Regex("Best Offer accepted|Best offer accepted|ベストオファー(を)?承認|ベストオファー成立|値下げ交渉成立", RegexOption.IGNORE_CASE)
    // v1.2.33 日本語の画面「発送元 日本」「発送元: 日本」「日本から」も
    private val LOC = Regex("^(from\\s+|Located in\\s+|所在地[:：]?\\s*|発送元[:：]?\\s*|発送地[:：]?\\s*)(.+)$", RegexOption.IGNORE_CASE)
    private val LOC_JA = Regex("^(.{1,20})から(発送|出品)?$")
    private val COUNT = Regex("([0-9][0-9,+]*)\\s*(以上の)?\\s*(results|件以上の結果|件の結果|件以上|件)", RegexOption.IGNORE_CASE)

    /** v1.2.34 出品からの時間（「5分前に出品」「3時間前に出品」「2日前に出品」「Listed 5m ago」「5 mins ago」） */
    private val AGE_JA = Regex("([0-9]+)\\s*(秒|分|時間|日|週間|か月|ヶ月|カ月)\\s*前\\s*(に)?\\s*(出品|掲載|登録)?")
    private val AGE_EN = Regex("(?:Listed\\s+)?([0-9]+)\\s*(s|sec|secs|m|min|mins|minutes?|h|hr|hrs|hours?|d|days?|w|weeks?)\\s+ago", RegexOption.IGNORE_CASE)
    private val AGE_WORD = Regex("^(たった今|今|Just now)\\s*(出品)?$", RegexOption.IGNORE_CASE)
    fun ageOf(t: String): Int {
        if (AGE_WORD.matches(t.trim())) return 0
        AGE_JA.find(t)?.let { m ->
            if (!t.contains("出品") && !t.contains("掲載") && !t.contains("登録") && t.length > 12) return -1
            val n = m.groupValues[1].toIntOrNull() ?: return -1
            return when (m.groupValues[2]) { "秒" -> 0; "分" -> n; "時間" -> n * 60; "日" -> n * 1440; "週間" -> n * 10080; else -> n * 43200 }
        }
        AGE_EN.find(t)?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: return -1
            val u = m.groupValues[2].lowercase()
            return when { u.startsWith("s") -> 0; u.startsWith("m") -> n; u.startsWith("h") -> n * 60; u.startsWith("d") -> n * 1440; else -> n * 10080 }
        }
        return -1
    }

    private class Cur {
        var ageMin = -1
        var name = ""
        var currency = ""
        var amount = ""
        var high = ""
        var ship = ""
        var soldDate = ""
        var soldRaw = ""
        var cond = ""
        var id = ""
        var ad = false
        var notItem = false
        var newListing = false
        var offer = false
        var loc = ""
        val texts = ArrayList<String>()
    }

    fun parse(nodes: List<RNode>): ParsedRead {
        val items = ArrayList<Item>()
        val excluded = ArrayList<String>()
        val notes = LinkedHashSet<String>()
        val missed = ArrayList<String>()
        val samples = ArrayList<String>()
        var cards = 0
        var soldShown = 0
        var fewer = false
        var cur = Cur()
        var last = ""

        fun flush() {
            val c = cur
            cur = Cur()
            if (c.amount.isEmpty()) {
                // v1.2.34 商品ページへのリンクはあるのに値段が読めなかった物は「未取出」に残す（黙って捨てない）
                if (c.id.isNotEmpty() && c.texts.isNotEmpty()) missed += "値段なし ID ${c.id} | " + c.texts.joinToString(" | ")
                return
            }
            cards++
            val joined = c.texts.joinToString(" | ")
            if (samples.size < 5) samples += joined
            val key = norm(c.name.ifEmpty { joined })
            when {
                c.notItem -> { excluded += "banner\t$key"; return }
                c.ad -> { excluded += "ad\t$key"; return }
                fewer -> { excluded += "reco\t$key"; return }
                c.name.isEmpty() -> { missed += joined; return }
            }
            val whole = c.amount.replace(",", "").substringBefore('.').toIntOrNull() ?: 0
            val hi = c.high.replace(",", "").substringBefore('.').toIntOrNull() ?: 0
            if (c.soldDate.isNotEmpty() || c.soldRaw.isNotEmpty()) soldShown++
            val mark = listOfNotNull(if (c.soldRaw.isNotEmpty()) "売り切れ" else null, if (c.offer) "ベストオファー" else null).joinToString("・")
            items += Item(c.name, whole, mark, "", c.cond, hi, "", c.id,
                c.currency, c.amount.replace(",", ""), c.ship, c.soldDate, c.loc,
                // v1.2.35 新着は「○分前に出品」「○時間前に出品」だけで決める（New Listing の印では決めない）
                c.ageMin in 0 until 1440, c.ageMin)
        }

        for (n in nodes) {
            if (n.kind == "ヒント") continue
            val t = CollectParser.clean(n.text)
            if (t.isEmpty() || t == last) continue
            last = t
            COUNT.find(t)?.let { if (t.length <= 40) notes += it.value }
            if (t.length <= 60 && FEWER.containsMatchIn(t)) { flush(); fewer = true; continue }
            val link = n.press != "押せない"
            // v1.2.34 商品ページへのリンク（ebay.com/itm/数字）を1件の始まりにする。別の商品IDのリンクが来たら前の商品を締める
            val itmId = if (link) ITM.find(n.url)?.groupValues?.get(1) else null
            if (itmId != null && itmId != cur.id) {
                if (cur.id.isNotEmpty() || cur.amount.isNotEmpty()) flush()
                cur.id = itmId
            }
            // v1.2.34 出品からの時間（「5分前に出品」等）
            if (t.length <= 40) { val a = ageOf(t); if (a >= 0) { if (cur.ageMin < 0) cur.ageMin = a; cur.texts += t; continue } }
            // v1.2.20 値下げ交渉で売れた印（表示の値段と実際の売れた値段が違う事がある）
            if (t.length <= 40 && OFFER.containsMatchIn(t)) { cur.offer = true; cur.texts += t; continue }
            // v1.2.20 所在地（from Japan / Located in Japan）
            val lm = if (t.length <= 40) LOC.find(t) else null
            if (lm != null) { cur.loc = lm.groupValues[2].trim(); cur.texts += t; continue }
            val lj = if (t.length <= 24 && !MONEY.containsMatchIn(t)) LOC_JA.find(t) else null
            if (lj != null && Regex("日本|Japan|中国|China|アメリカ|米国|香港|台湾|韓国|イギリス|英国|ドイツ|フランス").containsMatchIn(lj.groupValues[1])) { cur.loc = lj.groupValues[1].trim(); cur.texts += t; continue }

            // 売れた日（新しい商品の始まり）
            val sd = if (t.length <= 40) SOLD_DATE.find(t) else null
            if (sd != null) {
                if (cur.amount.isNotEmpty() || cur.name.isNotEmpty() && cur.soldRaw.isNotEmpty()) flush()
                cur.soldRaw = t
                cur.soldDate = date(sd.groupValues[2])
                cur.texts += t
                continue
            }
            if (t.length <= 16 && CollectParser.AD.containsMatchIn(" $t ") || t.equals("SPONSORED", true) || t.equals("Sponsored", true)) {
                if (cur.amount.isNotEmpty()) flush()
                cur.ad = true
                continue
            }
            // 送料（値段より先に見る。送料の金額を値段にしない）
            if (SHIP.containsMatchIn(t) && t.length <= 60) {
                if (cur.amount.isNotEmpty() || cur.name.isNotEmpty()) {
                    cur.ship = if (FREE_SHIP.containsMatchIn(t)) "Free" else MONEY.find(t)?.value?.trim()?.let { "+$it" } ?: t
                }
                cur.texts += t
                continue
            }
            // 値段
            val ms = MONEY.findAll(t).toList()
            if (ms.isNotEmpty() && t.length <= 60 && !Regex("bid|入札|watch|ウォッチ|sold\\s|offer", RegexOption.IGNORE_CASE).containsMatchIn(t.substring(0, ms[0].range.first))) {
                if (cur.amount.isNotEmpty() && cur.name.isNotEmpty()) {
                    // 次の商品の値段（商品名が先に来なかった時）
                    flush()
                }
                if (cur.amount.isEmpty()) {
                    val m = ms[0]
                    cur.currency = currencyOf(m.groupValues[1].ifEmpty { "円" })
                    cur.amount = (m.groupValues[2].ifEmpty { m.groupValues[3] })
                    if (ms.size >= 2 && RANGE_WORD.containsMatchIn(t)) cur.high = ms[1].groupValues[2].ifEmpty { ms[1].groupValues[3] }.replace(",", "")
                }
                cur.texts += t
                continue
            }
            if (t.length <= 60) COND.find(t)?.let { if (cur.cond.isEmpty()) cur.cond = it.groupValues[1] }
            ID.find(t)?.let { cur.id = it.groupValues[2] }
            // v1.2.24「New Listing」だけの文字（次の商品の印）
            // v1.2.35 印の文字は読み飛ばすだけ（新着の判定にも、商品の区切りにも使わない。区切りは ebay.com/itm/ のリンク）
            if (t.length <= 16 && NEWL.matches(t)) continue
            // 商品名（リンクの中の長めの文字）
            val nm0 = t.replace(NAME_JUNK, "").replace(NAME_JUNK, "").trim()
            if (link && nm0.length >= 8 && !NAV.matches(nm0) && !COND.matches(nm0)) {
                if (cur.amount.isNotEmpty() && (itmId == null || cur.name.isNotEmpty())) { flush(); ITM.find(n.url)?.let { cur.id = it.groupValues[1] } }
                if (NOT_ITEM.matches(nm0)) cur.notItem = true
                if (cur.name.isEmpty() || nm0.length > cur.name.length && !cur.name.contains(nm0)) cur.name = nm0
            } else if (link && NOT_ITEM.matches(nm0)) {
                if (cur.amount.isNotEmpty()) flush()
                cur.notItem = true
            }
            cur.texts += t
        }
        flush()
        return ParsedRead(items, cards, missed, soldShown = soldShown, soldOutside = 0, samples = samples, excluded = excluded, notes = notes.toList())
    }

    private fun currencyOf(sym: String): String = when (sym.replace(" ", "")) {
        "US$", "$", "USD" -> "USD"
        "C$", "CAD" -> "CAD"
        "AU$", "AUD" -> "AUD"
        "HK$" -> "HKD"
        "NT$" -> "TWD"
        "£", "GBP" -> "GBP"
        "€", "EUR" -> "EUR"
        "¥", "￥", "JPY", "円" -> "JPY"
        else -> sym
    }

    /** 売れた日を yyyy-MM-dd に（読めなければ空） */
    fun date(raw: String): String {
        val s = raw.trim().replace(",", " ").replace(Regex("\\s+"), " ")
        Regex("([A-Za-z]{3})[a-z]*\\.? ([0-9]{1,2}) ([0-9]{4})").find(s)?.let { m ->
            val mo = MONTHS[m.groupValues[1].lowercase()] ?: return@let
            return "%s-%02d-%02d".format(m.groupValues[3], mo, m.groupValues[2].toInt())
        }
        Regex("([0-9]{1,2}) ([A-Za-z]{3})[a-z]*\\.? ([0-9]{4})").find(s)?.let { m ->
            val mo = MONTHS[m.groupValues[2].lowercase()] ?: return@let
            return "%s-%02d-%02d".format(m.groupValues[3], mo, m.groupValues[1].toInt())
        }
        Regex("([0-9]{4})[/年.-]([0-9]{1,2})[/月.-]([0-9]{1,2})").find(s)?.let { m ->
            return "%s-%02d-%02d".format(m.groupValues[1], m.groupValues[2].toInt(), m.groupValues[3].toInt())
        }
        return ""
    }
}
