package jp.urushihara.mercolledroid

import java.net.URLEncoder

/**
 * v1.2.17 お店のサイトの検索 URL（2026-12-16 に漆原さんが実サイトで確かめた形）。全部 Chrome で開く。
 * ソフマップ・ゲオは検索ワードを Shift_JIS で URL エンコードする（他は UTF-8）。
 */
object ShopSites {
    private fun utf8(w: String) = URLEncoder.encode(w, "UTF-8")
    private fun sjis(w: String) = URLEncoder.encode(w, "Shift_JIS")

    fun url(site: Site, word: String): String? = when (site) {
        Site.SURUGAYA -> "https://www.suruga-ya.jp/search?category=&search_word=${utf8(word)}&searchbox=1"
        Site.BOOKOFF -> "https://shopping.bookoff.co.jp/search/keyword/${utf8(word).replace("+", "%20")}"
        // 販売中だけ（exso=1）。売り切れは2回目に exso を外して開く
        Site.HARDOFF -> "https://netmall.hardoff.co.jp/search/?q=${utf8(word)}&s=7&exso=1"
        Site.NETOFF -> "https://www.netoff.co.jp/cmdtyallsearch/?cat=&cname=%E3%81%99%E3%81%B9%E3%81%A6%E3%81%AE%E3%82%AB%E3%83%86%E3%82%B4%E3%83%AA%E3%83%BC&word=${utf8(word)}"
        Site.IOSYS -> "https://iosys.co.jp/items?t=g&q=${utf8(word)}"
        Site.SOFMAP -> "https://www.sofmap.com/search_result_sp.aspx?keyword=${sjis(word)}&order_by=&dispcnt="
        Site.GEO -> sjis(word).let { "https://ec.geo-online.co.jp/shop/goods/search.aspx?search=x&keyword0=$it&search=x&submit1=%91%97%90M&keyword=$it" }
        // v1.2.19 eBay：売れた物だけ（LH_Sold・LH_Complete）、日本にある物（LH_LocatedIn＋_salic=104）
        // v1.2.20 漆原さん指定の形＋終わった日の新しい順（_sop=13）。前回分に着いたら止める
        Site.EBAY -> ebaySoldUrl(word, "0")
        else -> null
    }

    /** v1.2.23 eBay：売れた物・日本にある物・新しい順。word が空なら分類（_sacat）だけで広く */
    fun ebaySoldUrl(word: String, cat: String, form: Int = 0, completedOnly: Boolean = false): String {
        // v1.2.27 completedOnly＝「終了した物」（LH_Complete）だけ。売れた物（LH_Sold）でログインを求められた時に使い、売れた印のある物だけ取る
        val f = (if (completedOnly) "LH_Complete=1" else "LH_Sold=1&LH_Complete=1") + "&_sop=13&LH_LocatedIn=1&_salic=104&LH_PrefLoc=99&rt=nc"
        // v1.2.25 検索結果ページの形を2通り試す。v1.2.26 検索ワードが無い時は _nkw を付けない（空の検索ワードの形は使わない）
        val kw = if (word.isBlank()) "" else "_nkw=${utf8(word)}&"
        return when (form) {
            0 -> "https://www.ebay.com/sch/$cat/i.html?${kw}_sacat=$cat&$f"
            else -> "https://www.ebay.com/sch/i.html?${kw}_sacat=$cat&_dcat=$cat&_from=R40&$f"
        }
    }
    const val EBAY_FORMS = 2

    /** v1.2.23 eBay の分類（一番上の分類。検索ワード無しでこれを1つずつ開く。分類の番号は eBay の物） */
    val EBAY_CATS = listOf(
        "1" to "Collectibles", "220" to "Toys & Hobbies", "625" to "Cameras & Photo", "281" to "Jewelry & Watches",
        "1249" to "Video Games & Consoles", "11233" to "Music", "11450" to "Clothing, Shoes & Accessories", "293" to "Consumer Electronics",
        "619" to "Musical Instruments & Gear", "20081" to "Antiques", "550" to "Art", "267" to "Books & Magazines",
        "11700" to "Home & Garden", "15032" to "Cell Phones & Accessories", "58058" to "Computers/Tablets & Networking", "26395" to "Health & Beauty",
        "870" to "Pottery & Glass", "11116" to "Coins & Paper Money", "260" to "Stamps", "237" to "Dolls & Bears",
        "11232" to "Movies & TV", "888" to "Sporting Goods", "64482" to "Sports Mem, Cards & Fan Shop", "45100" to "Entertainment Memorabilia",
        "14339" to "Crafts", "12576" to "Business & Industrial", "2984" to "Baby", "1281" to "Pet Supplies", "99" to "Everything Else",
    )

    /** eBay：同じ検索の販売中（Sold・Complete を外す） */
    fun ebayActiveUrl(url: String?): String? {
        if (url == null || "ebay." !in url) return null
        // v1.2.24 販売中は新しく出た順（_sop=10）
        return url.replace(Regex("&LH_(Sold|Complete)=1|&_sop=13"), "") + "&_sop=10"
    }

    /** ハードオフ：販売終了も出る検索（exso を外す） */
    fun hardoffSoldUrl(url: String?): String? {
        if (url == null || "hardoff.co.jp" !in url) return null
        return url.replace(Regex("[&?]exso=1"), "").replace("/search/&", "/search/?")
    }

    /** 「次のページ」が見つからない時に開く N ページ目の URL（ページ番号の付け方が分かっているサイトだけ） */
    fun pageUrl(site: Site, url: String?, n: Int): String? {
        if (url == null) return null
        val key = when (site) {
            Site.SURUGAYA, Site.IOSYS -> "page"
            Site.BOOKOFF, Site.HARDOFF, Site.GEO -> "p"
            Site.EBAY -> "_pgn"
            else -> return null
        }
        var u = setParam(url, key, n.toString())
        if (site == Site.GEO) u = setParam(u, "ps", "20")
        return u
    }

    private fun setParam(url: String, key: String, v: String): String {
        val rx = Regex("([?&])${Regex.escape(key)}=[^&#]*")
        return if (rx.containsMatchIn(url)) url.replace(rx, "$1$key=$v")
        else url + (if ('?' in url) "&" else "?") + "$key=$v"
    }
}
