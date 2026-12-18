package de.myiptv.tv.ui

import android.content.Context
import android.content.res.Configuration
import kotlin.math.max
import kotlin.math.min

/**
 * Einheitliche Bildschirmgröße für alle Geräte: Die Oberfläche ist für 960 × 540 dp gebaut (1080p mit Dichte 320
 * bzw. 720p mit Dichte 213 – Fire TV Sticks, Pocket TV). Geräte, die schmaler rechnen (z. B. der HY300Pro-Beamer:
 * 1280 × 720 mit Dichte 240 = nur 853 dp breit), bekommen nur innerhalb der App eine angepasste Dichte, so dass
 * sie ebenfalls 960 dp breit sind – Kacheln, Wetter- und Infoseite sehen dann genauso aus. Am System wird nichts
 * geändert.
 *
 * Geräte mit 960 dp und mehr bleiben unverändert: [wrap] gibt dann den Kontext unverändert zurück.
 */
object ScreenCompat {
    private const val TARGET_DP = 960

    fun wrap(base: Context): Context {
        val dm = base.resources.displayMetrics
        val longPx = max(dm.widthPixels, dm.heightPixels)
        val shortPx = min(dm.widthPixels, dm.heightPixels)
        if (longPx <= 0 || dm.density <= 0f) return base
        // Fire TV / Pocket TV: genau 960 dp – nichts anfassen (kleine Toleranz für Rundung)
        if (longPx / dm.density >= TARGET_DP - 8) return base
        val dpi = longPx * 160 / TARGET_DP
        val cfg = Configuration(base.resources.configuration)
        cfg.densityDpi = dpi
        val landscape = cfg.orientation != Configuration.ORIENTATION_PORTRAIT
        val wDp = (if (landscape) longPx else shortPx) * 160 / dpi
        val hDp = (if (landscape) shortPx else longPx) * 160 / dpi
        cfg.screenWidthDp = wDp
        cfg.screenHeightDp = hDp
        cfg.smallestScreenWidthDp = min(wDp, hDp)
        return base.createConfigurationContext(cfg)
    }
}
