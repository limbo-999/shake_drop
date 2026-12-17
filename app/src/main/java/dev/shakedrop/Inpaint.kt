package dev.shakedrop

import android.graphics.Bitmap
import android.graphics.Rect

/**
 * Закрашивает места, где стояли иконки, чтобы под падающими иконками был чистый фон.
 * Метод простой: берём строку пикселей над прямоугольником и под ним, слегка размываем
 * по горизонтали и плавно переходим от одной к другой сверху вниз.
 * Работает хорошо на однотонных и градиентных обоях, на пёстрых будут заметны потёки.
 */
object Inpaint {

    fun erase(bmp: Bitmap, rects: List<Rect>, pad: Int) {
        val w = bmp.width
        val h = bmp.height
        // Сверху вниз: к моменту обработки нижней иконки верхняя уже закрашена,
        // поэтому строка над ней чистая.
        for (src in rects.sortedBy { it.top }) {
            val r = Rect(src.left - pad, src.top - pad, src.right + pad, src.bottom + pad)
            if (!r.intersect(0, 0, w, h)) continue
            val rw = r.width()
            val rh = r.height()
            if (rw <= 0 || rh <= 0) continue

            val topY = (r.top - 1).coerceAtLeast(0)
            val botY = r.bottom.coerceAtMost(h - 1)
            val top = IntArray(rw)
            val bot = IntArray(rw)
            bmp.getPixels(top, 0, rw, r.left, topY, rw, 1)
            bmp.getPixels(bot, 0, rw, r.left, botY, rw, 1)
            val topBlur = blurRow(top, 8)
            val botBlur = blurRow(bot, 8)

            val line = IntArray(rw)
            for (y in 0 until rh) {
                val t = (y + 0.5f) / rh
                for (x in 0 until rw) {
                    line[x] = mix(topBlur[x], botBlur[x], t)
                }
                bmp.setPixels(line, 0, rw, r.left, r.top + y, rw, 1)
            }
        }
    }

    private fun blurRow(src: IntArray, radius: Int): IntArray {
        val n = src.size
        val out = IntArray(n)
        for (i in 0 until n) {
            var a = 0
            var r = 0
            var g = 0
            var b = 0
            val from = maxOf(0, i - radius)
            val to = minOf(n - 1, i + radius)
            for (j in from..to) {
                val c = src[j]
                a += c ushr 24
                r += (c shr 16) and 0xFF
                g += (c shr 8) and 0xFF
                b += c and 0xFF
            }
            val cnt = to - from + 1
            out[i] = ((a / cnt) shl 24) or ((r / cnt) shl 16) or ((g / cnt) shl 8) or (b / cnt)
        }
        return out
    }

    private fun mix(a: Int, b: Int, t: Float): Int {
        val s = 1f - t
        val al = ((a ushr 24) * s + (b ushr 24) * t).toInt()
        val r = (((a shr 16) and 0xFF) * s + ((b shr 16) and 0xFF) * t).toInt()
        val g = (((a shr 8) and 0xFF) * s + ((b shr 8) and 0xFF) * t).toInt()
        val bl = ((a and 0xFF) * s + (b and 0xFF) * t).toInt()
        return (al shl 24) or (r shl 16) or (g shl 8) or bl
    }
}
