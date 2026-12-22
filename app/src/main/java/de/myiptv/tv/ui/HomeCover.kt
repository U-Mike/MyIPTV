package de.myiptv.tv.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import de.myiptv.tv.R

/**
 * Schwarze Abdeckung mit blauem Lade-Ring über dem System-Startbildschirm, bis MyIPTV wieder vorn ist – gemeinsam für
 * [LauncherService] und [HomeWatchService]. [type] = Fenstertyp, den der jeweilige Dienst anzeigen darf.
 */
internal class HomeCover(private val context: Context, private val handler: Handler, private val type: Int) {
    private var view: View? = null
    private val hideRunnable = Runnable { hide() }

    @Suppress("DEPRECATION")
    fun show() {
        if (view == null) {
            // Farbe wie die ausgewählten Kacheln
            val ring = ProgressBar(context).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(Look.color(Look.themed(context), R.attr.selSolid))
            }
            val size = (64 * context.resources.displayMetrics.density).toInt()
            val v = FrameLayout(context).apply {
                setBackgroundColor(Color.BLACK)
                addView(ring, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.OPAQUE,
            )
            if (runCatching { windowManager().addView(v, lp) }.isSuccess) view = v
        }
        // Sicherheitsnetz: nie länger als 8 s stehen lassen
        hideIn(8000)
    }

    fun hideIn(ms: Long) {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, ms)
    }

    fun hide() {
        val v = view ?: return
        view = null
        runCatching { windowManager().removeView(v) }
    }

    private fun windowManager() = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    companion object {
        /** MyIPTV als Startbildschirm nach vorn holen */
        fun openMyIptv(context: Context) {
            val i = Intent(context, HomeActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            runCatching { context.startActivity(i) }
        }
    }
}
