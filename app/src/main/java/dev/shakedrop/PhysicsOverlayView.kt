package dev.shakedrop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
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
 * Полноэкранный оверлей: показывает снимок рабочего стола без иконок
 * и рисует поверх него иконки как физические тела (JBox2D).
 *
 * Гравитацию задаёт наклон телефона (setTilt), касание расталкивает иконки,
 * двойной тап вызывает onClose.
 */
class PhysicsOverlayView(
    context: Context,
    private val bg: Bitmap,
    rects: List<Rect>,
    private val onClose: () -> Unit
) : View(context), Choreographer.FrameCallback {

    private class Item(val bitmap: Bitmap, val body: Body)

    private val bgW = bg.width
    private val bgH = bg.height
    private val ppm = bgW / 8f          // пикселей в «метре»: экран шириной 8 м
    private val world = World(Vec2(0f, -20f))
    private val items = ArrayList<Item>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var running = true
    private var lastFrameNs = 0L

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                onClose()
                return true
            }
        }
    )

    init {
        val density = context.resources.displayMetrics.density

        val sorted = rects
            .map { Rect(it).also { r -> r.intersect(0, 0, bgW, bgH) } }
            .filter { it.width() > 8 && it.height() > 8 }
            .sortedBy { it.top }

        // Сначала вырезаем иконки, потом закрашиваем их места на фоне
        val crops = sorted.map { Bitmap.createBitmap(bg, it.left, it.top, it.width(), it.height()) }
        Inpaint.erase(bg, sorted, (6 * density).toInt())

        world.setAllowSleep(false)

        val wm = bgW / ppm
        val hm = bgH / ppm
        val t = 2f // толщина стен в метрах, чтобы быстрые иконки не пролетали насквозь
        addWall(wm / 2f, -t, wm, t)        // пол
        addWall(wm / 2f, hm + t, wm, t)    // потолок
        addWall(-t, hm / 2f, t, hm)        // левая стена
        addWall(wm + t, hm / 2f, t, hm)    // правая стена

        for ((i, r) in sorted.withIndex()) {
            val bd = BodyDef()
            bd.type = BodyType.DYNAMIC
            bd.position.set(r.exactCenterX() / ppm, (bgH - r.exactCenterY()) / ppm)
            bd.angularDamping = 0.4f
            bd.linearDamping = 0.1f
            val body = world.createBody(bd)

            val shape = PolygonShape()
            shape.setAsBox(r.width() / 2f / ppm * 0.92f, r.height() / 2f / ppm * 0.92f)
            val fd = FixtureDef()
            fd.shape = shape
            fd.density = 1f
            fd.friction = 0.5f
            fd.restitution = 0.35f
            body.createFixture(fd)

            body.setAngularVelocity((Random.nextFloat() - 0.5f) * 4f)
            body.setLinearVelocity(Vec2((Random.nextFloat() - 0.5f) * 3f, Random.nextFloat() * 2f))

            items.add(Item(crops[i], body))
        }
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
        val dt = if (lastFrameNs == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNs) / 1_000_000_000f).coerceIn(1f / 240f, 1f / 30f)
        }
        lastFrameNs = frameTimeNanos
        world.step(dt, 8, 3)
        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDraw(canvas: Canvas) {
        if (width > 0 && height > 0) {
            canvas.scale(width / bgW.toFloat(), height / bgH.toFloat())
        }
        canvas.drawBitmap(bg, 0f, 0f, null)
        for (item in items) {
            val p = item.body.position
            val cx = p.x * ppm
            val cy = bgH - p.y * ppm
            val deg = -item.body.angle * 57.29578f
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(deg)
            canvas.drawBitmap(item.bitmap, -item.bitmap.width / 2f, -item.bitmap.height / 2f, paint)
            canvas.restore()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        gestures.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            val px = e.x * bgW / width.coerceAtLeast(1)
            val py = e.y * bgH / height.coerceAtLeast(1)
            poke(px, py)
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
