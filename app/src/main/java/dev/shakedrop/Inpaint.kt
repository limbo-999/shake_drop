package dev.shakedrop

import android.graphics.Bitmap
import android.graphics.Rect

/**
 * Закрашивает места, где стояли иконки, чтобы под падающими иконками был чистый фон.
 *
 * Каждый прямоугольник заполняется по четырём краям (метод Кунса): цвет в точке зависит
 * от пикселей слева, справа, сверху и снизу, поэтому нет вертикальных полос,
 * как при заливке только по двум краям. На однотонных и плавных обоях шва почти не видно,
 * на пёстрых получается мягкое пятно.
 */
object Inpaint {

    /** Закрашивает области в [bmp] и возвращает реально закрашенные прямоугольники (для заплаток). */
    fun erase(bmp: Bitmap, rects: List<Rect>, pad: Int): List<Rect> {
        val w = bmp.width
        val h = bmp.height
        val done = ArrayList<Rect>()

        // Сверху вниз: к моменту обработки нижней иконки верхняя уже закрашена
        for (src in rects.sortedBy { it.top }) {
            val r = Rect(src.left - pad, src.top - pad, src.right + pad, src.bottom + pad)
            if (!r.intersect(0, 0, w, h)) continue
            val rw = r.width()
            val rh = r.height()
            if (rw < 3 || rh < 3) continue

            // Строки и столбцы пикселей сразу за границей прямоугольника.
            // У края экрана берём противоположную сторону.
            val ty0 = r.top - 1
            val by0 = r.bottom
            val ty = if (ty0 >= 0) ty0 else minOf(by0, h - 1)
            val by = if (by0 < h) by0 else maxOf(ty0, 0)
            val lx0 = r.left - 1
            val rx0 = r.right
            val lx = if (lx0 >= 0) lx0 else minOf(rx0, w - 1)
            val rx = if (rx0 < w) rx0 else maxOf(lx0, 0)

            val topRaw = IntArray(rw)
            val botRaw = IntArray(rw)
            val leftRaw = IntArray(rh)
            val rightRaw = IntArray(rh)
            bmp.getPixels(topRaw, 0, rw, r.left, ty, rw, 1)
            bmp.getPixels(botRaw, 0, rw, r.left, by, rw, 1)
            bmp.getPixels(leftRaw, 0, 1, lx, r.top, 1, rh)
            bmp.getPixels(rightRaw, 0, 1, rx, r.top, 1, rh)

            val top = blur(topRaw, 3)
            val bot = blur(botRaw, 3)
            val left = blur(leftRaw, 3)
            val right = blur(rightRaw, 3)

            val tl = avg(top[0], left[0])
            val tr = avg(top[rw - 1], right[0])
            val bl = avg(bot[0], left[rh - 1])
            val br = avg(bot[rw - 1], right[rh - 1])

            val line = IntArray(rw)
            for (y in 0 until rh) {
                val t = (y + 0.5f) / rh
                for (x in 0 until rw) {
                    val s = (x + 0.5f) / rw
                    val red = coons(16, s, t, top[x], bot[x], left[y], right[y], tl, tr, bl, br)
                    val green = coons(8, s, t, top[x], bot[x], left[y], right[y], tl, tr, bl, br)
                    val blue = coons(0, s, t, top[x], bot[x], left[y], right[y], tl, tr, bl, br)
                    line[x] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
                }
                bmp.setPixels(line, 0, rw, r.left, r.top + y, rw, 1)
            }
            done.add(r)
        }
        return done
    }

    private fun ch(c: Int, shift: Int): Int = (c ushr shift) and 0xFF

    private fun coons(
        shift: Int, s: Float, t: Float,
        top: Int, bot: Int, left: Int, right: Int,
        tl: Int, tr: Int, bl: Int, br: Int
    ): Int {
        val v = (1 - t) * ch(top, shift) + t * ch(bot, shift) +
            (1 - s) * ch(left, shift) + s * ch(right, shift) -
            ((1 - s) * (1 - t) * ch(tl, shift) + s * (1 - t) * ch(tr, shift) +
                (1 - s) * t * ch(bl, shift) + s * t * ch(br, shift))
        return v.toInt().coerceIn(0, 255)
    }

    private fun avg(a: Int, b: Int): Int {
        val r = (ch(a, 16) + ch(b, 16)) / 2
        val g = (ch(a, 8) + ch(b, 8)) / 2
        val bl = (ch(a, 0) + ch(b, 0)) / 2
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    private fun blur(src: IntArray, radius: Int): IntArray {
        val n = src.size
        val out = IntArray(n)
        for (i in 0 until n) {
            var r = 0
            var g = 0
            var b = 0
            val from = maxOf(0, i - radius)
            val to = minOf(n - 1, i + radius)
            for (j in from..to) {
                val c = src[j]
                r += (c shr 16) and 0xFF
                g += (c shr 8) and 0xFF
                b += c and 0xFF
            }
            val cnt = to - from + 1
            out[i] = (0xFF shl 24) or ((r / cnt) shl 16) or ((g / cnt) shl 8) or (b / cnt)
        }
        return out
    }
}
