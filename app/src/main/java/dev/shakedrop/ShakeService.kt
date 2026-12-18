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
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

/**
 * Служба доступности:
 *  1. слушает акселерометр и ловит встряску;
 *  2. если сейчас открыт рабочий стол — находит иконки через дерево доступности;
 *  3. делает скриншот, показывает поверх экрана PhysicsOverlayView.
 *
 * Оверлей не закрывает верхнюю и нижнюю полосы (статус-бар с островом, жесты).
 * Пока открыта шторка или центр управления, оверлей прячется и сам возвращается.
 * Причина каждого закрытия записывается (см. lastNote), чтобы её можно было прочитать в приложении.
 */
class ShakeService : AccessibilityService(), SensorEventListener {

    companion object {
        private const val TAG = "ShakeDrop"
        private const val PREFS = "shakedrop"
        private const val POLL_MS = 150L

        @Volatile
        var instance: ShakeService? = null

        @Volatile
        var lastDump: String = "Дампа пока нет: встряхни телефон на рабочем столе или нажми тест."

        private val eventLog = ArrayList<String>()

        fun lastNote(ctx: Context): String =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("last", null) ?: "пока ничего не было"

        /** Всё, что нужно для разбора проблем: причина последнего закрытия, дамп иконок, события окон. */
        fun report(ctx: Context): String =
            "Последнее событие: ${lastNote(ctx)}\n\n$lastDump\nСобытия окон во время эффекта:\n" +
                eventLog.joinToString("\n")
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var windowManager: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var overlay: PhysicsOverlayView? = null
    private var overlayLp: WindowManager.LayoutParams? = null
    private var covering = true
    private var foreignStreak = 0
    private var busy = false

    // «недавние приложения» в HyperOS живут внутри лаунчера, поэтому ищем их в его дереве
    private var baselineRecents = false
    private var recentsNow = false
    private var pollCount = 0
    private var lastWindows = ""
    private val quickCheck = Runnable { overlay?.let { checkFocus(it) } }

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
                    dismiss("экран выключился")
                }
                Intent.ACTION_SCREEN_ON -> startSensors()
            }
        }
    }

    private val poller = object : Runnable {
        override fun run() {
            val v = overlay ?: return
            checkFocus(v)
            if (overlay != null) handler.postDelayed(this, POLL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        // Если прошлый эффект оборвался без нашей команды, значит, службу или процесс остановила система
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean("active", false)) {
            prefs.edit().putBoolean("active", false).apply()
            note("прошлый эффект оборвался без команды: службу или процесс остановила система")
        }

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
        dismiss("служба отключена")
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (overlay == null) return
        val pkg = event.packageName?.toString() ?: "?"
        val cls = event.className?.toString() ?: "?"
        eventLog.add("${stamp()} ${AccessibilityEvent.eventTypeToString(event.eventType)} $pkg $cls")
        if (eventLog.size > 25) eventLog.removeAt(0)

        // Сменилось окно в фокусе (шторка открылась или закрылась): проверяем сразу, не ждём опроса
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            handler.removeCallbacks(quickCheck)
            handler.postDelayed(quickCheck, 60)
        }

        // В HyperOS недавние приложения живут внутри лаунчера: узнаём их по названию класса
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            cls.contains("recent", ignoreCase = true)
        ) {
            dismiss("открыты недавние приложения ($pkg $cls)")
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
        baselineRecents = recentsOpen(root)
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

    /** Высота верхней (статус-бар, остров) и нижней (жесты, кнопки) полос, которые оверлей не закрывает. */
    private fun barInsets(): Pair<Int, Int> {
        val density = resources.displayMetrics.density
        val min = (24 * density).toInt()
        val ins = windowManager.maximumWindowMetrics.windowInsets
            .getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        return Pair(maxOf(ins.top, min), maxOf(ins.bottom, min))
    }

    private fun showOverlay(bmp: Bitmap, icons: List<Rect>) {
        try {
            val (top, bottom) = barInsets()
            val view = PhysicsOverlayView(this, bmp, icons, top, bottom) {
                handler.post { dismiss("двойной тап") }
            }
            val lp = WindowManager.LayoutParams(
                bmp.width,
                bmp.height - top - bottom,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = 0
            lp.y = top
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            windowManager.addView(view, lp)
            overlay = view
            overlayLp = lp
            covering = true
            foreignStreak = 0
            recentsNow = false
            pollCount = 0
            lastWindows = ""
            eventLog.clear()
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("active", true).apply()
            note("эффект запущен (полосы без оверлея: сверху $top px, снизу $bottom px)")
            handler.removeCallbacks(poller)
            handler.postDelayed(poller, 1000)
        } catch (t: Throwable) {
            Log.e(TAG, "overlay failed", t)
            say("Ошибка оверлея: ${t.javaClass.simpleName}")
        } finally {
            busy = false
        }
    }

    fun dismiss(reason: String = "закрыто") {
        val v = overlay ?: return
        overlay = null
        overlayLp = null
        handler.removeCallbacks(poller)
        v.stop()
        runCatching { windowManager.removeView(v) }
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("active", false).apply()
        note("эффект закрыт: $reason")
    }

    /**
     * Раз в 0,4 с смотрит, какое окно сейчас в фокусе:
     *  - рабочий стол или мы сами: оверлей показан;
     *  - системный интерфейс (шторка, центр управления): оверлей прячется и не ловит касания;
     *  - обычное приложение два раза подряд: эффект закрывается.
     */
    private fun checkFocus(v: PhysicsOverlayView) {
        val home = homePackage()
        pollCount++

        // Список окон пишем в отчёт, когда он меняется: по нему видно, чем является шторка, остров и недавние
        val sb = StringBuilder()
        for (w in windows) {
            val b = Rect()
            w.getBoundsInScreen(b)
            val title = w.title?.toString()
            sb.append("t=").append(w.type).append(" l=").append(w.layer)
                .append(if (w.isActive) " active" else "")
                .append(if (w.isFocused) " focus" else "")
                .append(" \"").append(title).append("\" ").append(b.toShortString()).append(" | ")
            if (title != null && title.contains("recent", ignoreCase = true)) {
                dismiss("недавние приложения (окно «$title»)")
                return
            }
        }
        val snapshot = sb.toString()
        if (snapshot != lastWindows) {
            lastWindows = snapshot
            eventLog.add("${stamp()} ОКНА: $snapshot")
            if (eventLog.size > 40) eventLog.removeAt(0)
        }

        val activeRoot = rootInActiveWindow
        val active = activeRoot?.packageName?.toString() ?: return

        // Недавние: ищем их узел в дереве лаунчера (раз в три опроса, дерево обходить дорого).
        // Работает, только если на обычном рабочем столе такого узла не было (baselineRecents).
        if (active == home && !baselineRecents && pollCount % 3 == 0) {
            recentsNow = recentsOpen(activeRoot)
        }
        when {
            active == home || active == packageName -> {
                foreignStreak = 0
                setCovering(!recentsNow, if (recentsNow) "открыты недавние приложения" else "в фокусе рабочий стол")
            }
            isSystemUi(active) -> {
                foreignStreak = 0
                setCovering(false, "в фокусе системный интерфейс ($active)")
            }
            else -> {
                foreignStreak++
                if (foreignStreak >= 2) dismiss("на экране приложение $active")
            }
        }
    }

    /** Есть ли в видимой части дерева узел с id вроде «recents» или «overview». */
    private fun recentsOpen(root: AccessibilityNodeInfo?): Boolean {
        var visited = 0
        fun scan(n: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (n == null || depth > 6 || visited > 150) return false
            visited++
            val id = n.viewIdResourceName
            if (id != null && n.isVisibleToUser &&
                (id.contains("recents", ignoreCase = true) || id.contains("overview", ignoreCase = true))
            ) {
                return true
            }
            for (i in 0 until n.childCount) {
                if (scan(n.getChild(i), depth + 1)) return true
            }
            return false
        }
        return scan(root, 0)
    }

    private fun setCovering(cover: Boolean, why: String) {
        val v = overlay ?: return
        val lp = overlayLp ?: return
        if (covering == cover) return
        covering = cover
        v.visibility = if (cover) View.VISIBLE else View.INVISIBLE
        lp.flags = if (cover) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager.updateViewLayout(v, lp) }
        note(if (cover) "оверлей показан: $why" else "оверлей спрятан: $why")
    }

    private fun isSystemUi(pkg: String): Boolean =
        pkg == "android" || pkg.contains("systemui") || pkg.contains("screenshot")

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
                    .append(" id=").append(node.viewIdResourceName)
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

    // ---------------------------------------------------------------- служебное

    private fun stamp(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    private fun note(text: String) {
        Log.d(TAG, text)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("last", "${stamp()} $text").apply()
    }

    private fun say(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
