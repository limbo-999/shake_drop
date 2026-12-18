package dev.shakedrop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import org.jbox2d.collision.shapes.PolygonShape
import org.jbox2d.common.Vec2
import org.jbox2d.dynamics.Body
import org.jbox2d.dynamics.BodyDef
import org.jbox2d.dynamics.BodyType
import org.jbox2d.dynamics.FixtureDef
import org.jbox2d.dynamics.World
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Прозрачный оверлей: рисует только заплатки на местах старых иконок (чтобы настоящие
 * иконки лаунчера не просвечивали) и сами иконки как физические тела (JBox2D).
 * Всё остальное на экране (обои, виджеты, шторка, остров) остаётся живым.
 *
 * Окно оверлея не закрывает верхнюю полосу (статус-бар, остров) на [insetTop] пикселей
 * и нижнюю на [insetBottom], поэтому шторка и системные жесты остаются доступными.
 * Координаты внутри (bg, rects, положения иконок) считаются от верхнего левого угла экрана.
 *
 * Гравитацию задаёт наклон телефона (setTilt), касание расталкивает иконки,
 * двойной тап плавно возвращает иконки на места и затем вызывает onClose.
 */
class PhysicsOverlayView(
    context: Context,
    private val bg: Bitmap,
    rects: List<Rect>,
    private val insetTop: Int,
    private val insetBottom: Int,
    private val onClose: () -> Unit
) : View(context), Choreographer.FrameCallback {

    companion object {
        /** Какую часть стороны узла лаунчера занимает сама иконка. Подбирается под лаунчер. */
        private const val ICON_FRACTION = 0.70f

        /** Скругление углов иконки (доля стороны). */
        private const val CORNER = 0.24f

        /** Длительность возврата иконок на места. */
        private const val RETURN_MS = 450f
    }

    private class Item(
        val bitmap: Bitmap,
        val body: Body,
        val homeX: Float,
        val homeY: Float
    ) {
        var x = homeX
        var y = homeY
        var angleDeg = 0f
        var startX = 0f
        var startY = 0f
        var startAngle = 0f
    }

    private class Patch(val bitmap: Bitmap, val x: Float, val y: Float)

    private val patches = ArrayList<Patch>()
    private val bgW = bg.width
    private val bgH = bg.height
    private val ppm = bgW / 8f          // пикселей в «метре»: экран шириной 8 м
    private val world = World(Vec2(0f, -20f))
    private val items = ArrayList<Item>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var running = true
    private var lastFrameNs = 0L
    private var returning = false
    private var returnStartNs = 0L

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                startReturn()
                return true
            }
        }
    )

    init {
        val density = context.resources.displayMetrics.density

        val icons = rects
            .map { iconRect(it) }
            .filter { it.width() > 8 && it.height() > 8 }
            .sortedBy { it.top }

        // Сначала вырезаем иконки (со скруглением), потом закрашиваем их места на фоне
        val crops = icons.map { maskedCrop(it) }
        val filled = Inpaint.erase(bg, icons, (5 * density).toInt())
        // Заплатки: закрашенные места со скруглёнными углами, лежат на месте старых иконок
        for (f in filled) patches.add(Patch(maskedCrop(f), f.left.toFloat(), f.top.toFloat()))
        bg.recycle() // снимок больше не нужен: иконки и заплатки уже вырезаны

        world.setAllowSleep(false)

        // Пол и потолок совпадают с границами окна оверлея
        val t = 2f // толщина стен в метрах, чтобы быстрые иконки не пролетали насквозь
        val wm = bgW / ppm
        val floorY = insetBottom / ppm
        val ceilY = (bgH - insetTop) / ppm
        val midY = (floorY + ceilY) / 2f
        val halfH = (ceilY - floorY) / 2f + t
        addWall(wm / 2f, floorY - t, wm, t)   // пол
        addWall(wm / 2f, ceilY + t, wm, t)    // потолок
        addWall(-t, midY, t, halfH)           // левая стена
        addWall(wm + t, midY, t, halfH)       // правая стена

        for ((i, r) in icons.withIndex()) {
            val cx = r.exactCenterX()
            val cy = r.exactCenterY()

            // Иконки, чей центр попадает в закрытые полосы (например, док у самого низа),
            // стартуют внутри окна оверлея, иначе физика вытолкнет их из стены
            val hw = r.width() / 2f / ppm
            val hh = r.height() / 2f / ppm
            val bd = BodyDef()
            bd.type = BodyType.DYNAMIC
            bd.position.set(
                (cx / ppm).coerceIn(hw, wm - hw),
                ((bgH - cy) / ppm).coerceIn(floorY + hh, maxOf(floorY + hh, ceilY - hh))
            )
            bd.angularDamping = 0.4f
            bd.linearDamping = 0.1f
            val body = world.createBody(bd)

            val shape = PolygonShape()
            shape.setAsBox(r.width() / 2f / ppm * 0.95f, r.height() / 2f / ppm * 0.95f)
            val fd = FixtureDef()
            fd.shape = shape
            fd.density = 1f
            fd.friction = 0.5f
            fd.restitution = 0.35f
            body.createFixture(fd)

            body.setAngularVelocity((Random.nextFloat() - 0.5f) * 4f)
            body.setLinearVelocity(Vec2((Random.nextFloat() - 0.5f) * 3f, Random.nextFloat() * 2f))

            items.add(Item(crops[i], body, cx, cy))
        }
    }

    /** Из прямоугольника узла лаунчера делает квадрат самой иконки. */
    private fun iconRect(node: Rect): Rect {
        val side = (minOf(node.width(), node.height()) * ICON_FRACTION).toInt()
        val cx = node.centerX()
        // Если под иконкой есть подпись (узел заметно выше, чем шире), иконка у верхнего края
        val cy = if (node.height() > node.width() * 1.2f) node.top + node.width() / 2 else node.centerY()
        val left = cx - side / 2
        val top = cy - side / 2
        val out = Rect(left, top, left + side, top + side)
        out.intersect(0, 0, bgW, bgH)
        return out
    }

    /** Вырезает область из снимка и обрезает по скруглённому квадрату. */
    private fun maskedCrop(r: Rect): Bitmap {
        val out = Bitmap.createBitmap(r.width(), r.height(), Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val radius = r.width() * CORNER
        c.drawRoundRect(RectF(0f, 0f, r.width().toFloat(), r.height().toFloat()), radius, radius, p)
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        c.drawBitmap(bg, -r.left.toFloat(), -r.top.toFloat(), p)
        return out
    }

    private fun addWall(cx: Float, cy: Float, hx: Float, hy: Float) {
        val bd = BodyDef()
        bd.position.set(cx, cy)
        val body = world.createBody(bd)
        val shape = PolygonShape()
        shape.setAsBox(hx, hy)
        body.createFixture(shape, 0f)
    }

    /** sx, sy — показания акселерометра (м/с²) в осях экрана: x вправо, y вверх. */
    fun setTilt(sx: Float, sy: Float) {
        var gx = -sx * 2.2f
        var gy = -sy * 2.2f
        val m = hypot(gx, gy)
        if (m > 32f) {
            gx *= 32f / m
            gy *= 32f / m
        }
        world.setGravity(Vec2(gx, gy))
    }

    private fun startReturn() {
        if (returning) return
        returning = true
        returnStartNs = 0L
        for (item in items) {
            item.startX = item.x
            item.startY = item.y
            var a = item.angleDeg % 360f
            if (a > 180f) a -= 360f
            if (a < -180f) a += 360f
            item.startAngle = a
        }
    }

    fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return

        if (returning) {
            if (returnStartNs == 0L) returnStartNs = frameTimeNanos
            val t = ((frameTimeNanos - returnStartNs) / 1_000_000f / RETURN_MS).coerceIn(0f, 1f)
            val e = t * t * (3f - 2f * t) // плавный старт и остановка
            for (item in items) {
                item.x = item.startX + (item.homeX - item.startX) * e
                item.y = item.startY + (item.homeY - item.startY) * e
                item.angleDeg = item.startAngle * (1f - e)
            }
            invalidate()
            if (t >= 1f) {
                running = false
                onClose()
                return
            }
            Choreographer.getInstance().postFrameCallback(this)
            return
        }

        val dt = if (lastFrameNs == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNs) / 1_000_000_000f).coerceIn(1f / 240f, 1f / 30f)
        }
        lastFrameNs = frameTimeNanos
        world.step(dt, 8, 3)
        for (item in items) {
            val p = item.body.position
            item.x = p.x * ppm
            item.y = bgH - p.y * ppm
            item.angleDeg = -item.body.angle * 57.29578f
        }
        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDraw(canvas: Canvas) {
        // Окно начинается на insetTop пикселей ниже верха экрана
        canvas.translate(0f, -insetTop.toFloat())
        for (p in patches) canvas.drawBitmap(p.bitmap, p.x, p.y, paint)
        for (item in items) {
            canvas.save()
            canvas.translate(item.x, item.y)
            canvas.rotate(item.angleDeg)
            canvas.drawBitmap(item.bitmap, -item.bitmap.width / 2f, -item.bitmap.height / 2f, paint)
            canvas.restore()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        gestures.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN && !returning) {
            poke(e.x, e.y + insetTop)
        }
        return true
    }

    /** Расталкивает иконки вокруг точки касания. */
    private fun poke(px: Float, py: Float) {
        val wx = px / ppm
        val wy = (bgH - py) / ppm
        val radius = 2.5f
        for (item in items) {
            val d = item.body.position.sub(Vec2(wx, wy))
            val len = d.length()
            if (len < radius) {
                d.normalize()
                val k = (radius - len) / radius * 8f * item.body.mass
                item.body.applyLinearImpulse(d.mul(k), item.body.worldCenter)
            }
        }
    }
}
