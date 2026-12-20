package com.xmaci.tesladroid.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import android.view.WindowInsets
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
 * The phone screen, top to bottom: the setup steps still to do (a step disappears once done), then Start/Stop
 * with the car address, then "More" (Tesla link, licence, helper, report, last events).
 */
class MainActivity : Activity() {
    private companion object { const val REQ_VPN = 10; const val REQ_NOTIF = 11; const val REQ_DEV = 12 }
    private var devOpenedAt = 0L
    /** Wireless debugging confirmed on by hand this session (only where Android hides its state). */
    @Volatile private var wdConfirmed = false

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var stepsBox: LinearLayout
    private lateinit var stepsTitle: TextView
    private lateinit var status: TextView
    private lateinit var bigButton: Button
    private lateinit var moreText: TextView
    private lateinit var mediaButton: Button
    private var shownMedia: SessionService.MediaOffer? = null
    private lateinit var btSwitch: android.widget.Switch
    private lateinit var events: TextView
    private var shownSteps = ""
    @Volatile private var helperVersion = -1
    @Volatile private var helperBusy = ""
    @Volatile private var hotspotBusy = ""
    private var startAfterVpn = false

    /** One setup step. [done] is checked every second; a done step is not shown. */
    private class Step(val id: String, val title: String, val hint: () -> String, val action: String,
                       val required: Boolean, val done: () -> Boolean, val second: Pair<String, () -> Unit>? = null,
                       val big: String? = null, val run: () -> Unit)

    private val steps = ArrayList<Step>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(c: Int, r: Int = 14) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat() }
    private fun label(t: String, size: Float, color: String = "#E8EAED", bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(Color.parseColor(color)); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; textSize = 14f; setOnClickListener { onClick() } }
    private fun open(vararg intents: Intent) {
        for (i in intents) try { startActivity(i); return } catch (_: Exception) {}
        Toast.makeText(this, "Не вдалося відкрити налаштування · Could not open settings", Toast.LENGTH_LONG).show()
    }

    // ---------- what the steps check ----------
    private fun global(name: String): String = try { Settings.Global.getString(contentResolver, name) ?: "null" } catch (e: Exception) { "✗${e.javaClass.simpleName}" }
    /**
     * Android 17 (QPR1 on Pixel) always answers 0 to apps for development_settings_enabled and adb_enabled, whatever
     * the real state (to stop banking apps refusing to run). So "1" is believed; "0" on Android 17+ is not: there
     * the step counts as done when anything proves developer options are on (Wireless debugging on, paired, the
     * helper running) or the person confirmed it.
     */
    private val devHidden = android.os.Build.VERSION.SDK_INT >= 37
    private fun devOptionsOn() = global(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) == "1" ||
        (devHidden && (Prefs.devConfirmed(this) || wirelessDebuggingOn() || Prefs.paired(this) || helperOk()))
    private fun wirelessDebuggingOn() = global("adb_wifi_enabled") == "1"
    private fun onWifi(): Boolean = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (_: Exception) { false }
    private fun helperOk() = helperVersion >= Proto.HELPER_VERSION
    private fun notifOk() = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun vpnOk() = VpnService.prepare(this) == null
    private fun batteryOk() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    private fun licenceOk() = License.state(this).canStart

    /**
     * A Settings page scrolled to one item and that item highlighted — what the Settings search does
     * (":settings:fragment_args_key"). Phones that do not support it just open the page.
     */
    private fun highlighted(action: String, key: String) = Intent(action)
        .putExtra(":settings:fragment_args_key", key)
        .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", key) })

    /** Developer options → Wireless debugging. */
    private fun wirelessDebuggingSettings() = highlighted(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, "toggle_adb_wireless")

    private fun buildSteps() {
        steps += Step("notif", "Дозволити сповіщення · Allow notifications",
            { "Код сполучення вводиться у сповіщенні, там же кнопка Стоп · The pairing code is typed in a notification" },
            "Дозволити · Allow", true, ::notifOk) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        // Developer options = one flag, Settings.Global.development_settings_enabled, which the app reads. Off →
        // Android hides «Developer options» from the menu (opening it says «enable developer options first»), and
        // tapping «Build number» 7 times turns it on again; «already a developer» shows only while it is on.
        steps += Step("dev", "Увімкнути параметри розробника · Turn on Developer options",
            { if (devHidden)
                "Відкриється «Про телефон»: торкніться «Номер збірки» 7 разів, введіть PIN. Android 17 не показує додаткам, чи вони ввімкнені, — " +
                "тож поверніться і натисніть «Готово». Не вимикайте їх потім: без них помічник зупиняється · Tap «Build number» 7 times, " +
                "come back and press «Done» (Android 17 hides this from apps). Keep them on"
              else "Відкриється «Про телефон»: торкніться «Номер збірки» 7 разів, введіть PIN і поверніться — крок зникне сам. " +
                "Samsung: «Відомості про ПЗ» → «Номер збірки»; Xiaomi: «Версія ОС». Не вимикайте їх потім · Tap «Build number» 7 times, come back. Keep them on" },
            "Номер збірки", true, ::devOptionsOn,
            if (devHidden) "Готово ✓" to { Prefs.setDevConfirmed(this, true); BlackBox.add("ui", "developer options: confirmed by hand (Android 17 hides them)"); refresh() } else null) {
            open(highlighted(Settings.ACTION_DEVICE_INFO_SETTINGS, "build_number"), Intent(Settings.ACTION_SETTINGS))
        }
        steps += Step("wifi", "Підключитися до Wi‑Fi · Connect to Wi‑Fi",
            { "Бездротове налагодження працює лише через Wi‑Fi (вдома). Потрібно тільки для запуску помічника · Wireless debugging needs Wi‑Fi, only to start the helper" },
            "Wi‑Fi", true, { helperOk() || onWifi() }) { open(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        // Wireless debugging: its switch, then pairing with a code — two steps. Its state (adb_wifi_enabled) is still
        // readable on Android 17; if a phone hides it too, «Done» confirms it by hand.
        steps += Step("wdebug", "Увімкнути бездротове налагодження · Turn on Wireless debugging",
            { "Відкриються «Параметри розробника» з підсвіченим рядком «Бездротове налагодження»: увімкніть його перемикач і дозвольте для цієї мережі Wi‑Fi " +
                "(«Завжди дозволяти»). Поверніться — крок зникне сам · Turn on the «Wireless debugging» switch, allow it on this Wi‑Fi (Always allow), come back" },
            "Увімкнути · Turn on", true, { wirelessDebuggingOn() || helperOk() || wdConfirmed },
            if (devHidden) "Готово ✓" to { wdConfirmed = true; BlackBox.add("ui", "wireless debugging: confirmed by hand"); refresh() } else null) {
            if (!devOptionsOn()) { Toast.makeText(this, "Спершу параметри розробника (крок вище) · Developer options first", Toast.LENGTH_LONG).show(); return@Step }
            openDevSettings()
        }
        steps += Step("pair", "Сполучити з кодом · Pair with a code",
            { "Відкриються «Параметри розробника»: торкніться самого рядка «Бездротове налагодження» (не перемикача) → «Сполучити пристрій за кодом». " +
                "Тоді вгорі з'явиться сповіщення TeslaDroid: потягніть його вниз, «Ввести код» і введіть 6 цифр з екрана · " +
                "Tap the «Wireless debugging» row (not its switch) → «Pair device with pairing code», then type the 6 digits in the TeslaDroid notification" },
            "Сполучити · Pair", true, { Prefs.paired(this) }) {
            if (!devOptionsOn()) { Toast.makeText(this, "Спершу параметри розробника (крок вище) · Developer options first", Toast.LENGTH_LONG).show(); return@Step }
            PairingService.start(this)
            openWirelessDebugging()
        }
        steps += Step("helper", "Запустити помічника · Start the helper",
            { when {
                helperBusy.isNotEmpty() -> helperBusy
                helperVersion in 1 until Proto.HELPER_VERSION -> "Старий помічник v$helperVersion — натисніть, оновиться · Old helper, press to update"
                !wirelessDebuggingOn() -> "Увімкніть «Бездротове налагодження» і натисніть. Далі він працює до перезавантаження телефона, а після нього запускається сам на Wi‑Fi · Turn on Wireless debugging and press"
                else -> "Працює до перезавантаження телефона; після нього запускається сам на Wi‑Fi · Runs until the phone restarts, then restarts itself on Wi‑Fi"
            } }, "Запустити · Start", true, ::helperOk) {
            if (helperBusy.isNotEmpty()) return@Step
            helperBusy = "Запуск… · Starting…"
            thread {
                val r = HelperClient.ensure(this); BlackBox.add("help", "by hand: $r")
                helperVersion = HelperClient.version(this); helperBusy = ""
                ui.post { Toast.makeText(this, r.take(200), Toast.LENGTH_LONG).show(); refresh() }
            }
        }
        steps += Step("hotspot", "Перевірити роздачу Wi‑Fi · Check the hotspot",
            { when {
                hotspotBusy.isNotEmpty() -> hotspotBusy
                Prefs.hotspotLine(this).isNotEmpty() -> "✗ ${Prefs.hotspotLine(this)}"
                else -> "TeslaDroid сам вмикає роздачу на Старт і вимикає на Стоп. Перевірте вдома: увімкнеться на кілька секунд і вимкнеться · " +
                    "TeslaDroid switches the hotspot on at Start and off at Stop. Check it now: on for a few seconds, then off"
            } }, "Перевірити · Check", true, { Prefs.hotspotOk(this) },
            "Вмикатиму сам" to { Prefs.setHotspotCheck(this, true, "вмикаєте вручну перед поїздкою · switched on by hand"); BlackBox.add("ui", "hotspot: by hand"); refresh() }) { checkHotspot() }
        steps += Step("vpn", "Дозволити VPN (адреса для машини) · Allow VPN (car address)",
            { "Лише локальна адреса 7.7.7.8 для браузера Tesla; ваш інтернет не йде через неї · Only a local address for the Tesla browser; your internet does not go through it" },
            "Дозволити · Allow", true, ::vpnOk) { VpnService.prepare(this)?.let { startActivityForResult(it, REQ_VPN) } }
        steps += Step("battery", "Робота у фоні без обмежень · Unrestricted background",
            { "Інакше Android може зупинити TeslaDroid у дорозі · Otherwise Android may stop it on the road" },
            "Дозволити · Allow", true, ::batteryOk) {
            open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        steps += Step("licence", "Ліцензія · Licence",
            { (License.state(this) as? License.State.Expired)?.why ?: "" }, "Код · Code", true, ::licenceOk) { askCode() }
        steps += Step("bt", "Автозапуск по Bluetooth (необов'язково) · Auto start",
            { "Сідаєте в Tesla — TeslaDroid запускається сам · Get in the Tesla — TeslaDroid starts by itself" },
            "Увімкнути · Turn on", false, { Prefs.carBtName(this) != null || Prefs.btDeclined(this) },
            "Не потрібно" to { Prefs.setBtDeclined(this, true); BlackBox.add("ui", "bluetooth auto start: declined"); refresh() }) {
            // Shown once: after this choice the step does not come back (the switch in More stays).
            Prefs.setBtDeclined(this, true); CarLink.link(this)
        }
        steps += Step("car", "Перший раз у машині · First time in the car",
            { "1. Натисніть Старт нижче.\n2. У Tesla підключіться до Wi‑Fi роздачі телефона.\n3. У браузері Tesla наберіть цю адресу — відкриється екран телефона. " +
                "Додайте її в закладки, щоб далі відкривати одним дотиком.\n" +
                "Start below · in the Tesla join the phone's hotspot · type this address in its browser · bookmark it" },
            "Готово ✓", false, { Prefs.carSeen(this) }, big = Prefs.CAR_URL) {
            Prefs.setCarSeen(this); BlackBox.add("ui", "first time in the car: done by hand"); refresh()
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // The app opened while the Tesla is on Bluetooth and nothing runs (after an update or a crash): start.
        if (com.xmaci.tesladroid.session.SessionService.phase == com.xmaci.tesladroid.session.Machine.Phase.IDLE)
            Thread { if (com.xmaci.tesladroid.session.CarLink.carConnectedNow(this)) runOnUiThread {
                BlackBox.add("sess", "app opened while the Tesla is on Bluetooth: starting"); com.xmaci.tesladroid.session.SessionService.start(this, "bt") } }.start()
        BlackBox.init(this)
        AutoStartJob.schedule(this)
        buildSteps()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(12), dp(18), dp(28)) }
        col.addView(label("TeslaDroid", 26f, bold = true))
        col.addView(label("v${BlackBox.version(this)}", 13f, "#8A9099"))

        stepsTitle = label("Налаштування · Setup", 18f, bold = true).apply { setPadding(0, dp(18), 0, dp(4)) }
        col.addView(stepsTitle)
        stepsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(stepsBox)

        status = label("", 17f).apply { setPadding(0, dp(18), 0, dp(10)) }
        col.addView(status)
        bigButton = Button(this).apply { textSize = 22f; setTextColor(Color.WHITE); isAllCaps = false; setOnClickListener { onBig() } }
        col.addView(bigButton, LinearLayout.LayoutParams(-1, dp(68)))
        col.addView(label("Адреса для браузера Tesla · Address for the Tesla browser:", 14f, "#A6ABB3").apply { setPadding(0, dp(14), 0, dp(2)) })
        col.addView(label(Prefs.CAR_URL, 21f, "#8FB4FF", true))

        col.addView(label("Додатково · More", 18f, bold = true).apply { setPadding(0, dp(26), 0, dp(6)) })
        moreText = label("", 13.5f, "#A6ABB3")
        col.addView(moreText)
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        btSwitch = android.widget.Switch(this).apply {
            text = "Автозапуск по Bluetooth · Auto start"; textSize = 15f; setTextColor(Color.parseColor("#E8EAED"))
            // Green when on, grey when off: plainly visible which it is.
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = android.content.res.ColorStateList(states, intArrayOf(Color.parseColor("#3DDC84"), Color.parseColor("#9AA0A6")))
            trackTintList = android.content.res.ColorStateList(states, intArrayOf(Color.parseColor("#1E7F45"), Color.parseColor("#3A3F47")))
            setPadding(0, dp(6), 0, dp(6))
            setOnClickListener { onBtSwitch(isChecked) }
        }
        col.addView(btSwitch, col.childCount - 0)
        row1.addView(button("Tesla") { teslaLink() }, LinearLayout.LayoutParams(0, -2, 1f))
        row1.addView(button("Ліцензія · Licence") { askCode() }, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(row1)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(button("↻ Помічник · Helper") { restartHelper() }, LinearLayout.LayoutParams(0, -2, 1f))
        row2.addView(button("📋 Звіт · Report") { report() }, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(row2)
        mediaButton = button("") {
            val offer = shownMedia ?: return@button
            if (offer.enabled) {
                SessionService.acceptMedia(offer, false)
                refresh()
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Медіа · Media")
                    .setMessage("Код на екрані авто має збігатися: ${offer.code}. Дозволити керування відтворенням до від’єднання?\nMatch this code in the car. Allow playback controls until disconnect?")
                    .setNegativeButton("Скасувати · Cancel", null)
                    .setPositiveButton("Дозволити · Allow") { _, _ ->
                        if (!SessionService.acceptMedia(offer, true))
                            Toast.makeText(this, "З’єднання змінилося · Connection changed", Toast.LENGTH_SHORT).show()
                        refresh()
                    }.show()
            }
        }
        mediaButton.filterTouchesWhenObscured = true
        mediaButton.visibility = View.GONE
        col.addView(mediaButton)

        col.addView(label("Останні події · Last events", 13f, "#8A9099").apply { setPadding(0, dp(14), 0, dp(4)) })
        events = label("", 10.5f, "#8A9099").apply { typeface = Typeface.MONOSPACE }
        col.addView(events)

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#101317")); addView(col) }
        // Android 15+ draws under the status bar: keep the content below it.
        scroll.setOnApplyWindowInsetsListener { v, ins ->
            val bars = ins.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); ins
        }
        setContentView(scroll)
    }

    /** The steps still to do; rebuilt only when that list changes. */
    private fun drawSteps() {
        val todo = steps.filter { !it.done() }
        val key = todo.joinToString(",") { it.id }
        if (key != shownSteps) {
            BlackBox.add("ui", "steps to do: ${key.ifEmpty { "none" }} · development_settings_enabled=${global(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)} " +
                "adb_enabled=${global(Settings.Global.ADB_ENABLED)} adb_wifi_enabled=${global("adb_wifi_enabled")} sdk=${android.os.Build.VERSION.SDK_INT} confirmed=${Prefs.devConfirmed(this)} paired=${Prefs.paired(this)} helper=v$helperVersion")
            shownSteps = key
            stepsBox.removeAllViews()
            todo.forEachIndexed { i, s -> stepsBox.addView(stepView(s, i + 1)) }
        }
        for (i in 0 until stepsBox.childCount) {
            val v = stepsBox.getChildAt(i)
            val s = todo.getOrNull(i) ?: continue
            (v.findViewWithTag<TextView>("hint"))?.text = s.hint()
        }
        val needed = todo.count { it.required }
        stepsTitle.text = when {
            todo.isEmpty() -> "✓ Усе налаштовано · All set"
            needed == 0 -> "Налаштування · Setup ✓  (лишилось необов'язкове · optional left)"
            else -> "Налаштування · Setup — лишилось $needed · $needed left"
        }
    }

    /** [n] 1 = the step to do now: its button is green. */
    private fun stepView(s: Step, n: Int): View {
        // Title, description, then the buttons under it (full width for the text, no empty column).
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = if (n == 1) GradientDrawable().apply {
                setColor(Color.parseColor("#1F2329")); cornerRadius = dp(14).toFloat(); setStroke(dp(2), Color.parseColor("#2E9D4F"))
            } else round(Color.parseColor(if (s.required) "#1F2329" else "#1A1D22"))
        }
        card.addView(label("$n. ${s.title}", 15.5f, if (s.required) "#E8EAED" else "#C4C7CC"))
        card.addView(label(s.hint(), 12.5f, "#A6ABB3").apply { tag = "hint"; setPadding(0, dp(3), 0, dp(8)) })
        s.big?.let { card.addView(label(it, 21f, "#8FB4FF", true).apply { setTextIsSelectable(true); setPadding(0, 0, 0, dp(10)) }) }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun styled(b: Button, green: Boolean) = b.apply {
            setTextColor(Color.WHITE); background = round(Color.parseColor(if (green) "#2E9D4F" else "#3A3F47"), 12)
            setPadding(dp(16), 0, dp(16), 0); minHeight = dp(44)
        }
        buttons.addView(styled(button(s.action) { BlackBox.add("ui", "pressed: ${s.id}"); s.run() }, n == 1), LinearLayout.LayoutParams(-2, -2))
        s.second?.let { (t, f) ->
            buttons.addView(styled(button(t) { BlackBox.add("ui", "pressed: ${s.id} · $t"); f() }, false),
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) })
        }
        card.addView(buttons)
        return LinearLayout(this).apply { setPadding(0, dp(5), 0, dp(5)); addView(card, LinearLayout.LayoutParams(-1, -2)) }
    }

    /**
     * Opens Developer options and finds out whether they are on: Android 17 hides that from apps, but with them
     * off Settings only says «Please enable developer options first» and closes at once. Back in under 1.5 s =
     * off → the «Done» on the developer-options step is forgotten and the step shows again.
     */
    private fun openDevSettings() {
        devOpenedAt = android.os.SystemClock.uptimeMillis(); devDirect = false
        try { startActivityForResult(wirelessDebuggingSettings(), REQ_DEV) } catch (_: Exception) { open(Intent(Settings.ACTION_SETTINGS)) }
    }

    /**
     * The «Wireless debugging» page itself, «Pair device with pairing code» highlighted — one tap closer than the
     * Developer options list. No public way to open it: Settings' own fragment extra, which some phones refuse
     * (Settings then closes at once — or shows an error). Closed in under 1.5 s → the usual list instead.
     */
    private var devDirect = false
    private fun openWirelessDebugging() {
        val args = Bundle().apply { putString(":settings:fragment_args_key", "adb_pair_method_code_pref") }
        val i = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:show_fragment", "com.android.settings.development.WirelessDebuggingFragment")
            .putExtra(":settings:show_fragment_args", args)
            .putExtra(":settings:fragment_args_key", "adb_pair_method_code_pref")
        devOpenedAt = android.os.SystemClock.uptimeMillis(); devDirect = true
        try { startActivityForResult(i, REQ_DEV) } catch (e: Exception) { BlackBox.add("ui", "wireless debugging page: ${e.javaClass.simpleName}"); openDevSettings() }
    }

    private fun devSettingsReturned() {
        val ms = android.os.SystemClock.uptimeMillis() - devOpenedAt
        BlackBox.add("ui", "${if (devDirect) "wireless debugging page (direct)" else "developer options page"} closed after $ms ms")
        if (devDirect && ms < 1500) {
            // Refused (or developer options off): the usual list decides which.
            BlackBox.add("ui", "direct wireless debugging page refused → developer options list", true)
            openDevSettings(); return
        }
        if (devDirect) return
        if (ms < 1500) {
            Prefs.setDevConfirmed(this, false); wdConfirmed = false
            Toast.makeText(this, "Параметри розробника вимкнені — увімкніть їх знову (крок 1) · Developer options are off", Toast.LENGTH_LONG).show()
        }
    }


    private fun onBig() {
        if (SessionService.phase != Machine.Phase.IDLE) { SessionService.stop(this, "Стоп у додатку · Stop in the app"); return }
        val missing = steps.firstOrNull { it.required && !it.done() }
        if (missing != null) { Toast.makeText(this, "Спершу: ${missing.title}", Toast.LENGTH_LONG).show(); return }
        val vpn = VpnService.prepare(this)
        if (vpn != null) { startAfterVpn = true; startActivityForResult(vpn, REQ_VPN); return }
        SessionService.start(this, "app")
    }

    /** The «Auto start by Bluetooth» tick in More: on → link the Tesla; off → unlink, and no setup step for it. */
    private fun onBtSwitch(on: Boolean) {
        BlackBox.add("ui", "bluetooth auto start switch: $on")
        Prefs.setBtDeclined(this, true)          // the setup step is not shown again once the switch was used
        if (on) CarLink.link(this)
        else { if (Prefs.carBtName(this) != null) CarLink.unlink(this); Prefs.setBtDeclined(this, true) }
        refresh()
    }

    private fun teslaLink() {
        val name = Prefs.carBtName(this)
        if (name == null) { CarLink.link(this); return }
        AlertDialog.Builder(this).setMessage("Прив'язано: $name · Linked").setPositiveButton("Відв'язати · Unlink") { _, _ -> CarLink.unlink(this); refresh() }
            .setNeutralButton("Інша Tesla · Another") { _, _ -> CarLink.link(this) }.setNegativeButton("Закрити · Close", null).show()
    }

    /**
     * Setup check of the hotspot: on through the helper (band for the car seen last; MCU1/unknown → 2.4 GHz), seen
     * up on the phone, its name read, then off again (settings put back). A hotspot already on is only read.
     */
    private fun checkHotspot() {
        if (hotspotBusy.isNotEmpty()) return
        if (SessionService.phase != Machine.Phase.IDLE) { Toast.makeText(this, "Спершу Стоп · Stop first", Toast.LENGTH_LONG).show(); return }
        hotspotBusy = "Вмикаю роздачу… · Switching it on…"
        thread {
            val band = com.xmaci.tesladroid.core.CarProfile.of(Prefs.lastCar(this)).band
            val wasOn = com.xmaci.tesladroid.session.Net.hotspotOn(this)
            var ok: Boolean; var line: String
            if (wasOn) {
                ok = true; line = HelperClient.apText(HelperClient.apInfo(this)) + " (вже була ввімкнена · already on)"
            } else {
                val r = HelperClient.hotspot(this, true, band)
                ok = com.xmaci.tesladroid.session.Net.waitHotspot(true, 8000, this)
                val info = HelperClient.apText(HelperClient.apInfo(this))
                hotspotBusy = "Вимикаю… · Switching it off…"
                HelperClient.hotspot(this, false, 0)
                com.xmaci.tesladroid.session.Net.waitHotspot(false, 6000, this)
                line = if (ok) info else "не ввімкнулася · did not come on: $r"
            }
            BlackBox.add("hot", "setup check: ${if (ok) "ok" else "FAILED"} · $line", !ok)
            Prefs.setHotspotCheck(this, ok, line)
            hotspotBusy = ""
            ui.post {
                Toast.makeText(this, if (ok) "Роздача працює ✓ · $line" else "Роздача не ввімкнулася — див. крок · Hotspot failed", Toast.LENGTH_LONG).show()
                refresh()
            }
        }
    }

    private fun restartHelper() {
        Toast.makeText(this, "Перевіряю помічника… · Checking the helper…", Toast.LENGTH_SHORT).show()
        thread {
            val r = HelperClient.ensure(this); helperVersion = HelperClient.version(this)
            BlackBox.add("help", "by hand: $r")
            ui.post { Toast.makeText(this, r.take(200), Toast.LENGTH_LONG).show(); refresh() }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        when (req) {
            REQ_DEV -> devSettingsReturned()
            REQ_VPN -> if (res == RESULT_OK && startAfterVpn) { startAfterVpn = false; SessionService.start(this, "app") }
            CarLink.REQ_LINK -> if (res == RESULT_OK) CarLink.onResult(this, data)
            CarLink.REQ_BT_ON -> if (CarLink.bluetoothOn(this)) CarLink.link(this)
                else Toast.makeText(this, "Bluetooth вимкнено — прив'язка неможлива · Bluetooth is off", Toast.LENGTH_LONG).show()
        }
        refresh()
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        if (req == CarLink.REQ_BT && res.firstOrNull() == PackageManager.PERMISSION_GRANTED) CarLink.link(this)
        if (req == REQ_NOTIF && res.firstOrNull() != PackageManager.PERMISSION_GRANTED)
            open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        refresh()
    }

    private fun askCode() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        box.addView(TextView(this).apply {
            text = "${licenceLine()}\n\nКод машини · Car code: ${License.carCode(this@MainActivity) ?: "— прив'яжіть Tesla · link the Tesla"}\n" +
                "Код телефона · Phone code: ${License.deviceCode(this@MainActivity)}"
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

    private fun licenceLine(): String = when (val s = License.state(this)) {
        is License.State.Active -> s.untilMs?.let { "активна до · active until " + java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.US).format(java.util.Date(it - 1)) } ?: "активна · active"
        is License.State.Trial -> "пробний період: ${s.daysLeft} дн. · trial: ${s.daysLeft} days left"
        is License.State.Expired -> s.why
    }

    private fun report() {
        thread {
            HelperClient.helperLog(this).lines().filter { it.isNotBlank() }.takeLast(40).forEach { BlackBox.add("help", "  helper: $it") }
            val i = BlackBox.report(this, "phase ${SessionService.phase} · ${SessionService.status} · helper v${HelperClient.version(this)} · licence ${License.state(this)}")
            ui.post { if (i != null) startActivity(i) else Toast.makeText(this, "Не вдалося зберегти · Could not save", Toast.LENGTH_LONG).show() }
        }
    }

    private val refresher = object : Runnable { override fun run() { refresh(); ui.postDelayed(this, 1000) } }
    private var lastHelperCheck = 0L

    private fun refresh() {
        val now = System.currentTimeMillis()
        if (now - lastHelperCheck > 3000 && helperBusy.isEmpty()) { lastHelperCheck = now; thread { helperVersion = HelperClient.version(this) } }
        drawSteps()
        val phase = SessionService.phase
        val idle = phase == Machine.Phase.IDLE
        val ready = steps.none { it.required && !it.done() }
        status.text = if (idle && !ready) "Завершіть налаштування вище · Finish the setup above" else SessionService.status
        bigButton.text = if (idle) "▶  Старт · Start" else "■  Стоп · Stop"
        bigButton.background = round(Color.parseColor(when { !idle -> "#B3261E"; ready -> "#2A6FDB"; else -> "#3A3F47" }), 18)
        btSwitch.isChecked = Prefs.carBtName(this) != null
        moreText.text = "Tesla: ${Prefs.carBtName(this) ?: "не прив'язано · not linked"}" +
            (if (Prefs.carBtName(this) != null && !CarLink.bluetoothOn(this)) " — ⚠ Bluetooth вимкнено, автозапуск не спрацює · Bluetooth is off" else "") + "\n" +
            "Роздача · Hotspot: ${if (Prefs.hotspotOk(this)) Prefs.hotspotLine(this) else "не перевірено · not checked"}\n" +
            "Ліцензія · Licence: ${licenceLine()}\n" +
            "Помічник · Helper: ${if (helperOk()) "v$helperVersion" else if (helperVersion > 0) "старий · old v$helperVersion" else "не запущено · not running"}" +
            Prefs.autoHelperLine(this).let { if (it.isEmpty()) "" else "\nАвтозапуск · Auto start: $it" } +
            "\nОстання машина · Last car: ${Prefs.lastCar(this)}"
        val offer = SessionService.mediaOffer()
        shownMedia = offer
        mediaButton.visibility = if (offer == null) View.GONE else View.VISIBLE
        if (offer != null) mediaButton.text = if (offer.enabled) "Вимкнути керування медіа · Disable media controls"
            else "Керування медіа · Media controls · ${offer.code}"
        events.text = BlackBox.tail(12).joinToString("\n")
    }

    override fun onResume() { super.onResume(); shownSteps = "?"; ui.post(refresher) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresher) }
}
