#!/bin/bash
# Startet die gebaute App in iPhone- und iPad-Simulator gegen den nachgebildeten Anbieter und macht Bildschirmfotos.
set -x
APP="$1"; OUT="$2"; HERE="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$OUT"; cd "$OUT"
which ffmpeg || brew install ffmpeg >/dev/null 2>&1
ffmpeg -v error -y -f lavfi -i testsrc2=s=1280x720:r=25 -f lavfi -i sine=f=440:r=48000 -t 60 -c:v libx264 -preset ultrafast -b:v 1500k -pix_fmt yuv420p -g 25 -c:a aac -f mpegts probe.ts
ffmpeg -v error -y -i probe.ts -c copy -movflags +faststart film.mp4
python3 "$HERE/anbieter.py" 8099 & SRV=$!
FILME=60000 python3 "$HERE/anbieter.py" 8100 & SRV2=$!
xcrun simctl list devices available > geraete.txt
pick() { grep -E "$1" geraete.txt | tail -1 | grep -oE '[0-9A-F-]{36}'; }
for T in "iphone:iPhone 1[67] Pro \(" "ipad:iPad Pro 1[13]"; do
  N=${T%%:*}; ID=$(pick "${T#*:}"); [ -z "$ID" ] && ID=$(pick "$N" ) ; [ -z "$ID" ] && continue
  xcrun simctl boot "$ID"; xcrun simctl bootstatus "$ID" -b >/dev/null
  xcrun simctl install "$ID" "$APP"
  xcrun simctl spawn "$ID" log stream --level error --predicate 'process == "MyIPTV"' > "$N.log" & L=$!
  shot() {
    xcrun simctl terminate "$ID" de.myiptv.ios 2>/dev/null
    env $3 SIMCTL_CHILD_MYIPTV_PAGE="$1" xcrun simctl launch "$ID" de.myiptv.ios
    sleep "$2"; xcrun simctl io "$ID" screenshot --type=jpeg "${N}_$1$4.jpg"
  }
  export SIMCTL_CHILD_MYIPTV_DEMO=http://127.0.0.1:8099
  # „oberfläche“ im Commit-Text: nur die Seiten ansehen
  if git -C "$HERE" log -1 --format=%b | grep -q oberfläche; then
    SEITEN="home live movies guide look ort wetterort"; [ "$N" = iphone ] && SEITEN="home live kategorien senderinfo movies filmkat series show detail guide guideliste guidealle guide2 sendung settings downloads favorites weather help look ort wetterort"
    shot home 14 A=1; for P in $SEITEN; do shot $P 8 A=1; done
    # Himmel an anderen Orten, klares Wetter: Honolulu, Kapstadt, Tokio, Dresden
    export SIMCTL_CHILD_MYIPTV_WX=0,0,20
    for O in -36.85,174.76 51.05,13.74; do shot ruhe 9 "SIMCTL_CHILD_MYIPTV_ORT=$O" "_$O"; done
    export SIMCTL_CHILD_MYIPTV_ORT=51.05483,14.38745
    for H in 12 18.6 23; do shot home 9 SIMCTL_CHILD_MYIPTV_HOUR=$H _wehrsdorf_$H; done
    for J in spring summer winter; do
      xcrun simctl spawn "$ID" defaults write de.myiptv.ios season $J; shot home 9 SIMCTL_CHILD_MYIPTV_HOUR=12 _wehrsdorf_$J
    done
    shot home 9 SIMCTL_CHILD_MYIPTV_HOUR=23 _wehrsdorf_winternacht; xcrun simctl spawn "$ID" defaults delete de.myiptv.ios season
    shot ruhe 9 "SIMCTL_CHILD_MYIPTV_LAND=1 SIMCTL_CHILD_MYIPTV_HOUR=12" _wehrsdorf_quer; unset SIMCTL_CHILD_MYIPTV_ORT
    unset SIMCTL_CHILD_MYIPTV_WX
    if [ "$N" = iphone ]; then
      export SIMCTL_CHILD_MYIPTV_HOLD=1
      shot folgen 9 SIMCTL_CHILD_MYIPTV_UPRIGHT=1 _hoch; shot play 9 SIMCTL_CHILD_MYIPTV_UPRIGHT=1 _hoch; shot folgen 9 A=1; shot play 9 A=1
      export SIMCTL_CHILD_MYIPTV_LAND=1; for P in home live movies; do shot $P 8 A=1 _quer; done; unset SIMCTL_CHILD_MYIPTV_LAND SIMCTL_CHILD_MYIPTV_HOLD
      # Drehversuch auf der Startseite muss im Hochformat bleiben; nach dem Filmende zurück ins Hochformat
      shot home 8 SIMCTL_CHILD_MYIPTV_TURN=1 _gedreht; shot film 9 A=1; sleep 70; xcrun simctl io "$ID" screenshot --type=jpeg "${N}_film_ende.jpg"
    else shot play 9 SIMCTL_CHILD_MYIPTV_HOLD=1; fi
    # viele Filme, ständig öffnen und schließen: bleibt die Oberfläche stehen? erst neu, dann zum Vergleich der alte Ablauf
    export SIMCTL_CHILD_MYIPTV_DEMO=http://127.0.0.1:8100
    shot wechsel 150 A=1
    # Profile löschen: gilt nur hier und kommt durch den Abgleich nicht zurück
    unset SIMCTL_CHILD_MYIPTV_DEMO
    python3 "$HERE/geraet.py" & DEV=$!; dns-sd -R MyIPTV-probe _myiptv._tcp local 8098 >/dev/null & REG=$!
    shot loeschen 40 A=1
    kill $DEV $REG
    cp ~/Library/Logs/DiagnosticReports/MyIPTV*.ips . 2>/dev/null
    xcrun simctl shutdown "$ID"; continue
  fi
  # Aufnehmen lassen: Auftrag schicken, nachgebildeter Stick nimmt an, danach steht die Aufnahme in Downloads
  python3 "$HERE/github.py" 8097 >> github.log 2>&1 & GH=$!
  for i in $(seq 20); do curl -s 127.0.0.1:8097/geraete >/dev/null && break; sleep 1; done
  export SIMCTL_CHILD_MYIPTV_SHARE=http://127.0.0.1:8097/geraete
  shot order 6 A=1 _gesendet; sleep 6; xcrun simctl io "$ID" screenshot --type=jpeg "${N}_order_meldung.jpg"; sleep 6; xcrun simctl io "$ID" screenshot --type=jpeg "${N}_order_angenommen.jpg"
  sleep 14; xcrun simctl io "$ID" screenshot --type=jpeg "${N}_order_geloescht.jpg"
  shot aufnahmen 8 SIMCTL_CHILD_MYIPTV_LAND=1 _quer; shot live 7 SIMCTL_CHILD_MYIPTV_LAND=1 _aufnahmen
  shot aufnahmen 8 SIMCTL_CHILD_MYIPTV_ZWEI=1 _frank; shot aufnahmen 8 A=1 _probe
  xcrun simctl spawn "$ID" defaults write de.myiptv.ios tiles_off netflix_on,paramount_on; shot home 9 A=1 _netflix; shot home 9 SIMCTL_CHILD_MYIPTV_LAND=1 _netflix_quer; xcrun simctl spawn "$ID" defaults delete de.myiptv.ios tiles_off
  shot orte 5 A=1; shot epg 5 A=1; shot guide 7 A=1 _an
  xcrun simctl spawn "$ID" defaults write de.myiptv.ios guide_off nfl; shot guide 7 A=1 _nurcl
  xcrun simctl spawn "$ID" defaults write de.myiptv.ios guide_off cl,nfl; shot guide 7 A=1 _aus; xcrun simctl spawn "$ID" defaults delete de.myiptv.ios guide_off
  xcrun simctl spawn "$ID" defaults write de.myiptv.ios season winter; shot home 9 "SIMCTL_CHILD_MYIPTV_ORT=51.05483,14.38745 SIMCTL_CHILD_MYIPTV_HOUR=12 SIMCTL_CHILD_MYIPTV_LAND=1" _schnee; xcrun simctl spawn "$ID" defaults delete de.myiptv.ios season
  kill $GH
  python3 "$HERE/github.py" 8097 laeuft >> github.log 2>&1 & GH=$!; sleep 5
  shot stop 8 A=1 _frage; sleep 25; xcrun simctl io "$ID" screenshot --type=jpeg "${N}_stop_frei.jpg"
  unset SIMCTL_CHILD_MYIPTV_SHARE; kill $GH
  # „kurz“ im Commit-Text: nur die Aufnahmen prüfen
  if git -C "$HERE" log -1 --format=%b | grep -q kurz; then xcrun simctl shutdown "$ID"; continue; fi
  # Hochformat
  shot home 12 A=1; for P in live movies detail guide weather settings; do shot $P 7 A=1; done
  # Querformat wie auf dem Fernseher; Startseite mit fester Uhrzeit und festem Wetter zum Vergleichen
  export SIMCTL_CHILD_MYIPTV_LAND=1
  shot home 9 SIMCTL_CHILD_MYIPTV_HOUR=13 _quer_tag; SIMCTL_CHILD_MYIPTV_WX=2,40,3 shot home 9 SIMCTL_CHILD_MYIPTV_HOUR=23 _quer_nacht
  for P in live movies series show detail favorites downloads weather help settings look color; do shot $P 7 A=1 _quer; done
  shot guide 14 A=1 _quer; shot guide2 10 A=1 _quer; shot ruhe 14 SIMCTL_CHILD_MYIPTV_HOUR=23 _quer
  unset SIMCTL_CHILD_MYIPTV_LAND
  shot film 8 SIMCTL_CHILD_MYIPTV_HOLD=1 _bedienung; shot play 8 SIMCTL_CHILD_MYIPTV_HOLD=1 _bedienung; shot film 5 A=1; sleep 25; shot home 8 A=1 _nach_film; shot downloads 9 A=1
  shot play 14 A=1
  sleep 70; xcrun simctl io "$ID" screenshot --type=jpeg "${N}_play_nach_abriss.jpg"
  unset SIMCTL_CHILD_MYIPTV_DEMO; shot login 8 A=1
  # Heimnetz-Abgleich: nachgebildetes Gerät meldet sich, die App muss Playlist und Listen übernehmen
  python3 "$HERE/geraet.py" & DEV=$!; dns-sd -R MyIPTV-probe _myiptv._tcp local 8098 >/dev/null & REG=$!
  shot abgleich 15 A=1
  kill $DEV $REG
  shot neustart_ohne_geraet 10 A=1
  kill $L; cp ~/Library/Logs/DiagnosticReports/MyIPTV*.ips . 2>/dev/null
  xcrun simctl shutdown "$ID"
done
kill $SRV $SRV2; rm -f probe.ts film.mp4
for f in *.jpg; do sips -Z 1100 "$f" >/dev/null; done
ls -la
