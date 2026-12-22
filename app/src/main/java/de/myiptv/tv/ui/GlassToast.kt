package de.myiptv.tv.ui

import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import de.myiptv.tv.R

/**
 * Meldungen im Glas-Look der App statt des grauen System-Toasts. Gleiche Aufrufe wie [Toast]
 * (`makeText(…).show()`, `LENGTH_SHORT/LONG`) – die Dateien importieren `GlassToast as Toast`.
 */
object GlassToast {
    const val LENGTH_SHORT = Toast.LENGTH_SHORT
    const val LENGTH_LONG = Toast.LENGTH_LONG

    fun makeText(context: Context, resId: Int, duration: Int): Toast =
        makeText(context, context.getText(resId), duration)

    /** wie [makeText], aber mitten im Bild (z. B. „⏸ Angehalten“ im Player) */
    fun makeCentered(context: Context, text: CharSequence, duration: Int): Toast =
        makeText(context, text, duration, center = true)

    @Suppress("DEPRECATION") // eigene Ansicht: erlaubt, solange die App vorn ist (bei MyIPTV immer der Fall)
    fun makeText(context: Context, text: CharSequence, duration: Int): Toast = makeText(context, text, duration, center = false)

    @Suppress("DEPRECATION")
    private fun makeText(context: Context, text: CharSequence, duration: Int, center: Boolean): Toast {
        val c = Look.themed(ScreenCompat.wrap(context.applicationContext))
        val dp = c.resources.displayMetrics.density
        val tv = TextView(c).apply {
            this.text = text
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setShadowLayer(3f, 0f, 1f, 0x99000000.toInt())
            gravity = Gravity.CENTER
            maxWidth = (560 * dp).toInt()
            setLineSpacing(4 * dp, 1f)
            setBackgroundResource(R.drawable.toast_glass)
            setPadding((24 * dp).toInt(), (14 * dp).toInt(), (24 * dp).toInt(), (14 * dp).toInt())
        }
        // 3D-Modus (Videobrille): KEIN System-Toast (dessen Fenster wurde nicht zuverlässig je Auge gezeichnet,
        // z. B. „Download gestartet“) – die Meldung kommt als Ebene direkt in die vorn liegende Seite, je Auge weit vorn
        if (Stereo.enabled(c)) return StereoToast(c, tv, duration, center)
        return Toast(c).apply {
            view = tv
            this.duration = duration
            if (center) setGravity(Gravity.CENTER, 0, 0)
            else setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, (48 * dp).toInt())
        }
    }
}

/**
 * Meldung im 3D-Modus: als Ebene oben in der vorn liegenden Seite ([Stereo.top]), gezeichnet je Auge in seiner
 * Bildhälfte auf Dialog-Tiefe. Wird die Seite gerade geschlossen (Meldung + finish), erscheint sie auf der nächsten.
 */
@Suppress("DEPRECATION")
private class StereoToast(c: Context, private val tv: TextView, private val len: Int, private val center: Boolean = false) : Toast(c) {
    init { duration = len }

    override fun show() = showOn(0)

    private fun showOn(tries: Int) {
        val act = Stereo.top?.get()
        if (act == null || act.isDestroyed) {
            // keine Seite vorn: normale (flache) Meldung
            view = tv
            if (center) setGravity(Gravity.CENTER, 0, 0)
            else setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, (48 * tv.resources.displayMetrics.density).toInt())
            super.show()
            return
        }
        if (act.isFinishing && tries < 6) {
            tv.postDelayed({ showOn(tries + 1) }, 150)
            return
        }
        val decor = act.window.decorView as? ViewGroup ?: return
        current?.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
        (tv.parent as? ViewGroup)?.removeView(tv)
        val dp = tv.resources.displayMetrics.density
        val frame = StereoFrameLayout(act).apply {
            depthOf = { Stereo.DIALOG }
            stereo = true
            isFocusable = false
            alpha = 0f
        }
        frame.addView(tv, FrameLayout.LayoutParams(-2, -2, if (center) Gravity.CENTER else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            if (!center) bottomMargin = (48 * dp).toInt()
        })
        decor.addView(frame, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        current = java.lang.ref.WeakReference(frame)
        frame.animate().alpha(1f).setDuration(150).start()
        frame.postDelayed({
            frame.animate().alpha(0f).setDuration(250).withEndAction { (frame.parent as? ViewGroup)?.removeView(frame) }.start()
        }, if (len == Toast.LENGTH_LONG) 3500L else 2000L)
    }

    override fun cancel() {
        current?.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
        current = null
    }

    companion object {
        private var current: java.lang.ref.WeakReference<View>? = null
    }
}
