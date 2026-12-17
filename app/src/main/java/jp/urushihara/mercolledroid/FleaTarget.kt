package jp.urushihara.mercolledroid

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/**
 * メルコレの「開く」で開いたフリマの画面を覚えておく。
 *
 * 1. 「フリマ画面を見ている」状態（viewing）
 *    「開く」で始まり、「戻る」ボタンでメルコレドロイドに戻った時・ホーム画面に戻った時・撮影が終わった時に終わる。
 *    この状態の間、フリマの画面（下の isFleaScreen）が前にある時だけ「戻る」ボタンを出す。
 * 2. 撮影開始の時に前に出す画面（pkg / url）
 *    「開く」の後に最後に前にいたフリマの画面のアプリ。分からなければ「開く」の URL を開き直す。
 *
 * 「フリマの画面」＝次のどれかのアプリが前にいる時：
 *  - 「開く」の後に最初に前に出たアプリ（URL を受け取ったブラウザ等）
 *  - 端末の既定のブラウザ
 *  - フリマのアプリ（FLEA_APPS：メルカリ・Yahoo!フリマ・ラクマ・ヤフオク）
 * ブラウザの中でどのページを見ているかは分からない（画面の中身を読まない作りのため）。
 */
object FleaTarget {
    private const val PREFS = "flea"
    private const val KEY_URL = "url"
    private const val KEY_PKG = "pkg"
    private const val KEY_OPENER = "opener"
    private const val KEY_WAIT = "waiting_pkg"
    private const val KEY_WORD = "word"
    private const val KEY_VIEWING = "back_on"  // v1.1.0 で名前を変えた（古い版の状態を持ち越さない）

    /** フリマのアプリ（Google Play のパッケージ名） */
    val FLEA_APPS = setOf(
        "com.kouzoh.mercari",                       // メルカリ
        "jp.co.yahoo.android.paypayfleamarket",     // Yahoo!フリマ（旧 PayPayフリマ）
        "jp.co.fablic.fril",                        // ラクマ
        "jp.co.yahoo.android.yauction",             // ヤフオク
    )

    fun opened(c: Context, url: Uri) {
        prefs(c).edit()
            .putString(KEY_URL, url.toString())
            .remove(KEY_PKG)
            .remove(KEY_OPENER)
            .remove(KEY_WORD)
            .putBoolean(KEY_WAIT, true)
            .putBoolean(KEY_VIEWING, true)
            .apply()
    }

    /** 「開く」を押した時にメルコレの検索ワード欄に入っていた言葉 */
    fun setKeyword(c: Context, word: String?) {
        if (!word.isNullOrBlank()) prefs(c).edit().putString(KEY_WORD, word.trim()).apply()
    }

    /**
     * 検索画面の判定に使う検索ワードの候補（v1.1.3）。
     * 1. メルコレの検索ワード欄の言葉  2. 「開く」の URL の中の言葉（?keyword=… など。英数字だけの決まり文句は除く）
     */
    fun keywords(c: Context): List<String> {
        val p = prefs(c)
        val out = LinkedHashSet<String>()
        // メルコレの検索ワードが分かれば、それだけを使う（URL の中の関係ない言葉で間違えないように）
        p.getString(KEY_WORD, null)?.let { return listOf(it) }
        val url = p.getString(KEY_URL, null)
        if (url != null) {
            try {
                val u = Uri.parse(url)
                val parts = mutableListOf<String>()
                for (k in u.queryParameterNames) u.getQueryParameters(k).forEach { parts += it }
                u.pathSegments.forEach { parts += it }
                for (raw in parts) {
                    val w = raw.replace('+', ' ').trim()
                    if (w.length < 2) continue
                    if (w.all { it.isDigit() || it == ',' || it == '.' }) continue
                    // on_sale・sold_out・search など、英数字と記号だけの短い決まり文句は検索ワードと見ない
                    if (w.matches(Regex("[A-Za-z0-9_\\-.]{1,20}")) && w.lowercase() in URL_WORDS) continue
                    out += w
                }
            } catch (_: Throwable) {
            }
        }
        return out.toList()
    }

    private val URL_WORDS = setOf(
        "search", "keyword", "on_sale", "sold_out", "trading", "desc", "asc", "created_time", "score", "price",
        "num_likes", "jp", "items", "item", "list", "closedsearch", "auction", "category", "sort", "order", "status",
        "open", "closed", "sold", "selling", "www", "html", "true", "false", "a", "p", "q", "sc", "va", "n", "b"
    )

    /** 「フリマ画面を見ている」状態を終える（戻るボタン・ホーム画面・撮影の終わり） */
    fun endViewing(c: Context) {
        prefs(c).edit().putBoolean(KEY_VIEWING, false).apply()
    }

    fun isViewing(c: Context): Boolean = prefs(c).getBoolean(KEY_VIEWING, false)

    fun hasUrl(c: Context): Boolean = prefs(c).getString(KEY_URL, null) != null

    fun url(c: Context): String? = prefs(c).getString(KEY_URL, null)

    /** そのアプリがフリマの画面か（撮影開始の待ちに使う） */
    fun isFleaApp(c: Context, pkg: String?): Boolean =
        pkg != null && pkg != c.packageName && isFleaScreen(c, pkg, prefs(c).getString(KEY_OPENER, null))

    /**
     * 前に出たアプリを知らせる（ScrollService から。通知の帯・キーボード等は除いてから呼ぶ）。
     * ホーム画面なら「見ている」状態を終える。
     */
    fun onFront(c: Context, pkg: String, isHome: Boolean) {
        val p = prefs(c)
        // ホーム画面が前に出ても「見ている」状態は終えない（v1.1.0：「戻る」ボタンを消すのは戻る・撮影の時だけ）
        if (isHome) return
        if (pkg == c.packageName || p.getString(KEY_URL, null) == null) return
        val waiting = p.getBoolean(KEY_WAIT, false)
        val opener = if (waiting) pkg else p.getString(KEY_OPENER, null)
        val e = p.edit()
        if (waiting) e.putString(KEY_OPENER, pkg).putBoolean(KEY_WAIT, false)
        if (isFleaScreen(c, pkg, opener)) e.putString(KEY_PKG, pkg)
        e.apply()
    }


    private fun isFleaScreen(c: Context, pkg: String, opener: String?): Boolean =
        pkg in FLEA_APPS || pkg == opener || pkg == defaultBrowser(c)

    private fun defaultBrowser(c: Context): String? = try {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/")).addCategory(Intent.CATEGORY_BROWSABLE)
        @Suppress("DEPRECATION")
        val p = c.packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        if (p == "android") null else p   // 既定が決まっていない時は選ぶ画面（android）が返る
    } catch (_: Throwable) {
        null
    }

    /**
     * 「1つ前のアプリに切り替える」でフリマが出なかった時の予備：「開く」と同じ URL を同じ形でもう一度開く。
     * フリマのアプリが URL を受け取っていた時は、そのアプリの同じ画面が前に出る（同じ Intent なので起動し直さない）。
     * Chrome は「開く」と同じタブで検索画面を出し直す。
     * アプリの起動 Intent（getLaunchIntentForPackage）は使わない：メルカリ等ではトップ／登録画面が新しく開くため。
     */
    fun bringBackIntent(c: Context): Intent? {
        val url = prefs(c).getString(KEY_URL, null) ?: return null
        return Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, c.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .also { i -> openerFor(c, Uri.parse(url))?.let { i.setPackage(it) } }
    }

    /** v1.2.10 ヤフーフリマの売れた商品だけの検索 URL（後ろに ?status=sold）。ヤフーフリマの検索でなければ null */
    fun soldUrl(url: String): String? = try {
        val u = Uri.parse(url)
        // v1.2.21 メルカリ Web：売り切れ＝status=sold_out,trading
        if (u.host == "jp.mercari.com" && (u.path ?: "").startsWith("/search")) mercariStatus(url, "sold_out%2Ctrading")
        else if (u.host != "paypayfleamarket.yahoo.co.jp" || !(u.path ?: "").startsWith("/search")) null
        else {
            val b = u.buildUpon().clearQuery()
            for (k in u.queryParameterNames) if (k != "status") u.getQueryParameters(k).forEach { b.appendQueryParameter(k, it) }
            b.appendQueryParameter("status", "sold").build().toString()
        }
    } catch (_: Throwable) {
        null
    }

    /** v1.2.21 メルカリ Web の検索 URL の status を付け替える（販売中＝on_sale） */
    fun mercariStatus(url: String, status: String): String {
        val u = Uri.parse(url)
        if (u.host != "jp.mercari.com" || !(u.path ?: "").startsWith("/search")) return url
        val base = url.substringBefore('#').replace(Regex("([?&])status=[^&]*&?"), "$1").trimEnd('&', '?')
        return base + (if ('?' in base) "&" else "?") + "status=" + status
    }

    /** v1.2.5 メルカリのアプリ（入っていればメルカリの検索はアプリで開く） */
    const val MERCARI_APP = "com.kouzoh.mercari"

    private fun installed(c: Context, pkg: String): Boolean = try {
        c.packageManager.getApplicationInfo(pkg, 0).enabled
    } catch (_: Throwable) {
        false
    }

    /** アプリで開くフリマ（URL の場所 → よく知られたアプリ名）。v1.2.8：ヤフーフリマはアプリの裏の文字に商品名が無いので Chrome（Web）に戻した。ヤフオクは落札相場を Chrome */
    // v1.2.21 漆原さん指定：メルカリ・ラクマもアプリを使わず Chrome の Web 版（アカウントの取引停止の危険を減らす）
    private val APP_SITES = emptyList<Pair<List<String>, String>>()

    private fun hostIn(host: String, list: List<String>) = list.any { host == it || host.endsWith(".$it") }

    /** この URL を受けられる、ブラウザではないアプリ（端末に入っている物を調べる） */
    private fun appHandlers(c: Context, u: Uri): List<String> = try {
        val pm = c.packageManager
        val flags = if (android.os.Build.VERSION.SDK_INT >= 23) android.content.pm.PackageManager.MATCH_ALL else 0
        val view = { x: Uri -> Intent(Intent.ACTION_VIEW, x).addCategory(Intent.CATEGORY_BROWSABLE) }
        @Suppress("DEPRECATION")
        val browsers = pm.queryIntentActivities(view(Uri.parse("https://example.com/")), flags).map { it.activityInfo.packageName }.toSet()
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(view(u), flags).map { it.activityInfo.packageName }
            .filter { it !in browsers && it != c.packageName }.distinct()
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * 「開く」で開く先のアプリ：
     *  - メルカリ（v1.2.5）・ヤフーフリマ・ラクマ（v1.2.7）はそのフリマのアプリで検索画面を開く。
     *    アプリ名は決め打ちせず、端末の中でその URL を受けられるブラウザ以外のアプリを探す（よく知られた名前を先に）。無ければ Chrome
     *  - それ以外（ヤフオク等）の http/https は Chrome（v1.2.1）。Chrome も無ければ null（端末の既定）
     */
    fun openerFor(c: Context, u: Uri): String? {
        if (u.scheme != "https" && u.scheme != "http") return null
        val host = u.host ?: ""
        val site = APP_SITES.firstOrNull { hostIn(host, it.first) }
        if (site != null) {
            val handlers = appHandlers(c, u)
            when {
                site.second in handlers -> return site.second
                handlers.isNotEmpty() -> return handlers.first()
                installed(c, site.second) -> return site.second
            }
        }
        return if (hasChrome(c)) CHROME else null
    }

    /** v1.2.1 フリマは必ず Chrome で開く（メルカリ等のアプリに横取りされないように。裏の文字の形は Chrome の Web 版で確かめた） */
    const val CHROME = "com.android.chrome"

    fun hasChrome(c: Context): Boolean = try {
        c.packageManager.getApplicationInfo(CHROME, 0).enabled
    } catch (_: Throwable) {
        false
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
