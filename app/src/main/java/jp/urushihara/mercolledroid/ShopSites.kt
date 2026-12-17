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
        Site.EBAY -> "https://www.ebay.com/sch/i.html?_nkw=${utf8(word)}&LH_Sold=1&LH_Complete=1&_sop=13&LH_LocatedIn=1&_salic=104"
        else -> null
    }

    /** eBay：同じ検索の販売中（Sold・Complete を外す） */
    fun ebayActiveUrl(url: String?): String? {
        if (url == null || "ebay." !in url) return null
        return url.replace(Regex("&LH_(Sold|Complete)=1|&_sop=13"), "")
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
