package dev.shakedrop

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (20 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            // targetSdk 35: окно рисуется под системными панелями, учитываем отступы
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(pad + b.left, pad + b.top, pad + b.right, pad + b.bottom)
                insets
            }
        }

        status = TextView(this).apply { textSize = 16f }
        column.addView(status)
        column.addView(TextView(this).apply {
            text = HELP
            setPadding(0, pad / 2, 0, pad / 2)
        })
        column.addView(button("1. Включить службу (Спец. возможности)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        column.addView(button("Пункт серый? Разрешить ограниченные настройки") {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        })
        column.addView(button("2. Тест: иконки упадут через 3 секунды") { runTest() })
        column.addView(button("Скопировать отчёт (дамп иконок и события)") { copyReport() })

        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onResume() {
        super.onResume()
        val service = if (ShakeService.instance != null) "Служба: работает ✓" else "Служба: не включена ✗"
        status.text = "$service\nПоследнее событие: ${ShakeService.lastNote(this)}"
    }

    private fun runTest() {
        val service = ShakeService.instance
        if (service == null) {
            toast("Сначала включи службу")
            return
        }
        service.triggerDelayed(3000)
        moveTaskToBack(true) // уходим на рабочий стол
    }

    private fun copyReport() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ShakeDrop report", ShakeService.report(this)))
        toast("Отчёт скопирован")
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val HELP = """Как пользоваться:
• Включи ShakeDrop в «Специальных возможностях». Если пункт недоступен, нажми кнопку «Разрешить ограниченные настройки», потом в меню ⋮ выбери «Разрешить ограниченные настройки».
• В настройках батареи для ShakeDrop поставь «Без ограничений» и включи автозапуск, иначе HyperOS убьёт службу.
• На рабочем столе встряхни телефон 3 раза (или нажми тест). Иконки упадут, наклоняй телефон, чтобы их двигать. Касание расталкивает иконки.
• Статус-бар, остров и нижняя полоса остаются рабочими. Шторка и центр управления временно прячут эффект.
• Двойной тап по экрану плавно возвращает всё как было."""
    }
}
