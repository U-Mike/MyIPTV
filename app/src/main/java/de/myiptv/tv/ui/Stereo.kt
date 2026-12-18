package de.myiptv.tv.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import de.myiptv.tv.data.Store

/**
 * 3D-Modus für die Videobrille (VITURE, Side-by-Side halbe Breite) – für die GANZE App, nicht nur die Startseite:
 * - jede Seite: Inhalt je Auge in eine Bildhälfte, der Seitenhintergrund hinten, die Bedienelemente davor
 *   ([installPage], automatisch über [register] für jede neu geöffnete Seite außer der Startseite)
 * - jeder Dialog (Menüs, Abfragen): über den eigenen WindowManager ([windowManager]) beim Öffnen abgefangen,
 *   Fenster bildschirmfüllend, Dialog je Auge mittig in seiner Hälfte und etwas weiter vorn
 * - Meldungen: [GlassToast] zeichnet selbst je Auge
 * - Videos: Player mit TextureView (eine SurfaceView ließe sich nicht doppelt zeichnen), Bild je Auge flach
 * Nur ohne Fire TV (dort keine Brille). Aus = alles wie gewohnt.
 */
object Stereo {
    private val fireTv = Build.MANUFACTURER.equals("Amazon", ignoreCase = true)

    fun enabled(c: Context): Boolean = !fireTv && Store.stereo3d(c)

    /** Tiefen (Bildpunkte bezogen auf 1080 Zeilen): positiv = vor der Bildebene */
    // Nutzer: alles außer dem Hintergrund dauerhaft deutlich vorn (Plakate, Listen, Menüs)
    const val PAGE_BACK = -14f
    const val PAGE_UI = 16f
    const val DIALOG = 26f

    private var registered = false

    /** zuletzt vorn gewesene Seite – dort erscheinen im 3D-Modus die Meldungen ([GlassToast]) */
    var top: java.lang.ref.WeakReference<Activity>? = null
        private set

    /** einmal beim Start: jede danach geöffnete Seite bekommt im 3D-Modus ihren Doppel-Rahmen */
    fun register(app: Application) {
        if (registered || Build.VERSION.SDK_INT < 29) return
        registered = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                // Menüs mit verzögertem Einblenden: bis sie sichtbar werden, sind sie schon auf 3D umgestellt
                if (enabled(activity)) activity.setTheme(de.myiptv.tv.R.style.AppTheme_Stereo)
            }
            override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (!enabled(activity)) return
                // die Startseite hat ihre eigene, feinere Tiefenstaffelung
                if (activity !is HomeActivity) {
                    installPage(activity)
                    // die Startseite überwacht ihre Dialoge selbst (applyStereo), sonst doppelt
                    watchDialogs(activity)
                }
                // Eingabefelder: eigene 3D-Tastatur statt der flachen System-Tastatur
                GlassKeyboard.hookAll(activity)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) { top = java.lang.ref.WeakReference(activity) }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /**
     * Seiteninhalt in einen Doppel-Rahmen umhängen (Nutzerwunsch):
     * - Übersichten (Filme, Serien, Favoriten, Live-TV, Downloads, Programm …): hinten der Himmel der Startseite MIT
     *   Stadt, nur leicht abgedunkelt; alles andere (Plakate, Auswahlspalte, Texte) vorn. Keine Schatten (das
     *   schwarze Abdunkeln dahinter sah nicht gut aus).
     * - Filmseite (nach dem Klick auf einen Film/eine Serie): KEIN Himmel/keine Stadt – hinten das Bild des Films
     *   (eigenes Hintergrundbild der Seite samt Abdunklung) ganz leicht unscharf, Text und Plakat vorn.
     */
    fun installPage(activity: Activity) {
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val root = content.getChildAt(0) ?: return
        if (root is StereoFrameLayout) return
        content.removeView(root)
        val frame = StereoFrameLayout(activity)
        val match = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        frame.backDrawable = ColorDrawable(Color.BLACK)
        root.background = null
        val back = ArrayList<View>()
        if (activity is MovieInfoActivity && root is ViewGroup) {
            // Hintergrundbild und Abdunklungen der Filmseite (die ersten, bildschirmfüllenden Kinder) nach hinten
            while (root.childCount > 0) {
                val c = root.getChildAt(0)
                val full = c.layoutParams?.width == ViewGroup.LayoutParams.MATCH_PARENT &&
                    c.layoutParams?.height == ViewGroup.LayoutParams.MATCH_PARENT
                if (!full || (c is ViewGroup && c.childCount > 0)) break
                root.removeViewAt(0)
                if (c.id == de.myiptv.tv.R.id.backdrop) {
                    if (Build.VERSION.SDK_INT >= 31) c.setRenderEffect(
                        android.graphics.RenderEffect.createBlurEffect(6f, 6f, android.graphics.Shader.TileMode.CLAMP))
                } else if (back.size == 1) {
                    // Abdunklung gleichmäßig wie die Kacheln der Wetterseite (Nutzer: vorher links zu dunkel)
                    c.setBackgroundColor(0xA6101826.toInt())
                } else {
                    c.background = null
                }
                frame.addView(c, FrameLayout.LayoutParams(match))
                back += c
            }
        } else if (activity is PlayerActivity && root is ViewGroup) {
            // Player: schwarz statt Himmel (oben/unten bei Breitbild und am Rand schien sonst die Startseite
            // durch); das Video selbst liegt genau in der Bildebene (kein Versatz = kein Rand), Einblendungen davor
            root.findViewById<View>(de.myiptv.tv.R.id.playerView)?.let { pv ->
                (pv.parent as? ViewGroup)?.removeView(pv)
                frame.addView(pv, FrameLayout.LayoutParams(match))
                frame.depthOverride[pv] = 0f
            }
        } else {
            // Übersichten: Himmel der Startseite mit Stadt, nur leicht abgedunkelt
            frame.addView(SkyView(activity).apply {
                de.myiptv.tv.data.WeatherService.cached?.let { weather = it }
                stereo = true
                alpha = 0.8f
            }, match)
        }
        frame.addView(root, FrameLayout.LayoutParams(match))
        frame.content = root
        frame.depthOf = { v -> frame.depthOverride[v] ?: if (v in back) PAGE_BACK else PAGE_UI }
        frame.stereo = true
        content.addView(frame, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /**
     * Eigener WindowManager der Seiten (in `getSystemService` jeder Activity): fängt Dialogfenster ab und hängt
     * ihren Inhalt in einen Doppel-Rahmen – so werden alle Menüs/Abfragen 3D, ohne jede Stelle einzeln umzubauen.
     */
    @Suppress("UNUSED_PARAMETER")
    fun windowManager(activity: Activity, base: Any?): Any? =
        // NICHT mehr einhüllen: Android 12 castet den WindowManager in Window.setWindowManager auf WindowManagerImpl
        // (Absturz bei „Mehr“/„Info“/„Sichtbare Kategorien“). Dialoge werden jetzt nach dem Erscheinen umgehängt
        // ([watchDialogs]).
        base

    /**
     * Dialoge im 3D-Modus: sobald die Seite den Fokus an ein Dialogfenster abgibt, alle offenen Dialogfenster der
     * App (offizielle Schnittstelle `WindowInspector`, ab Android 10) in den Doppel-Rahmen umhängen.
     */
    fun watchDialogs(activity: Activity) {
        if (Build.VERSION.SDK_INT < 29) return
        val decor = activity.window.decorView
        decor.viewTreeObserver.addOnWindowFocusChangeListener { has ->
            if (!has && enabled(activity)) decor.post { wrapOpenDialogs(activity) }
        }
        // zusätzlich alle 200 ms nachsehen: Untermenüs (Einstellungen → Code, Sicherung …) öffnen sich aus einem
        // Dialog heraus, dabei meldet die Seite keinen Fokuswechsel – das wurde über Fokus-Meldungen nicht
        // zuverlässig erkannt (Nutzer). Billig: nur die wenigen offenen App-Fenster werden angesehen.
        val tick = object : Runnable {
            override fun run() {
                if (activity.isDestroyed) return
                if (enabled(activity) && !activity.hasWindowFocus()) wrapOpenDialogs(activity)
                decor.postDelayed(this, 50)
            }
        }
        decor.postDelayed(tick, 50)
    }

    // Lautstärke: NICHT möglich – Google TV verarbeitet die Lautstärketasten selbst, bevor die App sie bekommt
    // (vom Nutzer getestet: eigener Balken erschien nie). Der Android-Balken bleibt flach.

    private fun wrapOpenDialogs(activity: Activity) {
        if (Build.VERSION.SDK_INT < 29) return
        for (v in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
            val lp = v.layoutParams as? WindowManager.LayoutParams ?: continue
            if (lp.type != WindowManager.LayoutParams.TYPE_APPLICATION) continue
            if (v !is ViewGroup || v.childCount == 0 || v.getChildAt(0) is StereoFrameLayout) continue
            wrapDialog(activity, v, lp)
            runCatching { activity.windowManager.updateViewLayout(v, lp) }
        }
    }

    /** vor dem Anzeigen: Dialog gleich als 3D-Fenster einrichten (siehe [show3d]) */
    fun prepareDialog(dialog: android.app.Dialog) {
        val win = dialog.window ?: return
        val decor = win.decorView as? ViewGroup ?: return
        if (decor.childCount == 0 || decor.getChildAt(0) is StereoFrameLayout) return
        wrapDecor(dialog.context, decor)
        win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        win.setGravity(Gravity.CENTER)
    }

    private fun wrapDialog(activity: Activity, decor: ViewGroup, params: WindowManager.LayoutParams) {
        wrapDecor(activity, decor)
        // Fenster über den ganzen Bildschirm, damit jedes Auge seine Hälfte bekommt
        params.width = WindowManager.LayoutParams.MATCH_PARENT
        params.height = WindowManager.LayoutParams.MATCH_PARENT
        params.gravity = Gravity.CENTER
    }

    /** Inhalt des Dialogfensters in den Doppel-Rahmen hängen (55 % Breite je Auge mittig, vorn) */
    private fun wrapDecor(activity: Context, decor: ViewGroup) {
        val inner = decor.getChildAt(0)
        decor.removeView(inner)
        // die Dialogfläche (abgerundeter Hintergrund des Fensters) wandert auf den Inhalt – OHNE ihre Einrückung
        // (InsetDrawable): sonst ist die sichtbare Fläche kleiner als der Inhalt und Text ragt heraus („Mehr“)
        val bg = decor.background
        inner.background = if (bg is android.graphics.drawable.InsetDrawable) bg.drawable ?: bg else bg
        decor.background = ColorDrawable(Color.TRANSPARENT)
        val w = activity.resources.displayMetrics.widthPixels
        val frame = StereoFrameLayout(activity)
        frame.depthOf = { DIALOG }
        frame.stereo = true
        frame.addView(inner, FrameLayout.LayoutParams((w * 0.55f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        // oben/unten Abstand: lange Inhalte (z. B. „Mehr“) bleiben ganz im Bild und lassen sich blättern
        val margin = (40 * activity.resources.displayMetrics.density).toInt()
        frame.setPadding(0, margin, 0, margin)
        decor.addView(frame, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
}
