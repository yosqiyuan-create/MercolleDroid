package jp.urushihara.mercolledroid

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * メルコレの「データを書き出す」を WebView でも動かす。
 * メルコレは blob: の URL を a タグでダウンロードさせるが、WebView はそれを保存できないので、
 * ページ側（SHIM_JS）で中身を少しずつ base64 にしてここへ送り、端末の「Download」フォルダに保存する。
 * ファイル名は英数字だけにする。
 */
class Downloads(private val c: Context) {

    private class Job(val out: OutputStream, val uri: Uri?, val file: File?, val label: String)

    private val jobs = HashMap<String, Job>()
    private val seq = AtomicInteger(0)

    @Synchronized
    fun begin(rawName: String, mime: String): String {
        val name = safeName(rawName)
        val id = "d" + seq.incrementAndGet()
        val label = "${Environment.DIRECTORY_DOWNLOADS}/$name"
        jobs[id] = if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("保存先を作れませんでした: $label")
            val out = c.contentResolver.openOutputStream(uri) ?: throw IOException("ファイルを開けませんでした: $label")
            Job(out, uri, null, label)
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists() && !dir.mkdirs()) throw IOException("フォルダを作れませんでした: ${dir.absolutePath}")
            val f = File(dir, name)
            Job(FileOutputStream(f), null, f, label)
        }
        return id
    }

    @Synchronized
    fun chunk(id: String, base64: String) {
        val j = jobs[id] ?: throw IOException("書き出しの途中で記録が無くなりました")
        j.out.write(Base64.decode(base64, Base64.DEFAULT))
    }

    /** 保存した場所（表示用）を返す */
    @Synchronized
    fun end(id: String): String {
        val j = jobs.remove(id) ?: throw IOException("書き出しの途中で記録が無くなりました")
        j.out.close()
        if (j.uri != null) {
            c.contentResolver.update(j.uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        }
        if (j.file != null) MediaScannerConnection.scanFile(c, arrayOf(j.file.absolutePath), null, null)
        return j.label
    }

    @Synchronized
    fun abortAll() {
        for (j in jobs.values) {
            try { j.out.close() } catch (_: Throwable) {}
            try { if (j.uri != null) c.contentResolver.delete(j.uri, null, null) } catch (_: Throwable) {}
            try { j.file?.delete() } catch (_: Throwable) {}
        }
        jobs.clear()
    }

    companion object {
        fun safeName(raw: String): String {
            val ext = raw.substringAfterLast('.', "").replace(Regex("[^A-Za-z0-9]"), "")
            var base = raw.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]+"), "_")
                .replace(Regex("_+"), "_").replace(Regex("-_|_-"), "-").trim('_', '-', '.')
            if (base.isEmpty()) base = "mercolle"
            return if (ext.isEmpty()) base else "$base.$ext"
        }

        /** a タグ（download 付き・blob: か data:）のクリックを横取りして、中身をアプリへ送る */
        const val SHIM_JS = """
(function () {
  if (window.__mercolleDroidDl) return;
  window.__mercolleDroidDl = true;
  var orig = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    var href = this.href || '';
    if (!this.hasAttribute('download') || !/^(blob|data):/.test(href)) return orig.apply(this, arguments);
    var name = this.getAttribute('download') || 'mercolle.json';
    (async function () {
      try {
        var b = await (await fetch(href)).blob();
        var id = MercolleDroid.dlBegin(name, b.type || 'application/octet-stream');
        var CH = 786432;
        for (var o = 0; o < b.size; o += CH) {
          var buf = new Uint8Array(await b.slice(o, o + CH).arrayBuffer());
          var s = '';
          for (var i = 0; i < buf.length; i += 32768) s += String.fromCharCode.apply(null, buf.subarray(i, i + 32768));
          MercolleDroid.dlChunk(id, btoa(s));
        }
        MercolleDroid.dlEnd(id);
      } catch (e) {
        MercolleDroid.dlFail(String((e && e.stack) || e));
      }
    })();
  };
})();
"""
    }
}
