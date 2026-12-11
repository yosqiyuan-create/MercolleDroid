package jp.urushihara.mercolledroid

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 「スクロールしても画面が変わらなかった（＝一番下まで来た）」を見分けるための小さな指紋。
 * 画面を小さく縮めて白黒にし、行ごとに前の写真と比べる。
 * 上下の端（時計の出る所・ナビゲーションバー）は比べない。
 * 無地の行（余白）はスクロールしても同じに見えるので数に入れない。
 */
class ScreenSig private constructor(val w: Int, val h: Int, private val px: IntArray) {

    private fun row(y: Int) = y * w

    private fun rowStd(y: Int): Double {
        var s = 0.0; var s2 = 0.0
        val o = row(y)
        for (x in 0 until w) { val v = px[o + x].toDouble(); s += v; s2 += v * v }
        val m = s / w
        return sqrt((s2 / w - m * m).coerceAtLeast(0.0))
    }

    private fun rowDiff(other: ScreenSig, y: Int): Double {
        var d = 0L
        val o = row(y)
        for (x in 0 until w) d += abs(px[o + x] - other.px[o + x])
        return d.toDouble() / w
    }

    /** 2枚の、模様のある行のうち同じ行の割合（0〜1） */
    fun sameRatio(other: ScreenSig): Double {
        if (other.w != w || other.h != h) return 0.0
        val top = (h * 0.07).toInt()
        val bottom = h - (h * 0.07).toInt()
        var textured = 0; var same = 0
        var allSame = 0; var all = 0
        for (y in top until bottom) {
            val isSame = rowDiff(other, y) < ROW_DIFF
            all++; if (isSame) allSame++
            if (rowStd(y) > TEXTURE || other.rowStd(y) > TEXTURE) {
                textured++; if (isSame) same++
            }
        }
        if (textured < 5) return if (all == 0) 1.0 else allSame.toDouble() / all
        return same.toDouble() / textured
    }

    fun isSameScreen(other: ScreenSig?): Boolean = other != null && sameRatio(other) >= SAME_RATIO

    companion object {
        private const val SIG_W = 96
        // 画面が動いていなければ写真はほぼ同じ画素になるので、行の差は厳しめに見る（6 だと横向きで別の画面を同じと見た）
        private const val ROW_DIFF = 1.5
        private const val TEXTURE = 8.0
        private const val SAME_RATIO = 0.85

        fun of(bmp: Bitmap): ScreenSig {
            val h = (SIG_W.toLong() * bmp.height / bmp.width).toInt().coerceAtLeast(16)
            val small = Bitmap.createScaledBitmap(bmp, SIG_W, h, true)
            val argb = IntArray(SIG_W * h)
            small.getPixels(argb, 0, SIG_W, 0, 0, SIG_W, h)
            if (small !== bmp) small.recycle()
            val gray = IntArray(argb.size) {
                val c = argb[it]
                ((c shr 16 and 0xff) * 299 + (c shr 8 and 0xff) * 587 + (c and 0xff) * 114) / 1000
            }
            return ScreenSig(SIG_W, h, gray)
        }
    }
}
