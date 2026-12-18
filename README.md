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

## Bauen und Updates

Jede Änderung auf `main` baut GitHub automatisch (`.github/workflows/build.yml`) und veröffentlicht die
signierte APK als neuestes Release. MyIPTV fragt beim Öffnen der Startseite (höchstens alle 6 Stunden) und über
Einstellungen → „Nach Updates suchen“ nach einer neuen Version und installiert sie nach einer Bestätigung.

Neueste Version direkt laden (z. B. mit der App „Downloader“):
https://github.com/U-Mike/MyIPTV/releases/latest/download/MyIPTV.apk

Signiert wird mit dem Debug-Schlüssel des bisherigen Build-PCs (verschlüsselt in `signing/`, Passwort im
Secret `SIGNING_PASSWORD`). Deshalb installiert sich jede Version als Update über die vorhandene –
Einstellungen, Favoriten und per adb gesetzte Rechte bleiben erhalten. Das Protokoll des letzten Builds liegt
im Branch `ci-log`.

Am PC geht es weiterhin mit Android Studio (**Build → Build App Bundle(s) / APK(s) → Build APK(s)**) oder
`gradlew assembleDebug`; `gradlew test` führt die Parser-Tests aus.

## Projektaufbau

- `data/` – `Store` (Einstellungen), `Crypto` (Keystore), `XtreamSource`, `M3uSource`/`M3uParser`,
  `Downloads` (Warteschlange + Dienst)
- `ui/` – `LoginActivity`, `HomeActivity`, `BrowseActivity`, `PlayerActivity`, `DownloadsActivity`
- `app/src/test/` – Unit-Tests für den M3U-Parser
