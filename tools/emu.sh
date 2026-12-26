#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320; adb shell settings put global window_animation_scale 1
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.5; done; }
p(){ sleep 2; adb exec-out screencap -p > $O/$1.png; }
OK=23; U=19; D=20; L=21; R=22; B=4
st --ei sel -1; sleep 14; p 00_start; k 82; sleep 3; k $D $D $D $OK; sleep 2; k $D $D $D $D; p 01_darstellung; k $OK; sleep 2; p 02_ort
k $D $OK; sleep 3; p 03_formular; adb shell input text Xqzzyw; k 66; sleep 4; p 04_nichts; k $B; sleep 2; p 05_zurueck
k $OK; sleep 2; adb shell input text Neustadt; k 66; sleep 5; p 06_treffer; k $B; sleep 2; p 07_formular_wieder; k $B; sleep 1
k $OK; sleep 2; adb shell input text Rostock; k 66; sleep 5; p 08_rostock; k $OK; sleep 4; p 09_gewaehlt; k $OK; sleep 2; p 10_ort_haken; k $B $B $B; sleep 1; p 11_start
k $R $R $R $R $R $R $R; p 12_kachel; k $OK; sleep 14; p 13_wetter; k $B; sleep 2; p 14_zurueck
adb logcat -d | grep -E "AndroidRuntime|FATAL|Force finishing" | tail -200 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
