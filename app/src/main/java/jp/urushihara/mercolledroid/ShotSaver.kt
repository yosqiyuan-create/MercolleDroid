package jp.urushihara.mercolledroid

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** 写真を Pictures/MercolleDroid に PNG で保存する（フォルダ名・ファイル名は英数字だけ） */
object ShotSaver {
    const val FOLDER = "MercolleDroid"

    fun folderLabel(): String = "${Environment.DIRECTORY_PICTURES}/$FOLDER"

    /** 保存した写真の Uri を返す（メルコレへ渡す時に読む） */
    fun save(c: Context, bmp: Bitmap, fileName: String, takenAt: Long): Uri =
        if (Build.VERSION.SDK_INT >= 29) saveQ(c, bmp, fileName, takenAt) else saveLegacy(c, bmp, fileName)

    private fun saveQ(c: Context, bmp: Bitmap, fileName: String, takenAt: Long): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, folderLabel())
            put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = c.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("写真の保存先を作れませんでした: ${folderLabel()}/$fileName")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("PNG に変換できませんでした: $fileName")
            } ?: throw IOException("写真ファイルを開けませんでした: $fileName")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(c: Context, bmp: Bitmap, fileName: String): Uri {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("フォルダを作れませんでした: ${dir.absolutePath}")
        val f = File(dir, fileName)
        FileOutputStream(f).use { out ->
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("PNG に変換できませんでした: $fileName")
        }
        MediaScannerConnection.scanFile(c, arrayOf(f.absolutePath), arrayOf("image/png"), null)
        return Uri.fromFile(f)
    }
}
