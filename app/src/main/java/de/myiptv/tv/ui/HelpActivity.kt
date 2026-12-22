package de.myiptv.tv.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import de.myiptv.tv.R

/**
 * Hilfe (Einstellungen → Hilfe, Nutzerwunsch 22.12.2026: soll sich mitentwickeln). Links die Themen, rechts der Text.
 * - Text: `assets/hilfe.txt`, gehört zu jeder Änderung an der Bedienung dazu; der Build bricht ab, wenn ein Eintrag
 *   der Einstellungen dort fehlt (tools/hilfe-pruefen.py)
 * - „Neuerungen“: `assets/neuerungen.txt`, erzeugt der Build selbst aus den letzten Änderungen
 * Beides steckt in der App und passt dadurch immer zur installierten Version.
 *
 * ▲▼ Thema (der Text wechselt sofort), OK/► in den Text, dort blättern ▲▼, ◄/Zurück zu den Themen, Zurück schließt.
 */
class HelpActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(ScreenCompat.wrap(newBase))

    private class Topic(val name: String, val icon: Int, val lines: List<String>)

    private lateinit var topics: List<Topic>
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var text: LinearLayout
    private var shown = -1

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        topics = loadTopics()
        val panel = if (Stereo.enabled(this)) R.drawable.glass_panel_dark else R.drawable.glass_panel
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(28), px(20), px(28), px(20))
        }
        root.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("Hilfe", 22f, WHITE, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(label("MyIPTV " + AppUpdate.installedName(this@HelpActivity), 13f, DIM))
        })
        val columns = LinearLayout(this)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(6), px(6), px(6), px(6))
        }
        val side = ScrollView(this).apply {
            setBackgroundResource(panel)
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(list)
        }
        columns.addView(side, LinearLayout.LayoutParams(px(250), MATCH_PARENT))
        text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(24), px(16), px(24), px(20))
        }
        scroll = ScrollView(this).apply {
            setBackgroundResource(panel)
            isFocusable = true
            isFillViewport = true
            addView(text)
            // Rand heller, solange hier geblättert wird
            setOnFocusChangeListener { _, has -> frame.background = if (has) focusFrame() else null }
        }
        frame = FrameLayout(this).apply {
            setPadding(px(2), px(2), px(2), px(2))
            addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        columns.addView(frame, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = px(8) })
        root.addView(columns, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = px(12) })
        topics.forEachIndexed { i, t -> list.addView(topicRow(i, t)) }
        setContentView(root)
        show(0)
        list.getChildAt(0)?.requestFocus()
    }

    private lateinit var frame: FrameLayout

    private fun focusFrame() = GradientDrawable().apply {
        setStroke(px(2), 0xE6FFFFFF.toInt())
        cornerRadius = px(17).toFloat()
    }

    private fun topicRow(i: Int, t: Topic): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(R.drawable.item_bg)
        isFocusable = true
        isClickable = true
        if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
        setPadding(px(12), px(9), px(12), px(9))
        addView(ImageView(context).apply { setImageResource(t.icon) },
            LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(12) })
        addView(label(t.name, 15f, WHITE).apply { maxLines = 1 })
        setOnFocusChangeListener { _, has -> if (has) show(i) }
        setOnClickListener { show(i); scroll.requestFocus() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (scroll.hasFocus()) when (event.keyCode) {
            // Zurück und ◄: ein Schritt zurück zu den Themen
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event.action == KeyEvent.ACTION_UP || event.keyCode != KeyEvent.KEYCODE_BACK && down) {
                    list.getChildAt(shown)?.requestFocus()
                }
                return true
            }
            // auch am Anfang/Ende hier bleiben
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down) scroll.smoothScrollBy(0, if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) px(90) else -px(90))
                return true
            }
        } else if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (down) scroll.requestFocus()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun show(i: Int) {
        if (i == shown) return
        shown = i
        for (k in 0 until list.childCount) list.getChildAt(k).isSelected = k == i
        text.removeAllViews()
        val t = topics.getOrNull(i) ?: return
        text.addView(label(t.name, 20f, WHITE, bold = true))
        for (line in t.lines) text.addView(lineView(line))
        scroll.scrollTo(0, 0)
    }

    private fun lineView(line: String): View {
        if (line.startsWith("## ")) {
            return label(line.substring(3), 14f, ACCENT, bold = true).apply { setPadding(0, px(16), 0, px(2)) }
        }
        // „Taste = Text“ und „[Einstellung] Text“: Name links in fester Breite, Erklärung rechts
        val eq = line.indexOf(" = ")
        val name: String
        val rest: String
        if (line.startsWith("[") && line.contains("] ")) {
            name = line.substring(1, line.indexOf("] "))
            rest = line.substringAfter("] ")
        } else if (eq in 1..32) {
            name = line.substring(0, eq)
            rest = line.substring(eq + 3)
        } else {
            return label(line, 14.5f, BODY).apply {
                setPadding(0, px(7), 0, 0)
                setLineSpacing(0f, 1.15f)
            }
        }
        return LinearLayout(this).apply {
            setPadding(0, px(7), 0, 0)
            addView(label(name, 14.5f, WHITE, bold = true), LinearLayout.LayoutParams(px(180), WRAP_CONTENT).apply { marginEnd = px(14) })
            addView(label(rest, 14.5f, BODY).apply { setLineSpacing(0f, 1.15f) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
    }

    private fun label(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun asset(name: String): List<String> =
        runCatching { assets.open(name).bufferedReader().use { it.readLines() } }.getOrDefault(emptyList())

    private fun loadTopics(): List<Topic> {
        val fire = Build.MANUFACTURER.equals("Amazon", ignoreCase = true)
        val result = ArrayList<Topic>()
        var lines = ArrayList<String>()
        for (raw in asset("hilfe.txt")) {
            var line = raw.trim()
            if (line.isEmpty() || line.startsWith("//")) continue
            // Zeilen nur für bestimmte Geräte
            if (line.startsWith("{")) {
                val keep = when (line.substring(1, line.indexOf('}'))) {
                    "fire" -> fire
                    "nofire" -> !fire
                    "pocket" -> TvCast.available(this)
                    else -> true
                }
                if (!keep) continue
                line = line.substringAfter('}').trim()
            }
            if (line.startsWith("# ")) {
                lines = ArrayList()
                val icon = resources.getIdentifier("ic_m_" + line.substringAfter('|').trim(), "drawable", packageName)
                result += Topic(line.substring(2).substringBefore('|').trim(), if (icon != 0) icon else R.drawable.ic_m_info, lines)
            } else lines += line
        }
        val news = asset("neuerungen.txt").ifEmpty { listOf("In dieser Version ist keine Liste der Neuerungen enthalten.") }
        result.add(result.size.coerceAtMost(1), Topic("Neuerungen", R.drawable.ic_m_update, news))
        return result
    }

    private companion object {
        const val WHITE = 0xFFFFFFFF.toInt()
        const val BODY = 0xFFD6DEEA.toInt()
        const val DIM = 0xFFB4BFD0.toInt()
        const val ACCENT = 0xFF9CC4FF.toInt()
    }
}
