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
    private const val KEY_VIEWING = "viewing"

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
            .putBoolean(KEY_WAIT, true)
            .putBoolean(KEY_VIEWING, true)
            .apply()
    }

    /** 「フリマ画面を見ている」状態を終える（戻るボタン・ホーム画面・撮影の終わり） */
    fun endViewing(c: Context) {
        prefs(c).edit().putBoolean(KEY_VIEWING, false).apply()
    }

    fun isViewing(c: Context): Boolean = prefs(c).getBoolean(KEY_VIEWING, false)

    fun hasUrl(c: Context): Boolean = prefs(c).getString(KEY_URL, null) != null

    /** そのアプリがフリマの画面か（撮影開始の待ちに使う） */
    fun isFleaApp(c: Context, pkg: String?): Boolean =
        pkg != null && pkg != c.packageName && isFleaScreen(c, pkg, prefs(c).getString(KEY_OPENER, null))

    /**
     * 前に出たアプリを知らせる（ScrollService から。通知の帯・キーボード等は除いてから呼ぶ）。
     * ホーム画面なら「見ている」状態を終える。
     */
    fun onFront(c: Context, pkg: String, isHome: Boolean) {
        val p = prefs(c)
        // ホーム画面が前に出ても、ここでは「見ている」状態を終えない（v1.0.9）。
        // 「最近使ったアプリ」の画面はホームアプリが出すので、アプリの切り替えのたびに状態が切れてボタンが消えていた。
        // ホーム画面が続いた時に終えるのは ScrollService（HOME_END_MS）
        if (isHome) return
        if (pkg == c.packageName || p.getString(KEY_URL, null) == null) return
        val waiting = p.getBoolean(KEY_WAIT, false)
        val opener = if (waiting) pkg else p.getString(KEY_OPENER, null)
        val e = p.edit()
        if (waiting) e.putString(KEY_OPENER, pkg).putBoolean(KEY_WAIT, false)
        if (isFleaScreen(c, pkg, opener)) e.putString(KEY_PKG, pkg)
        e.apply()
    }

    /**
     * このアプリが前にいる時に「戻る」ボタンを出すか（v1.0.9）。
     * 「見ている」状態の間は、このアプリとホーム画面以外なら出す（フリマか分からない時は出す方に倒す）。
     * 前のアプリが分からない時（null）も出す。
     */
    fun shouldShowBack(c: Context, front: String?, isHome: Boolean): Boolean {
        if (!isViewing(c)) return false
        if (front == c.packageName || isHome) return false
        return true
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
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
