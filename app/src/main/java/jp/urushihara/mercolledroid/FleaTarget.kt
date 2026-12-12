package jp.urushihara.mercolledroid

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * メルコレの「開く」で開いたフリマの画面を覚えておく。
 * 撮影の許可が下りたら、ホーム画面ではなくこの画面を前に出してから撮り始めるため。
 *  - url：「開く」で外へ渡した URL
 *  - pkg：その後に前に出たアプリ（ブラウザやフリマアプリ）。ScrollService が見つけて入れる
 */
object FleaTarget {
    private const val PREFS = "flea"
    private const val KEY_URL = "url"
    private const val KEY_PKG = "pkg"
    private const val KEY_WAIT = "waiting_pkg"

    fun opened(c: Context, url: Uri) {
        prefs(c).edit().putString(KEY_URL, url.toString()).remove(KEY_PKG).putBoolean(KEY_WAIT, true).apply()
    }

    /** 「開く」で何か開いた事があるか */
    fun hasOpened(c: Context): Boolean = prefs(c).getString(KEY_URL, null) != null

    /** 「開く」で開いたアプリ（まだ分からなければ null） */
    fun pkg(c: Context): String? = prefs(c).getString(KEY_PKG, null)

    /** 「開く」の後に初めて前に出た、このアプリ・ホーム画面以外のアプリを覚える（呼ぶ側で除いておく） */
    fun sawApp(c: Context, pkg: String) {
        val p = prefs(c)
        if (p.getBoolean(KEY_WAIT, false)) p.edit().putString(KEY_PKG, pkg).putBoolean(KEY_WAIT, false).apply()
    }

    /**
     * 覚えておいたフリマの画面を前に出す Intent。
     * アプリが分かっていれば、そのアプリの今の画面（開いていたタブ・一覧）をそのまま前に出す。
     * 分からなければ、「開く」の URL をもう一度開く。どちらも無ければ null。
     */
    fun bringBackIntent(c: Context): Intent? {
        val p = prefs(c)
        val pkg = p.getString(KEY_PKG, null)
        if (pkg != null && pkg != c.packageName) {
            c.packageManager.getLaunchIntentForPackage(pkg)?.let {
                return it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val url = p.getString(KEY_URL, null) ?: return null
        return Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
