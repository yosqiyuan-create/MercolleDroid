package jp.urushihara.mercolledroid

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 「更新」ボタン：GitHub のリリース（MercolleDroid）に新しい版があるか確かめ、
 * あれば APK をダウンロードして上書きインストールする（同じ署名キーなのでメルコレのデータは残る）。
 * 通信先は api.github.com と github.com（APK の置き場）だけ。
 */
object Updater {
    const val REPO = "yosqiyuan-create/MercolleDroid"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"

    data class Release(val version: String, val apkUrl: String, val apkName: String, val size: Long)

    private val main = Handler(Looper.getMainLooper())

    /** 状態の表示（MainActivity が見る） */
    @Volatile var busy = false
        private set

    /** 最新のリリースを調べる（呼んだスレッドで通信する） */
    fun fetchLatest(): Release {
        val c = (URL(API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "MercolleDroid")
        }
        try {
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("GitHub のリリースを確認できませんでした（HTTP $code）\n$API\n$body")
            val j = JSONObject(body)
            val tag = j.getString("tag_name")
            val assets = j.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.getString("name")
                if (name.endsWith(".apk")) {
                    return Release(tag.removePrefix("v"), a.getString("browser_download_url"), name, a.optLong("size", -1))
                }
            }
            throw IOException("リリース $tag に APK がありません\n$API")
        } finally {
            c.disconnect()
        }
    }

    /** a が b より新しければ true（1.0.10 > 1.0.9 のように数字で比べる） */
    fun isNewer(a: String, b: String): Boolean {
        val x = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }
            val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    /**
     * APK をダウンロードしながらインストーラーに渡し、インストールの確認画面を出す。
     * 呼んだスレッドで通信する。progress は 0〜100（大きさが分からない時は -1）。
     */
    fun downloadAndInstall(c: Context, r: Release, progress: (Int) -> Unit) {
        busy = true
        try {
            val pi = c.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(c.packageName)
            val sessionId = pi.createSession(params)
            val session = pi.openSession(sessionId)
            try {
                val conn = (URL(r.apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "MercolleDroid")
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) throw IOException("APK をダウンロードできませんでした（HTTP $code）\n${r.apkUrl}")
                    val total = if (r.size > 0) r.size else conn.contentLengthLong
                    conn.inputStream.use { ins ->
                        session.openWrite(r.apkName, 0, if (total > 0) total else -1).use { out ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var last = -2
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                val p = if (total > 0) (done * 100 / total).toInt() else -1
                                if (p != last) { last = p; main.post { progress(p) } }
                            }
                            session.fsync(out)
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                else PendingIntent.FLAG_UPDATE_CURRENT
                val pending = PendingIntent.getBroadcast(
                    c, sessionId, Intent(c, InstallResultReceiver::class.java).setPackage(c.packageName), flags
                )
                session.commit(pending.intentSender)
            } catch (e: Throwable) {
                try { session.abandon() } catch (_: Throwable) {}
                throw e
            } finally {
                session.close()
            }
        } finally {
            busy = false
        }
    }
}

/** インストーラーからの結果。確認画面が要る時は出し、失敗した時はエラー全文を次に画面を開いた時に出す */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirm?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            PackageInstaller.STATUS_FAILURE_ABORTED -> {}  // 確認画面で「キャンセル」
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                val text = App.fullText(RuntimeException("インストーラーの結果: status=$status\n$msg"), "更新をインストールできませんでした")
                App.saveCrash(c, text)
                MainActivity.current?.showCrashIfAny()
            }
        }
    }
}
