# MyIPTV – IPTV-Player für Android TV

Ein schlanker IPTV-Player im Stil von IPTV Smarters. Die App enthält **keine Sender oder Inhalte** –
du brauchst die Zugangsdaten deines eigenen Anbieters.

## Funktionen

- Anmeldung per **Xtream Codes** (Server, Benutzer, Passwort) oder **M3U-Playlist-URL**, mehrere Profile
- **Live-TV** mit Kategorien, Senderlogos und Programminfo (jetzt/danach)
- **Filme** und **Serien** (Staffeln/Episoden) mit Postern
- **Suche**: Suchfeld mit OK anwählen (erst dann erscheint die Tastatur). Ab 2 Zeichen wird in allen
  sichtbaren Kategorien gesucht.
- **Favoriten**: OK lange auf einem Eintrag
- **Kategorien ausblenden**: ganz oben in der Kategorieliste „⚙ Kategorien wählen“ – dort mehrere
  Kategorien auf einmal an-/abhaken („Alle an/aus“ hilft bei langen Listen). Schnellweg für eine
  einzelne: OK lange auf der Kategorie. Gilt getrennt für Live-TV, Filme und Serien.
- **Herunterladen**: OK lange auf einem Film/einer Episode → „Herunterladen“ → Speicherort wählen.
  Abgebrochene Downloads werden fortgesetzt (bis zu 5 automatische Versuche, danach in „Downloads“
  mit OK weitermachen).
- **Player**: Zappen mit Hoch/Runter oder CH+/CH−, OK = Senderinfo, Rechts = Tonspur wählen.
  Bei Aussetzern verbindet die App automatisch neu. Filme/Episoden merken sich die Position
  (alle 10 Sekunden gespeichert), nach einer Episode startet die nächste.

## Speicherort der Downloads

Beim ersten Download gibt es den Eintrag **„Vorhandenen Ordner ‚Videos‘ nutzen (Zugriff erlauben)“**.
Er öffnet die Android-Einstellung „Zugriff auf alle Dateien“. Nach dem Erlauben speichert die App
auf jedem Speicher (intern, SD-Karte, USB) in den dort vorhandenen Ordner – gesucht wird in dieser
Reihenfolge nach `Videos`, `Video`, `Movies`, `Filme`; gibt es keinen, wird `Videos` angelegt.
Die Dateien sind dann auch für andere Apps und am PC sichtbar.

Ohne diese Freigabe landet alles im App-Ordner `Android/data/de.myiptv.tv/files/Movies`; an den
kommt man ab Android 11 mit normalen Dateimanagern nicht heran, und Android löscht ihn beim
Deinstallieren.

Falls das Gerät die Einstellungsseite nicht öffnet, geht es auch am PC:
`adb shell appops set de.myiptv.tv MANAGE_EXTERNAL_STORAGE allow`

Die Datei wird so gespeichert, wie der Server sie liefert (meist MP4, manchmal MKV – keine Umwandlung).
Unter „Downloads“ erscheinen alle Videodateien der Zielordner, auch solche, die schon vorher dort lagen.

## Sicherheit

- Passwörter (bei M3U auch die Playlist-Adresse) liegen verschlüsselt über den Android Keystore.
- Favoriten enthalten keine Adressen mit Passwort mehr; die Adresse wird erst beim Abspielen gebaut.
- Kein Backup der App-Daten (weder Cloud noch `adb backup`).
- Unverschlüsseltes http bleibt erlaubt, weil viele Anbieter nichts anderes liefern.

## Bekannte Grenzen

- Programminfo (EPG) und Staffel-Ansicht nur mit Xtream-Login; XMLTV für M3U ist nicht eingebaut.
- AC3/E-AC3-Ton funktioniert nur, wenn das Gerät (oder der angeschlossene Empfänger) das Format
  dekodieren kann – ein eigener Software-Decoder ist nicht enthalten.

## Bauen

1. Android Studio installieren: https://developer.android.com/studio
2. ZIP im Windows-Explorer entpacken („Alle extrahieren“), in Android Studio **File → Open** und den
   Ordner `MyIPTV` wählen, in dem `settings.gradle.kts` liegt.
3. „Gradle Sync“ abwarten.
4. **Build → Build App Bundle(s) / APK(s) → Build APK(s)** →
   `app/build/outputs/apk/debug/app-debug.apk`
5. Die APK über die alte Version installieren (Einstellungen und Favoriten bleiben erhalten, wenn
   mit demselben PC gebaut wurde).

Von der Kommandozeile geht auch `gradlew assembleDebug`; `gradlew test` führt die Parser-Tests aus.

## Projektaufbau

- `data/` – `Store` (Einstellungen), `Crypto` (Keystore), `XtreamSource`, `M3uSource`/`M3uParser`,
  `Downloads` (Warteschlange + Dienst)
- `ui/` – `LoginActivity`, `HomeActivity`, `BrowseActivity`, `PlayerActivity`, `DownloadsActivity`
- `app/src/test/` – Unit-Tests für den M3U-Parser
