package de.myiptv.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import de.myiptv.tv.R
import de.myiptv.tv.data.M3uSource
import de.myiptv.tv.data.Profile
import de.myiptv.tv.data.ProfileType
import de.myiptv.tv.data.Session
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.XtreamSource
import de.myiptv.tv.ui.GlassToast as Toast
import kotlinx.coroutines.launch

/**
 * Profile – vier Ansichten:
 * - Profil ([EXTRA_EDIT], aus Einstellungen → Profil): das aktive Profil, Tasten „Bearbeiten“ und „Wechseln“.
 * - Bearbeiten: Eingabe mit dem aktiven Profil, Server aus [SERVERS] wählbar oder manuell.
 * - Liste („Wechseln“): gespeicherte Profile + „Profil hinzufügen“.
 * - Neues Profil: Eingabe erst nach „Profil hinzufügen“ (oder beim allerersten Start ohne Profile).
 * Zurück geht je einen Schritt zurück.
 */
class LoginActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(ScreenCompat.wrap(newBase))
    // 3D-Modus: Dialoge dieser Seite doppelt zeichnen
    override fun getSystemService(name: String): Any? =
        if (name == WINDOW_SERVICE) Stereo.windowManager(this, super.getSystemService(name)) else super.getSystemService(name)

    companion object {
        const val EXTRA_EDIT = "edit"
        /** Ergebnis an die Startseite: aktives Profil gewechselt oder geändert → Playlist neu laden */
        const val RESULT_CHANGED = "changed"

        /** Vorgegebene Server zur Auswahl (Xtream); daneben bleibt die manuelle Eingabe */
        val SERVERS = listOf("http://hd-max.org:8080", "http://mxhd.asia:8080", "http://germantv.live:8080")
    }

    private enum class View3 { PROFILE, EDIT, LIST, ADD }

    private lateinit var title: TextView
    private lateinit var profilePanel: View
    private lateinit var profileInfo: TextView
    private lateinit var btnServer: Button
    private lateinit var listPanel: View
    private lateinit var formPanel: View
    private lateinit var typeGroup: RadioGroup
    private lateinit var etName: EditText
    private lateinit var etUrl: EditText
    private lateinit var etUser: EditText
    private lateinit var etPass: EditText
    private lateinit var btnLogin: Button
    private lateinit var btnSwitch: Button
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var saved: LinearLayout

    private var mode = View3.LIST
    /** Liste/Bearbeiten wurde aus der Profil-Ansicht geöffnet → Zurück führt wieder dorthin */
    private var fromProfile = false
    /** Server manuell eintippen statt aus [SERVERS] wählen */
    private var manualUrl = false
    /** aus den Einstellungen geöffnet: Wechseln/Speichern führt zurück zur Profil-Ansicht, nicht zur Startseite */
    private val fromSettings get() = intent.getBooleanExtra(EXTRA_EDIT, false)
    /** aktives Profil beim Öffnen – nur wenn es beim Verlassen anders ist, lädt die Startseite neu */
    private var initial: Profile? = null
    private var editing: Profile? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)
        title = findViewById(R.id.title)
        profilePanel = findViewById(R.id.profilePanel)
        profileInfo = findViewById(R.id.profileInfo)
        btnServer = findViewById(R.id.btnServer)
        listPanel = findViewById(R.id.listPanel)
        formPanel = findViewById(R.id.formPanel)
        typeGroup = findViewById(R.id.typeGroup)
        etName = findViewById(R.id.etName)
        etUrl = findViewById(R.id.etUrl)
        etUser = findViewById(R.id.etUser)
        etPass = findViewById(R.id.etPass)
        btnLogin = findViewById(R.id.btnLogin)
        btnSwitch = findViewById(R.id.btnSwitch)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        saved = findViewById(R.id.savedProfiles)

        typeGroup.setOnCheckedChangeListener { _, id ->
            val url = etUrl.text.toString().trim()
            // eine schon eingetippte, eigene Adresse bleibt sichtbar
            if (url.isNotEmpty() && url !in SERVERS) manualUrl = true
            applyType(id == R.id.rbXtream)
        }
        btnLogin.setOnClickListener { submit() }
        btnSwitch.setOnClickListener { fromProfile = true; showList() }
        findViewById<Button>(R.id.btnEdit).setOnClickListener {
            Store.activeProfile(this)?.let { fromProfile = true; showEdit(it) }
        }
        btnServer.setOnClickListener { chooseServer() }
        findViewById<Button>(R.id.btnAdd).setOnClickListener { showAdd() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })

        val active = Store.activeProfile(this)
        initial = active
        when {
            intent.getBooleanExtra(EXTRA_EDIT, false) && active != null -> showProfile(active)
            Store.profiles(this).isEmpty() -> showAdd()
            else -> showList()
        }
        // Playlisten der anderen MyIPTV-Geräte im Heimnetz übernehmen – neues Gerät: nichts eintippen
        de.myiptv.tv.data.Sync.onProfilesAdded = { onSyncedProfiles() }
        de.myiptv.tv.data.Sync.start(this)
        if (Store.profiles(this).isEmpty()) status.text = "Suche Playlisten der anderen Geräte im Heimnetz …"
    }

    override fun onResume() {
        super.onResume()
        // Playlisten sind schon angekommen, während die Seite nicht vorn war (neues Gerät): gleich weiter
        if (Store.activeProfile(this) == null && Store.profiles(this).isNotEmpty()) onSyncedProfiles()
    }

    override fun onDestroy() {
        de.myiptv.tv.data.Sync.onProfilesAdded = null
        super.onDestroy()
    }

    /** Zurück: Eingabe → Liste, Liste/Bearbeiten → Profil (wenn von dort gekommen), sonst Seite schließen */
    private fun back() {
        val active = Store.activeProfile(this)
        initial = active
        when {
            // Fokus jeweils auf die Taste, mit der man hineingekommen ist
            mode == View3.ADD && Store.profiles(this).isNotEmpty() -> showList(focusAdd = true)
            mode == View3.LIST && fromProfile && active != null -> showProfile(active, focusSwitch = true)
            mode == View3.EDIT && fromProfile && active != null -> showProfile(active)
            else -> close()
        }
    }

    /**
     * Seite verlassen. Nur wenn das aktive Profil jetzt ein anderes ist oder andere Daten hat (Name, Server,
     * Benutzer, Passwort), erfährt es die Startseite und lädt neu – hin und zurück gewechselt oder
     * unverändert gespeichert zählt nicht.
     */
    private fun close() {
        if (Store.activeProfile(this) != initial) setResult(RESULT_OK, Intent().putExtra(RESULT_CHANGED, true))
        finish()
    }

    private fun panels(profile: Boolean = false, list: Boolean = false, form: Boolean = false) {
        profilePanel.visibility = if (profile) View.VISIBLE else View.GONE
        listPanel.visibility = if (list) View.VISIBLE else View.GONE
        formPanel.visibility = if (form) View.VISIBLE else View.GONE
        status.text = ""
        status.setTextColor(0xFFFF6B6B.toInt()) // Fehlermeldungen rot
        progress.visibility = View.GONE
    }

    private fun applyType(xtream: Boolean) {
        etUser.visibility = if (xtream) View.VISIBLE else View.GONE
        etPass.visibility = if (xtream) View.VISIBLE else View.GONE
        etUrl.setHint(if (xtream) R.string.hint_url_xtream else R.string.hint_url_m3u)
        // Serverauswahl nur bei Xtream; M3U-Adressen sind immer eigene
        btnServer.visibility = if (xtream) View.VISIBLE else View.GONE
        etUrl.visibility = if (!xtream || manualUrl) View.VISIBLE else View.GONE
        updateServerButton()
    }

    private fun updateServerButton() {
        val url = etUrl.text.toString().trim()
        btnServer.text = when {
            manualUrl -> "🌐  Server: manuelle Eingabe  ▾"
            url.isEmpty() -> "🌐  Server auswählen  ▾"
            else -> "🌐  Server: $url  ▾"
        }
    }

    /** Server wählen: vorgegebene Adressen oder manuelle Eingabe (dann erscheint das Eingabefeld) */
    private fun chooseServer() {
        val current = etUrl.text.toString().trim()
        val items = SERVERS.map { (if (!manualUrl && it == current) "✓  " else "     ") + it } +
            ((if (manualUrl) "✓  " else "     ") + "✏  Manuelle Eingabe")
        val checked = if (manualUrl) SERVERS.size else SERVERS.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Server")
            .setItems(items.toTypedArray()) { _, which ->
                if (which < SERVERS.size) {
                    manualUrl = false
                    etUrl.setText(SERVERS[which])
                    applyType(true)
                    etUser.requestFocus()
                } else {
                    manualUrl = true
                    if (current in SERVERS) etUrl.setText("")
                    applyType(true)
                    etUrl.requestFocus()
                }
            }
            .create()
            .apply {
                setOnShowListener { listView?.let { lv -> lv.setSelection(checked); lv.requestFocus() } }
                show()
            }
    }

    private fun showProfile(p: Profile, focusSwitch: Boolean = false) {
        mode = View3.PROFILE
        editing = null
        fromProfile = false
        title.text = "Profil"
        panels(profile = true)
        val type = if (p.type == ProfileType.XTREAM) "Xtream Codes" else "M3U-Playlist"
        val lines = mutableListOf("👤  ${p.name}", "📺  $type")
        if (p.type == ProfileType.XTREAM) {
            lines += "🌐  ${p.url}"
            lines += "🔑  Benutzer: ${p.user}"
        }
        profileInfo.text = lines.joinToString("\n")
        (if (focusSwitch) btnSwitch else findViewById<Button>(R.id.btnEdit)).requestFocus()
        showReloadState()
    }

    /** Playlist neu laden; Fortschritt unter dem Profil, am Ende eine Meldung. Läuft beim Verlassen weiter. */
    private fun reloadPlaylist() {
        val job = PlaylistReload.start(this)
        showReloadState()
        lifecycleScope.launch {
            job.join()
            if (job.isCancelled) return@launch
            showReloadState()
            val err = PlaylistReload.error
            Toast.makeText(
                this@LoginActivity,
                if (err == null) "Playliste aktualisiert" else "Aktualisierung fehlgeschlagen: $err",
                if (err == null) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun showReloadState() {
        if (mode != View3.PROFILE) return
        progress.visibility = if (PlaylistReload.running) View.VISIBLE else View.GONE
        status.setTextColor(0xCCFFFFFF.toInt())
        status.text = if (PlaylistReload.running) "Playliste wird neu geladen …" else ""
    }

    private fun showEdit(p: Profile) {
        mode = View3.EDIT
        editing = p
        title.text = "Profil bearbeiten"
        panels(form = true)
        btnLogin.text = "Speichern"
        val xtream = p.type == ProfileType.XTREAM
        etName.setText(p.name)
        etUrl.setText(p.url)
        etUser.setText(p.user)
        etPass.setText(p.pass)
        manualUrl = p.url !in SERVERS
        typeGroup.check(if (xtream) R.id.rbXtream else R.id.rbM3u)
        applyType(xtream)
        etName.requestFocus()
    }

    private fun showAdd() {
        mode = View3.ADD
        editing = null
        title.text = if (Store.profiles(this).isEmpty()) "MyIPTV – Anmeldung" else "Profil hinzufügen"
        panels(form = true)
        btnLogin.text = "Anmelden"
        for (e in listOf(etName, etUrl, etUser, etPass)) e.setText("")
        manualUrl = false
        typeGroup.check(R.id.rbXtream)
        applyType(true)
        etName.requestFocus()
    }

    private fun showList(focusAdd: Boolean = false) {
        mode = View3.LIST
        editing = null
        title.text = "Profil wechseln"
        panels(list = true)
        showSaved()
        if (focusAdd) findViewById<Button>(R.id.btnAdd).requestFocus()
    }

    /** Playlisten sind von einem anderen Gerät angekommen: ohne eigene gleich mit der ersten starten */
    private fun onSyncedProfiles() {
        if (isFinishing) return
        val list = Store.profiles(this)
        if (Store.activeProfile(this) == null && list.isNotEmpty()) {
            activate(list.firstOrNull { it.type == ProfileType.XTREAM } ?: list.first())
        } else {
            if (mode == View3.LIST) showSaved()
        }
    }

    private fun showSaved() {
        saved.removeAllViews()
        val list = Store.profiles(this)
        val active = Store.activeProfile(this)
        var focus: View? = null
        for (p in list) {
            val b = Button(this)
            val entry = if (p.type == ProfileType.XTREAM) R.string.profile_entry_xtream else R.string.profile_entry_m3u
            val isActive = p.key == active?.key
            b.text = getString(entry, p.name)
            b.isAllCaps = false
            // aktives Profil: grüne Umrandung (kein Haken/Text – Nutzerwunsch)
            b.setBackgroundResource(if (isActive) R.drawable.tile_bg_active else R.drawable.tile_bg)
            b.setTextColor(0xFFFFFFFF.toInt())
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = 8
            b.layoutParams = lp
            b.setOnClickListener {
                when {
                    !isActive -> activate(p)
                    fromSettings -> showProfile(p, focusSwitch = true)
                    else -> finish()
                }
            }
            b.setOnLongClickListener {
                AlertDialog.Builder(this)
                    .setTitle(p.name)
                    .setMessage("Profil samt Favoriten, ausgeblendeten Kategorien und gemerkten Positionen löschen?")
                    .setPositiveButton("Löschen") { _, _ ->
                        Session.create(this, p).clearCache() // auch die zwischengespeicherte Playlist
                        Store.deleteProfile(this, p)
                        Session.reset()
                        if (Store.profiles(this).isEmpty()) showAdd() else showSaved()
                    }
                    .setNegativeButton("Abbrechen", null)
                    .showFocused()
                true
            }
            saved.addView(b)
            if (isActive || focus == null) focus = b
        }
        (focus ?: findViewById(R.id.btnAdd)).requestFocus()
    }

    /**
     * Profil benutzen. Aus den Einstellungen: zurück zur Profil-Ansicht, die Startseite lädt erst beim
     * Verlassen (Zurück) neu. Sonst (erster Start): Startseite frisch aufbauen.
     */
    private fun activate(p: Profile) {
        val before = Store.activeProfile(this)
        Store.setActive(this, p)
        Session.reset()
        if (fromSettings) {
            // aus der Liste/dem Hinzufügen gekommen → Fokus auf „Wechseln“, aus dem Bearbeiten → auf „Bearbeiten“
            showProfile(p, focusSwitch = mode != View3.EDIT)
            // neue Playlist gewählt oder die aktive geändert: gleich neu laden (unverändert gespeichert: nicht)
            if (before != p) reloadPlaylist()
            return
        }
        startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    private fun normalizeUrl(raw: String, xtream: Boolean): String {
        var u = raw.trim()
        if (u.isEmpty()) return u
        if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
            u = "http://$u"
        }
        if (xtream) {
            for (suffix in listOf("/player_api.php", "/get.php", "/xmltv.php")) {
                val i = u.indexOf(suffix)
                if (i > 0) u = u.substring(0, i)
            }
            u = u.trimEnd('/')
        }
        return u
    }

    /** Anmelden (neues Profil) bzw. Speichern (bearbeitetes Profil) – vorher wird der Zugang geprüft */
    private fun submit() {
        val xtream = typeGroup.checkedRadioButtonId == R.id.rbXtream
        val url = normalizeUrl(etUrl.text.toString(), xtream)
        val user = etUser.text.toString().trim()
        val pass = etPass.text.toString().trim()
        if (url.isEmpty() || (xtream && (user.isEmpty() || pass.isEmpty()))) {
            status.setText(R.string.fill_all_fields)
            return
        }
        val name = etName.text.toString().trim().ifEmpty { if (xtream) user else "Playlist" }
        val profile = if (xtream) Profile(name, ProfileType.XTREAM, url, user, pass)
        else Profile(name, ProfileType.M3U, url)
        val old = editing

        // nur der Name geändert: kein erneuter Zugangstest nötig
        if (old != null && old.copy(name = name) == profile) {
            Store.updateProfile(this, old, profile)
            activate(profile)
            return
        }

        status.text = ""
        progress.visibility = View.VISIBLE
        btnLogin.isEnabled = false
        lifecycleScope.launch {
            try {
                if (xtream) XtreamSource(profile).authenticate()
                else {
                    val src = M3uSource(applicationContext, profile)
                    src.clearCache()
                    src.validate()
                }
                if (old != null) Store.updateProfile(this@LoginActivity, old, profile)
                else Store.saveProfile(this@LoginActivity, profile)
                activate(profile)
            } catch (e: Exception) {
                status.text = getString(R.string.login_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                // in der Profil-Ansicht zeigt der Kreis jetzt das Neuladen der Playlist
                if (mode != View3.PROFILE) progress.visibility = View.GONE
                btnLogin.isEnabled = true
            }
        }
    }
}
