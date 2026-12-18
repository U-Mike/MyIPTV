package de.myiptv.tv.ui

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import de.myiptv.tv.R
import de.myiptv.tv.data.Category
import de.myiptv.tv.data.StreamItem

/** Bewertungsschild auf Plakaten (Listen und Empfehlungen): "7.3" → "★ 7,3"; 0 oder unlesbar → null */
fun ratingLabel(raw: String): String? {
    val v = raw.replace(',', '.').toDoubleOrNull() ?: return null
    if (v <= 0.0) return null
    return "★ " + String.format(java.util.Locale.GERMANY, "%.1f", v)
}

class CategoryAdapter(
    private val onClick: (Category) -> Unit,
    private val onLongClick: (Category) -> Unit,
    /** Kategorie mit dem Fokus angesteuert (▲ ▼) – Inhalt schon ohne OK zeigen */
    private val onFocus: (Category) -> Unit = {},
) : RecyclerView.Adapter<CategoryAdapter.VH>() {

    private var data: List<Category> = emptyList()
    private var selected = -1

    /** Aufnahme-Zustand je Kategorie ([RecDots]: rot läuft, gelb geplant – Punkte rechts) */
    private var marked: Map<String, Int> = emptyMap()

    fun setMarked(states: Map<String, Int>) {
        if (states == marked) return
        val changed = states.keys + marked.keys
        marked = states
        data.forEachIndexed { i, c -> if (c.id in changed) notifyItemChanged(i) }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val text: TextView = v.findViewById(R.id.text)
    }

    // Die Liste wird immer komplett ersetzt (neue Kategorien / neue Auswahl) – ein Diff lohnt sich nicht.
    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<Category>, selectedIndex: Int) {
        data = list
        selected = selectedIndex
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_category, parent, false))

    override fun getItemCount(): Int = data.size

    override fun onBindViewHolder(h: VH, position: Int) {
        h.text.text = data[position].name
        h.text.setCompoundDrawablesRelativeWithIntrinsicBounds(
            0, 0, RecDots.drawable(marked[data[position].id] ?: 0), 0,
        )
        h.text.compoundDrawablePadding = (8 * h.text.resources.displayMetrics.density).toInt()
        h.itemView.isSelected = position == selected
        h.itemView.setOnClickListener {
            val pos = h.bindingAdapterPosition
            if (pos !in data.indices) return@setOnClickListener
            val old = selected
            selected = pos
            if (old >= 0) notifyItemChanged(old)
            notifyItemChanged(pos)
            onClick(data[pos])
        }
        h.itemView.setOnLongClickListener {
            val pos = h.bindingAdapterPosition
            if (pos in data.indices) onLongClick(data[pos])
            true
        }
        h.itemView.setOnFocusChangeListener { _, focused ->
            val pos = h.bindingAdapterPosition
            if (focused && pos in data.indices) onFocus(data[pos])
        }
    }

    /** Auswahl-Markierung umsetzen, ohne die Liste neu aufzubauen (Fokus bleibt, wo er ist) */
    fun markSelected(cat: Category) {
        val pos = data.indexOfFirst { it.id == cat.id }
        if (pos < 0 || pos == selected) return
        val old = selected
        selected = pos
        if (old >= 0) notifyItemChanged(old)
        notifyItemChanged(pos)
    }
}

/** Kachelhöhe, solange die Rasterhöhe noch nicht bekannt ist */
const val POSTER_DEFAULT_DP = 230

class ItemAdapter(
    /** true = Plakat-Kacheln, false = Zeilen. Nur zusammen mit dem passenden LayoutManager und vor submit() ändern. */
    var poster: Boolean,
    private val isFav: (StreamItem) -> Boolean,
    private val onClick: (StreamItem, Int) -> Unit,
    private val onLongClick: (StreamItem, Int) -> Unit,
    private val onFocus: (StreamItem) -> Unit,
    /** schon gesehen (Haken auf dem Plakat) */
    private val isWatched: (StreamItem) -> Boolean = { false },
    /** Weiterschauen: Anteil 0..1 des schon Gesehenen, null = keine Leiste */
    private val progressOf: (StreamItem) -> Float? = { null },
    /** Live-Sender: Aufnahme-Zustand ([RecDots.REC] rot, [RecDots.PLAN] gelb) – Punkte ganz rechts */
    private val recState: (StreamItem) -> Int = { 0 },
) : RecyclerView.Adapter<ItemAdapter.VH>() {

    var data: List<StreamItem> = emptyList()
        private set

    /** Höhe einer Plakat-Kachel in px (halbe Rasterhöhe → genau zwei Reihen); 0 = Standard */
    var rowHeight = 0

    @SuppressLint("NotifyDataSetChanged")
    fun refreshAll() = notifyDataSetChanged()

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val icon: ImageView = v.findViewById(R.id.icon)
        val name: TextView = v.findViewById(R.id.name)
        val star: TextView = v.findViewById(R.id.star)
        /** nur in der Plakat-Ansicht vorhanden */
        val rating: TextView? = v.findViewById(R.id.rating)
        val watched: View? = v.findViewById(R.id.watched)
        val progress: android.widget.ProgressBar? = v.findViewById(R.id.watchProgress)
        /** nur in der Zeilen-Ansicht (Sender) vorhanden */
        val recDot: View? = v.findViewById(R.id.recDot)
        val planDot: View? = v.findViewById(R.id.planDot)
        /** Breite/Höhe des geladenen Plakats, 0 = unbekannt */
        var imageRatio = 0f
    }


    // Ersetzt die Liste komplett (Kategoriewechsel, Suche). Bei vielen tausend Sendern wäre ein
    // DiffUtil-Lauf auf dem Main-Thread teurer als ein vollständiges Neuzeichnen.
    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<StreamItem>) {
        data = list
        notifyDataSetChanged()
    }

    // eigener Typ je Darstellung, damit beim Umschalten keine falschen Ansichten wiederverwendet werden
    override fun getItemViewType(position: Int): Int = if (poster) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val layout = if (viewType == 1) R.layout.item_poster else R.layout.item_row
        val h = VH(LayoutInflater.from(parent.context).inflate(layout, parent, false))
        // Größe der Bildfläche ändert sich (Rasterhöhe) → Balken neu einpassen
        if (h.progress != null) {
            h.icon.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if (r - l != or - ol || b - t != ob - ot) h.icon.post { fitProgress(h) }
            }
        }
        // Listener nur einmal je Kachel anlegen (nicht bei jedem Scrollen neu)
        h.itemView.setOnClickListener {
            val pos = h.bindingAdapterPosition
            if (pos in data.indices) onClick(data[pos], pos)
        }
        h.itemView.setOnLongClickListener {
            val pos = h.bindingAdapterPosition
            if (pos in data.indices) onLongClick(data[pos], pos)
            true
        }
        h.itemView.setOnFocusChangeListener { _, focused ->
            val pos = h.bindingAdapterPosition
            if (focused && (pos in data.indices)) onFocus(data[pos])
        }
        return h
    }

    override fun getItemCount(): Int = data.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val item = data[position]
        if (getItemViewType(position) == 1) {
            val lp = h.itemView.layoutParams
            val want = if (rowHeight > 0) rowHeight else (POSTER_DEFAULT_DP * h.itemView.resources.displayMetrics.density).toInt()
            if (lp.height != want) {
                lp.height = want
                h.itemView.layoutParams = lp
            }
        }
        h.name.text = item.displayName
        // Aufnahme: ganz rechts gelb (geplant) und/oder rot (läuft)
        if (h.recDot != null) {
            val s = recState(item)
            h.recDot.visibility = if (s and RecDots.REC != 0) View.VISIBLE else View.GONE
            h.planDot?.visibility = if (s and RecDots.PLAN != 0) View.VISIBLE else View.GONE
        }
        h.star.visibility = if (isFav(item)) View.VISIBLE else View.GONE
        h.rating?.let { r ->
            val label = ratingLabel(item.rating)
            r.text = label
            r.visibility = if (label != null) View.VISIBLE else View.GONE
        }
        h.watched?.visibility = if (isWatched(item)) View.VISIBLE else View.GONE
        h.progress?.let { bar ->
            val f = progressOf(item)
            bar.visibility = if (f != null) View.VISIBLE else View.GONE
            if (f != null) bar.progress = (f * 1000).toInt().coerceIn(0, 1000)
        }
        h.imageRatio = 0f
        fitProgress(h)
        h.icon.load(item.icon.ifBlank { null }) {
            placeholder(R.drawable.placeholder)
            error(R.drawable.placeholder)
            fallback(R.drawable.placeholder)
            // Seitenverhältnis des echten Plakats merken → Fortschrittsbalken genau so breit wie das Plakat
            listener(onSuccess = { _, result ->
                val d = result.drawable
                if (d.intrinsicWidth > 0 && d.intrinsicHeight > 0) {
                    h.imageRatio = d.intrinsicWidth.toFloat() / d.intrinsicHeight
                    fitProgress(h)
                }
            })
        }
    }

    /**
     * Das Plakat wird mittig eingepasst (fitCenter) und ist meist schmaler als die Kachel – den Balken
     * auf die tatsächliche Bildfläche setzen (links/rechts bündig, unten an der Bildkante).
     */
    private fun fitProgress(h: VH) {
        fitPosterProgress(h.icon, h.progress ?: return, h.imageRatio)
    }
}

/** Fortschrittsbalken genau auf die Bildfläche des mittig eingepassten Plakats setzen ([ratio] = Breite/Höhe, 0 = unbekannt) */
fun fitPosterProgress(icon: View, bar: View, ratio: Float) {
    val lp = bar.layoutParams as android.widget.FrameLayout.LayoutParams
    val w = icon.width
    val hh = icon.height
    var side = 0
    var bottom = 0
    if (ratio > 0f && w > 0 && hh > 0) {
        val scale = minOf(w / ratio, hh.toFloat())
        val imgH = scale
        val imgW = scale * ratio
        side = ((w - imgW) / 2f).toInt().coerceAtLeast(0)
        bottom = ((hh - imgH) / 2f).toInt().coerceAtLeast(0)
    }
    if (lp.leftMargin != side || lp.rightMargin != side || lp.bottomMargin != bottom) {
        lp.setMargins(side, 0, side, bottom)
        bar.layoutParams = lp
    }
}
