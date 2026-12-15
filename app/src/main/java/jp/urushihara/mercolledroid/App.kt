package jp.urushihara.mercolledroid

import android.app.Application
import android.content.Context
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        CollectState.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // アプリが落ちた時も、次に開いた時にエラーの全文を出す
            try {
                saveCrash(this, fullText(e, "アプリが止まりました（スレッド: ${t.name}）"))
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(t, e)
        }
    }

    companion object {
        private const val PREFS = "mercolledroid"
        private const val KEY_CRASH = "last_crash"

        fun fullText(e: Throwable, title: String): String {
            val sw = StringWriter()
            e.printStackTrace(PrintWriter(sw))
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.JAPAN).format(Date())
            return buildString {
                append(title).append('\n')
                append("メルコレドロイド v").append(BuildConfig.VERSION_NAME)
                append(" / Android ").append(android.os.Build.VERSION.RELEASE)
                append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")")
                append(" / ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
                append(" / ").append(time).append('\n')
                append(sw.toString())
            }
        }

        fun saveCrash(c: Context, text: String) {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CRASH, text).commit()
        }

        fun takeCrash(c: Context): String? {
            val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val s = p.getString(KEY_CRASH, null)
            if (s != null) p.edit().remove(KEY_CRASH).apply()
            return s
        }
    }
}
