#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.7; done; }
p(){ sleep 1; adb exec-out screencap -p > $O/$1.png; }
f(){ adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; echo "$1: $(adb shell cat /sdcard/u.xml | grep -o '<node[^>]*focused="true"[^>]*' | grep -o 'resource-id="[^"]*"')" >> $O/fokus.txt; }
OK=23; U=19; D=20; L=21; R=22; B=4
st; sleep 55; k 82; sleep 3; k $B; sleep 1
# Netflix im Menü einschalten: Einstellungen → Darstellung → Kacheln → dritte Zeile
k 82; sleep 3; k $D $D $D $OK; sleep 3; k $D $D $D $OK; sleep 3; k $D $D; p 01_menue_aus; k $OK; p 02_menue_an; k $B $B $B; sleep 2; p 03_mit
st; sleep 9; f "Start"; k $L; f "Live links"; k $D; f "YouTube runter"; k $D; f "Prime runter"; p 04_netflix_fokus
k $OK; p 05_nicht_installiert; sleep 5; f "nach OK"
k $R; f "Netflix rechts"; k $D; f "Live runter"; k $U; f "Sync hoch"; k $D; f "Netflix runter"
st; sleep 9; k $R $R; f "Serien"; k $D; f "Serien runter"
adb logcat -d | grep -E "FEHLER|FATAL" | tail -50 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
