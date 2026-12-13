package com.xmaci.tesladroid.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.xmaci.tesladroid.adb.AutoStartJob
import com.xmaci.tesladroid.adb.HelperClient
import com.xmaci.tesladroid.adb.PairingService
import com.xmaci.tesladroid.core.BlackBox
import com.xmaci.tesladroid.core.License
import com.xmaci.tesladroid.core.Prefs
import com.xmaci.tesladroid.core.Proto
import com.xmaci.tesladroid.session.CarLink
import com.xmaci.tesladroid.session.Machine
import com.xmaci.tesladroid.session.SessionService
import kotlin.concurrent.thread

/**
 * The phone screen: one big Start/Stop, the car address, and the setup steps with their state (✓ done,
 * ✗ to do). Everything else happens in the car.
 */
class MainActivity : Activity() {
    private companion object { const val REQ_VPN = 10; const val REQ_NOTIF = 11 }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var bigButton: Button
    private lateinit var events: TextView
    private val steps = ArrayList<Step>()
    @Volatile private var helperVersion = -1
    @Volatile private var helperBusy = ""
    private var startAfterVpn = false

    private inner class Step(val title: String, val state: () -> Pair<Boolean, String>, val action: String, val run: () -> Unit) {
        lateinit var mark: TextView; lateinit var text: TextView; lateinit var button: Button
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(c: Int, r: Int = 14) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        BlackBox.init(this)
        AutoStartJob.schedule(this)
        window.statusBarColor = Color.parseColor("#101317")
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(28)) }
        fun label(t: String, size: Float, color: String = "#E8EAED", bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = size; setTextColor(Color.parseColor(color)); if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        col.addView(label("TeslaDroid", 26f, bold = true))
        col.addView(label("v${BlackBox.version(this)}", 13f, "#8A9099"))
        status = label("", 17f).apply { setPadding(0, dp(14), 0, dp(10)) }
        col.addView(status)
        bigButton = Button(this).apply {
            textSize = 22f; setTextColor(Color.WHITE); isAllCaps = false; minHeight = dp(64)
            setOnClickListener { onBig() }
        }
        col.addView(bigButton, LinearLayout.LayoutParams(-1, dp(68)))
        col.addView(label("Адреса для браузера Tesla (один раз, у закладки) · Address for the Tesla browser:", 14f, "#A6ABB3").apply { setPadding(0, dp(16), 0, dp(4)) })
        col.addView(label(Prefs.CAR_URL, 19f, "#8FB4FF", true).apply {
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("url", Prefs.CAR_URL))
                Toast.makeText(this@MainActivity, "Скопійовано · Copied", Toast.LENGTH_SHORT).show()
            }
        })
        col.addView(label("Налаштування · Setup", 18f, bold = true).apply { setPadding(0, dp(22), 0, dp(6)) })

        steps += Step("1. Бездротове налагодження (сполучення) · Wireless debugging pairing",
            { Prefs.paired(this) to if (Prefs.paired(this)) "сполучено · paired" else "Параметри розробника → Бездротове налагодження → Сполучити за кодом; код вводиться у сповіщенні · enter the code in the notification" },
            "Сполучити · Pair") {
            PairingService.start(this)
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) } catch (_: Exception) {}
        }
        steps += Step("2. Помічник · Helper",
            { (helperVersion >= Proto.HELPER_VERSION) to when {
                helperBusy.isNotEmpty() -> helperBusy
                helperVersion >= Proto.HELPER_VERSION -> "працює v$helperVersion · running" + (Prefs.autoHelperLine(this).let { if (it.isEmpty()) "" else "\nавтозапуск · auto: $it" })
                helperVersion > 0 -> "старий v$helperVersion — оновиться сам · old, will update"
                else -> "не запущено: увімкніть бездротове налагодження (Wi‑Fi) і натисніть · not running: Wireless debugging on, then press"
            } }, "Запустити · Start") {
            helperBusy = "запуск… · starting…"
            thread { val r = HelperClient.ensure(this); BlackBox.add("help", "by hand: $r"); helperBusy = ""; helperVersion = HelperClient.version(this)
                ui.post { Toast.makeText(this, r.take(200), Toast.LENGTH_LONG).show() } }
        }
        steps += Step("3. Дозвіл VPN (адреса для машини) · VPN permission",
            { (VpnService.prepare(this) == null) to if (VpnService.prepare(this) == null) "надано · given" else "потрібен один раз · needed once" },
            "Дозволити · Allow") { VpnService.prepare(this)?.let { startActivityForResult(it, REQ_VPN) } }
        steps += Step("4. Tesla по Bluetooth (автостарт) · Tesla Bluetooth (auto start)",
            { (Prefs.carBtName(this) != null) to (Prefs.carBtName(this)?.let { "прив'язано: $it · linked" } ?: "старт сам, коли телефон з'єднається з машиною · starts by itself when the phone connects to the car") },
            "Прив'язати · Link") {
            if (Prefs.carBtName(this) != null) AlertDialog.Builder(this).setMessage("Відв'язати ${Prefs.carBtName(this)}? · Unlink?")
                .setPositiveButton("Так · Yes") { _, _ -> CarLink.unlink(this) }.setNegativeButton("Ні · No", null).show()
            else CarLink.link(this)
        }
        steps += Step("5. Робота у фоні без обмежень · Unrestricted background",
            { val ok = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName); ok to if (ok) "так · yes" else "Android може зупинити в дорозі · Android may stop it on the road" },
            "Дозволити · Allow") {
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
        }
        steps += Step("6. Ліцензія · Licence", {
            when (val s = License.state(this)) {
                is License.State.Active -> true to (s.untilMs?.let { "активна до · active until " + java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.US).format(java.util.Date(it - 1)) } ?: "активна · active")
                is License.State.Trial -> true to "пробний період: ${s.daysLeft} дн. · trial: ${s.daysLeft} days left"
                is License.State.Expired -> false to s.why
            } }, "Код · Code") { askCode() }

        for (s in steps) col.addView(stepView(s))

        col.addView(Button(this).apply {
            text = "📋 Звіт · Report"; isAllCaps = false; textSize = 16f
            setOnClickListener { report() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        col.addView(label("Останні події · Last events", 14f, "#A6ABB3").apply { setPadding(0, dp(14), 0, dp(4)) })
        events = label("", 11f, "#8A9099").apply { typeface = Typeface.MONOSPACE }
        col.addView(events)
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#101317")); addView(col) })
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
    }

    private fun stepView(s: Step): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(10), dp(10)); background = round(Color.parseColor("#1A1D22"))
        }
        s.mark = TextView(this).apply { textSize = 22f; setPadding(0, 0, dp(10), 0) }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply { text = s.title; textSize = 15f; setTextColor(Color.parseColor("#E8EAED")) })
        s.text = TextView(this).apply { textSize = 12.5f; setTextColor(Color.parseColor("#A6ABB3")) }
        texts.addView(s.text)
        s.button = Button(this).apply { text = s.action; isAllCaps = false; textSize = 13f; setOnClickListener { s.run() } }
        row.addView(s.mark); row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f)); row.addView(s.button)
        return LinearLayout(this).apply { setPadding(0, dp(5), 0, dp(5)); addView(row, LinearLayout.LayoutParams(-1, -2)) }
    }

    private fun onBig() {
        if (SessionService.phase != Machine.Phase.IDLE) { SessionService.stop(this, "Стоп у додатку · Stop in the app"); return }
        val vpn = VpnService.prepare(this)
        if (vpn != null) { startAfterVpn = true; startActivityForResult(vpn, REQ_VPN); return }
        SessionService.start(this, "app")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        when (req) {
            REQ_VPN -> if (res == RESULT_OK && startAfterVpn) { startAfterVpn = false; SessionService.start(this, "app") }
            CarLink.REQ_LINK -> if (res == RESULT_OK) CarLink.onResult(this, data)
        }
        refresh()
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        if (req == CarLink.REQ_BT && res.firstOrNull() == PackageManager.PERMISSION_GRANTED) CarLink.link(this)
    }

    private fun askCode() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val car = License.carCode(this)
        box.addView(TextView(this).apply {
            text = "Код машини · Car code: ${car ?: "— прив'яжіть Tesla (крок 4) · link the Tesla (step 4)"}\nКод телефона · Phone code: ${License.deviceCode(this@MainActivity)}"
            setTextIsSelectable(true); textSize = 14f
        })
        val input = EditText(this).apply { hint = "Код активації · Activation code"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS }
        box.addView(input)
        AlertDialog.Builder(this).setTitle("Ліцензія · Licence").setView(box)
            .setPositiveButton("Активувати · Activate") { _, _ ->
                val err = License.activate(this, input.text.toString())
                Toast.makeText(this, err ?: "Активовано ✓ · Activated", Toast.LENGTH_LONG).show(); refresh()
            }.setNegativeButton("Закрити · Close", null).show()
    }

    private fun report() {
        thread {
            BlackBox.add("help", "helper log:\n" + HelperClient.helperLog(this))
            val i = BlackBox.report(this, "phase ${SessionService.phase} · ${SessionService.status} · helper v${HelperClient.version(this)} · licence ${License.state(this)}")
            ui.post { if (i != null) startActivity(i) else Toast.makeText(this, "Не вдалося зберегти · Could not save", Toast.LENGTH_LONG).show() }
        }
    }

    private val refresher = object : Runnable { override fun run() { refresh(); ui.postDelayed(this, 1000) } }
    private var lastHelperCheck = 0L

    private fun refresh() {
        val now = System.currentTimeMillis()
        if (now - lastHelperCheck > 3000 && helperBusy.isEmpty()) { lastHelperCheck = now; thread { helperVersion = HelperClient.version(this) } }
        val phase = SessionService.phase
        status.text = SessionService.status
        val idle = phase == Machine.Phase.IDLE
        bigButton.text = if (idle) "▶  Старт · Start" else "■  Стоп · Stop"
        bigButton.background = round(Color.parseColor(if (idle) "#2A6FDB" else "#B3261E"), 18)
        for (s in steps) {
            val (ok, t) = s.state()
            s.mark.text = if (ok) "✓" else "✗"
            s.mark.setTextColor(Color.parseColor(if (ok) "#5BD07A" else "#F28B82"))
            s.text.text = t
        }
        events.text = BlackBox.tail(14).joinToString("\n")
    }

    override fun onResume() { super.onResume(); ui.post(refresher) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresher) }
}
