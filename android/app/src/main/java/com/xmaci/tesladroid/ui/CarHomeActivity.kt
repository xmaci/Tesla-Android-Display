package com.xmaci.tesladroid.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.xmaci.tesladroid.car.Apps
import com.xmaci.tesladroid.session.SessionService
import kotlin.concurrent.thread

/**
 * The home screen ON the car screen (MCU1, as in 1.x): opened there by the helper, drawn by the phone, so the
 * car only gets a picture — no page of icons for MCU1's browser to load. The whole screen is apps; a thin strip ⌄
 * at the top slides down a panel: search (the keyboard opens on the car screen), All / ★ Favourites / Recent and the
 * tile size. The panel hides by itself when an app is opened, the apps are scrolled or the dimmed area is tapped.
 * ■ opens on Recent (long press closes an app); elsewhere long press pins / unpins a favourite.
 */
class CarHomeActivity : Activity() {
    companion object {
        const val COMPONENT = "com.xmaci.tesladroid/com.xmaci.tesladroid.ui.CarHomeActivity"
        /** Set before the car screen opens this activity: ■ (recent apps) or ● (home). */
        @Volatile var recentMode = false
        /** Tile size: s (compact, many apps), m, l (big, few columns — MCU1's small screen). */
        @Volatile var size = "m"
        private fun icon(sz: String) = when (sz) { "s" -> 44; "l" -> 72; else -> 56 }
        private fun column(sz: String) = when (sz) { "s" -> 80; "l" -> 120; else -> 96 }
        private fun text(sz: String) = when (sz) { "s" -> 12f; "l" -> 16f; else -> 13f }
    }

    private data class App(val label: String, val component: String, val icon: Drawable?)

    private var all: List<App> = emptyList()
    private var shown: List<App> = emptyList()
    private lateinit var grid: GridView
    private lateinit var title: TextView
    private lateinit var search: EditText
    private lateinit var panel: LinearLayout
    private lateinit var scrim: View
    private val chips = LinkedHashMap<String, TextView>()
    private val sizeChips = LinkedHashMap<String, TextView>()
    /** all | fav | rec — ■ opens with rec, ● with all. */
    private var filter = "all"
    private var panelOpen = false

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private val green = Color.parseColor("#3DDC84")
    private val line = Color.parseColor("#3A4048")

    private fun chip(text: String, big: Boolean, onTap: () -> Unit) = TextView(this).apply {
        this.text = text; textSize = if (big) 16f else 14f; gravity = Gravity.CENTER
        setPadding(dp(if (big) 18 else 12), 0, dp(if (big) 18 else 12), 0)
        minHeight = dp(if (big) 44 else 36); isClickable = true; setOnClickListener { onTap() }
    }
    private fun paint(v: TextView, on: Boolean, filled: Boolean) {
        v.setTextColor(if (on && filled) Color.parseColor("#0B1A10") else if (on) green else Color.parseColor("#E8EAED"))
        v.background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat(); setStroke(dp(1), if (on) green else line)
            setColor(if (on && filled) green else Color.TRANSPARENT)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setShowWhenLocked(true)
        val bg = Color.parseColor("#111316")
        // A thin strip at the top opens the panel (search, filters, tile size): the rest of the screen is the apps.
        val handle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; isClickable = true
            contentDescription = "Меню · Menu"
            addView(View(context).apply { background = GradientDrawable().apply { setColor(Color.parseColor("#5F6670")); cornerRadius = dp(3).toFloat() } }, LinearLayout.LayoutParams(dp(56), dp(5)))
            addView(TextView(context).apply { text = "⌄"; textSize = 18f; setTextColor(Color.parseColor("#9AA0A6")); setPadding(dp(8), 0, 0, dp(6)) })
            setOnClickListener { setPanel(!panelOpen) }
        }
        title = TextView(this).apply { setTextColor(Color.parseColor("#9AA0A6")); textSize = 14f; setPadding(dp(6), 0, 0, dp(2)) }
        grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT; columnWidth = dp(column(size)); stretchMode = GridView.STRETCH_COLUMN_WIDTH
            verticalSpacing = dp(10); setPadding(0, dp(8), 0, dp(8)); clipToPadding = false
            setOnItemClickListener { _, _, pos, _ -> setPanel(false); shown.getOrNull(pos)?.let { SessionService.launchOnCar(it.component) } }
            setOnItemLongClickListener { _, _, pos, _ ->
                val a = shown.getOrNull(pos) ?: return@setOnItemLongClickListener true
                if (filter == "rec") {
                    SessionService.closeOnCar(a.component); Apps.removeRecent(this@CarHomeActivity, a.component)
                    Toast.makeText(this@CarHomeActivity, "✕ ${a.label}", Toast.LENGTH_SHORT).show()
                    grid.postDelayed({ show() }, 300)
                } else {
                    val on = Apps.toggleFavourite(this@CarHomeActivity, a.component)
                    Toast.makeText(this@CarHomeActivity, if (on) "★ ${a.label}" else "☆ ${a.label}", Toast.LENGTH_SHORT).show()
                    SessionService.appsChanged(); show()
                }
                true
            }
            // Scrolling the apps means work: the panel goes away by itself.
            setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
                override fun onScrollStateChanged(v: android.widget.AbsListView?, st: Int) { if (st == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) setPanel(false) }
                override fun onScroll(v: android.widget.AbsListView?, f: Int, n: Int, t: Int) {}
            })
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(dp(12), 0, dp(12), 0)
            addView(handle, LinearLayout.LayoutParams(-1, dp(32)))
            addView(title)
            addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        scrim = View(this).apply { setBackgroundColor(Color.argb(115, 0, 0, 0)); visibility = View.GONE; isClickable = true; setOnClickListener { setPanel(false) } }
        search = EditText(this).apply {
            hint = "Пошук додатка · Search apps"; textSize = 18f; setSingleLine()
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#8A9099"))
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(14).toFloat(); setStroke(dp(1), Color.parseColor("#2E333A")) }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { show() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        val filters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, 0) }
        for ((k, label) in listOf("all" to "Усі", "fav" to "★ Улюблені", "rec" to "Останні")) {
            val c = chip(label, true) { filter = k; search.setText(""); show() }
            chips[k] = c; filters.addView(c, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        val sizes = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, 0)
            addView(TextView(context).apply { text = "Плитки:"; textSize = 14f; setTextColor(Color.parseColor("#9AA0A6")); setPadding(0, 0, dp(10), 0) })
        }
        for ((k, label) in listOf("l" to "Великі", "m" to "Середні", "s" to "Компактні")) {
            val c = chip(label, false) { size = k; SessionService.menuSizeChanged(k); show() }
            sizeChips[k] = c; sizes.addView(c, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        val hide = TextView(this).apply {
            text = "⌃  Сховати · Hide"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Color.parseColor("#9AA0A6"))
            minHeight = dp(40); isClickable = true; setOnClickListener { setPanel(false) }
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(6)); elevation = dp(12).toFloat()
            background = GradientDrawable().apply { setColor(Color.parseColor("#1A1D22")); cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat()) }
            isClickable = true; visibility = View.INVISIBLE
            addView(search, LinearLayout.LayoutParams(-1, -2)); addView(filters); addView(sizes)
            addView(hide, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        setContentView(android.widget.FrameLayout(this).apply {
            setBackgroundColor(bg)
            addView(content, android.widget.FrameLayout.LayoutParams(-1, -1))
            addView(scrim, android.widget.FrameLayout.LayoutParams(-1, -1))
            addView(panel, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        })
        filter = if (recentMode) "rec" else "all"
        thread {
            val pm = packageManager
            val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .filter { it.activityInfo.packageName != packageName }
                .map { App(it.loadLabel(pm).toString(), "${it.activityInfo.packageName}/${it.activityInfo.name}", try { it.loadIcon(pm) } catch (_: Throwable) { null }) }
                .sortedBy { it.label.lowercase() }
            runOnUiThread { all = list; grid.adapter = Adapter(); show() }
        }
    }

    /** Slide the panel down (open) or up out of sight; the keyboard goes with it. */
    private fun setPanel(open: Boolean) {
        if (!::panel.isInitialized || open == panelOpen) return
        panelOpen = open
        val h = (if (panel.height > 0) panel.height else dp(260)).toFloat() + dp(24)
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        if (open) {
            panel.translationY = -h; panel.visibility = View.VISIBLE
            panel.animate().translationY(0f).setDuration(200).start()
            scrim.visibility = if (search.text.isNullOrBlank()) View.VISIBLE else View.GONE
        } else {
            imm?.hideSoftInputFromWindow(search.windowToken, 0); search.clearFocus()
            panel.animate().translationY(-h).setDuration(180).withEndAction { if (!panelOpen) panel.visibility = View.INVISIBLE }.start()
            scrim.visibility = View.GONE
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(p: Int) = shown[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            val box = (convert as? LinearLayout) ?: LinearLayout(this@CarHomeActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(2), dp(4), dp(2), dp(4))
                addView(ImageView(context).apply { layoutParams = LinearLayout.LayoutParams(dp(icon(size)), dp(icon(size))) })
                addView(TextView(context).apply { setTextColor(Color.WHITE); textSize = text(size); gravity = Gravity.CENTER; maxLines = 2; setPadding(0, dp(4), 0, 0) })
            }
            val a = shown[p]
            (box.getChildAt(0) as ImageView).setImageDrawable(a.icon)
            (box.getChildAt(1) as TextView).text = if (filter == "all" && Apps.isFavourite(this@CarHomeActivity, a.component)) "★ ${a.label}" else a.label
            return box
        }
    }

    override fun onResume() { super.onResume(); show() }

    private var builtFor = ""
    override fun onNewIntent(intent: Intent?) { super.onNewIntent(intent); filter = if (recentMode) "rec" else "all"; search.setText(""); setPanel(false); show() }

    /** All (favourites first), favourites, recent — or the search results. */
    private fun show() {
        if (!::grid.isInitialized) return
        if (builtFor != size) { builtFor = size; grid.columnWidth = dp(column(size)); grid.adapter = if (all.isEmpty()) null else Adapter() }
        val by = all.associateBy { it.component }
        val q = search.text.toString().trim().lowercase()
        val fav = Apps.favourites(this).mapNotNull { by[it] }
        shown = when {
            q.isNotEmpty() -> all.filter { it.label.lowercase().contains(q) }
            filter == "rec" -> Apps.recents(this).mapNotNull { by[it] }
            filter == "fav" -> fav
            else -> fav + all.filter { it !in fav }
        }
        for ((k, c) in chips) paint(c, k == filter && q.isEmpty(), true)
        for ((k, c) in sizeChips) paint(c, k == size, false)
        if (panelOpen) scrim.visibility = if (q.isEmpty()) View.VISIBLE else View.GONE
        title.text = when {
            q.isNotEmpty() -> "Знайдено · Found: ${shown.size}"
            filter == "rec" -> if (shown.isEmpty()) "Ще нічого не відкривали · Nothing opened yet" else "Останні · Recent — довге натискання закриває · long press closes"
            filter == "fav" -> if (shown.isEmpty()) "Немає улюблених: довге натискання на додатку · long press an app" else "★ Улюблені · Favourites"
            else -> "Усі додатки · довге натискання — ★ закріпити · long press pins"
        }
        (grid.adapter as? BaseAdapter)?.notifyDataSetChanged()
    }

    /** Back on the car home does nothing: the car screen would be empty (no system home there). */
    @Deprecated("plain Activity API")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {}
}
