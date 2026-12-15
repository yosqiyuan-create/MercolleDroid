package jp.urushihara.mercolledroid

import android.content.Context
import android.net.Uri

/**
 * 撮った写真を、メルコレ（WebView）へ渡すまで覚えておく。
 * アプリが裏で終了されても消えないよう SharedPreferences に置く。
 */
object ShotHandoff {
    private const val PREFS = "handoff"
    private const val KEY = "shots"

    data class Shot(val uri: Uri, val name: String)

    @Synchronized
    fun add(c: Context, uri: Uri, name: String) {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cur = p.getString(KEY, "") ?: ""
        val line = "$uri\t$name"
        p.edit().putString(KEY, if (cur.isEmpty()) line else "$cur\n$line").commit()
    }

    @Synchronized
    fun list(c: Context): List<Shot> {
        val s = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        if (s.isEmpty()) return emptyList()
        return s.split('\n').mapNotNull { l ->
            val i = l.indexOf('\t')
            if (i <= 0) null else Shot(Uri.parse(l.substring(0, i)), l.substring(i + 1))
        }
    }

    @Synchronized
    fun clear(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).remove(KEY_INFO).commit()
    }

    private const val KEY_INFO = "info"
    private const val KEY_LOG = "capture_log"

    /** 撮影の時間（JSON：count, startedAt, endedAt, ms, stopped）。メルコレへ写真と一緒に渡す */
    @Synchronized
    fun setInfo(c: Context, json: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_INFO, json).commit()
    }

    @Synchronized
    fun info(c: Context): String? = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_INFO, null)

    /** 撮影ログ（新しい順に最大 50 行） */
    @Synchronized
    fun appendLog(c: Context, line: String) {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cur = p.getString(KEY_LOG, "") ?: ""
        val lines = (listOf(line) + cur.split('\n').filter { it.isNotBlank() }).take(50)
        p.edit().putString(KEY_LOG, lines.joinToString("\n")).commit()
    }

    @Synchronized
    fun log(c: Context): String = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LOG, "") ?: ""
}
