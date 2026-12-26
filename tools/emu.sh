#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.7; done; }
p(){ sleep 1; adb exec-out screencap -p > $O/$1.png; }
st --ez netflix true --ez paramount true; sleep 55; k 82; sleep 2; k 4; sleep 1; k 21 21 21; k 22; p 01_start
k 22 22 22 22 22 20; p 02_netflix; k 20; p 03_paramount; k 23; p 04_ok; k 21; p 05_links; k 22 20 20 20; p 06_musik; k 19; p 07_hoch; k 21 20; p 08_unten
adb logcat -d | grep -E "FEHLER|FATAL" | tail -50 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
