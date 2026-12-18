package de.myiptv.tv.ui

import android.content.Context
import de.myiptv.tv.data.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Playlist des aktiven Profils neu laden – unabhängig von einer Seite: startet in der Profil-Ansicht nach
 * Wechseln/Speichern und läuft weiter, wenn man zur Startseite zurückgeht (die wartet dann nur darauf).
 */
object PlaylistReload {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var job: Job? = null
        private set
    /** Ergebnis des letzten Ladens: null = ok, sonst Fehlermeldung */
    var error: String? = null
        private set

    val running: Boolean get() = job?.isActive == true

    /** Startet neu (ein noch laufendes Laden eines vorigen Profils wird abgebrochen) */
    fun start(context: Context): Job {
        val app = context.applicationContext
        job?.cancel()
        error = null
        return scope.launch {
            try {
                Session.source(app)?.syncAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
        }.also { job = it }
    }
}
