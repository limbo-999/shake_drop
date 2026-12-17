package dev.shakedrop

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlin.math.sqrt

/**
 * Служба доступности:
 *  1. слушает акселерометр и ловит встряску;
 *  2. если сейчас открыт рабочий стол — находит иконки через дерево доступности;
 *  3. делает скриншот, показывает поверх экрана PhysicsOverlayView.
 */
class ShakeService : AccessibilityService(), SensorEventListener {

    companion object {
        private const val TAG = "ShakeDrop"

        @Volatile
        var instance: ShakeService? = null

        @Volatile
        var lastDump: String = "Дампа пока нет: встряхни телефон на рабочем столе или нажми тест."
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var windowManager: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var overlay: PhysicsOverlayView? = null
    private var busy = false

    // сглаженные показания акселерометра (для наклона)
    private var gx = 0f
    private var gy = 0f

    // детектор встряски
    private var lastHitAt = 0L
    private var hits = 0
    private var lastTriggerAt = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    stopSensors()
                    dismiss()
                }
                Intent.ACTION_SCREEN_ON -> startSensors()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(screenReceiver, filter)
        startSensors()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        stopSensors()
        runCatching { unregisterReceiver(screenReceiver) }
        dismiss()
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (overlay == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            // ушли с рабочего стола (открыли приложение и т.п.) — убираем оверлей.
            // Системные окна (шторка, скриншот) оверлей не закрывают.
            val system = pkg == "com.android.systemui" || (pkg?.contains("screenshot") == true)
            if (pkg != null && !system && pkg != homePackage() && pkg != packageName) dismiss()
        }
    }

    // ---------------------------------------------------------------- сенсоры

    private fun startSensors() {
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun stopSensors() {
        if (::sensorManager.isInitialized) sensorManager.unregisterListener(this)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]
        val y = e.values[1]
        val z = e.values[2]
        gx += 0.25f * (x - gx)
        gy += 0.25f * (y - gy)

        val current = overlay
        if (current != null) {
            current.setTilt(gx, gy)
            return
        }

        val g = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
        if (g < 2.6f) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHitAt < 120) return
        hits = if (now - lastHitAt < 700) hits + 1 else 1
        lastHitAt = now
        if (hits >= 3 && now - lastTriggerAt > 2000) {
            hits = 0
            lastTriggerAt = now
            trigger(silent = true)
        }
    }

    // ---------------------------------------------------------------- запуск эффекта

    fun triggerDelayed(ms: Long) {
        handler.postDelayed({ trigger(silent = false) }, ms)
    }

    private fun trigger(silent: Boolean) {
        if (overlay != null || busy) return
        val home = homePackage()
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != home) {
            if (!silent) say("Сначала открой рабочий стол")
            return
        }

        busy = true
        val icons = findIcons(root, home)
        if (icons.size < 3) {
            busy = false
            say("Найдено иконок: ${icons.size}. Открой ShakeDrop и скопируй дамп")
            return
        }

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    val bmp = hw?.copy(Bitmap.Config.ARGB_8888, true)
                    hw?.recycle()
                    buffer.close()
                    if (bmp == null) {
                        busy = false
                        say("Не удалось прочитать скриншот")
                        return
                    }
                    showOverlay(bmp, icons)
                }

                override fun onFailure(errorCode: Int) {
                    busy = false
                    say("Скриншот не удался (код $errorCode)")
                }
            }
        )
    }

    private fun showOverlay(bmp: Bitmap, icons: List<Rect>) {
        try {
            val view = PhysicsOverlayView(this, bmp, icons) { handler.post { dismiss() } }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            windowManager.addView(view, lp)
            overlay = view
        } catch (t: Throwable) {
            Log.e(TAG, "overlay failed", t)
            say("Ошибка оверлея: ${t.javaClass.simpleName}")
        } finally {
            busy = false
        }
    }

    fun dismiss() {
        val v = overlay ?: return
        overlay = null
        v.stop()
        runCatching { windowManager.removeView(v) }
    }

    // ---------------------------------------------------------------- поиск иконок

    private fun homePackage(): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager
            .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
    }

    /**
     * Ищет в дереве доступности лаунчера кликабельные элементы с подписью и размером,
     * похожим на иконку приложения. Заодно пишет полный дамп дерева в lastDump.
     */
    private fun findIcons(root: AccessibilityNodeInfo, pkg: String?): List<Rect> {
        val density = resources.displayMetrics.density
        val screen = windowManager.maximumWindowMetrics.bounds
        val found = ArrayList<Rect>()
        val dump = StringBuilder("launcher=$pkg screen=${screen.width()}x${screen.height()} density=$density\n")

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || found.size >= 80) return
            val r = Rect()
            node.getBoundsInScreen(r)
            val label = (node.text ?: node.contentDescription)?.toString()
            if (dump.length < 30000) {
                dump.append(" ".repeat(depth.coerceAtMost(30)))
                    .append(node.className).append(' ')
                    .append(r.toShortString())
                    .append(" click=").append(node.isClickable)
                    .append(" vis=").append(node.isVisibleToUser)
                    .append(" label=").append(label)
                    .append('\n')
            }

            val wDp = r.width() / density
            val hDp = r.height() / density
            val looksLikeIcon = node.isVisibleToUser &&
                node.isClickable &&
                !label.isNullOrBlank() &&
                wDp in 40f..140f &&
                hDp in 40f..170f &&
                r.left >= -2 && r.top >= -2 &&
                r.right <= screen.width() + 2 && r.bottom <= screen.height() + 2

            if (looksLikeIcon) {
                if (found.none { overlapsMostly(it, r) }) found.add(Rect(r))
                return
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }

        walk(root, 0)
        dump.append("\nНайдено иконок: ${found.size}\n")
        lastDump = dump.toString()
        Log.d(TAG, "icons found: ${found.size}")
        return found
    }

    private fun overlapsMostly(a: Rect, b: Rect): Boolean {
        val i = Rect()
        if (!i.setIntersect(a, b)) return false
        val inter = i.width().toLong() * i.height()
        val smaller = minOf(a.width().toLong() * a.height(), b.width().toLong() * b.height())
        return smaller > 0 && inter * 2 > smaller
    }

    private fun say(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
