package de.myiptv.tv
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import de.myiptv.tv.data.*
class TestSetup : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val p = Profile("Test", ProfileType.XTREAM, "http://127.0.0.1:1", "u", "p")
        if (Store.activeProfile(this) == null) { Store.saveProfile(this, p); Store.setActive(this, p) }
        Store.setLookColor(this, "SELECTION", intent.getIntExtra("sel", -1))
        Store.setLookColor(this, "BACKGROUND", intent.getIntExtra("back", -1))
        Store.setLookColor(this, "FRAME", intent.getIntExtra("edge", -1))
        Store.setStereo3d(this, intent.getBooleanExtra("stereo", false))
        for (t in listOf("youtube", "prime", "weather", "music")) Store.setTileShown(this, t, !(intent.getStringExtra("hide") ?: "").contains(t))
        getSharedPreferences("idle", 0).edit().putLong("delay", 0).commit()
        val c = Class.forName("de.myiptv.tv.ui." + (intent.getStringExtra("page") ?: "HomeActivity"))
        startActivity(Intent(this, c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }
}
