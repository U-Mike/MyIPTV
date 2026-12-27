#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.7; done; }
p(){ sleep 1; adb exec-out screencap -p > $O/$1.png; }
st --es an netflix,paramount; sleep 55; k 82; sleep 2; k 4; sleep 1; k 20 20 20; p 01_sync; k 19; p 02_prime
k 19 22 22 22 22 22; p 03_downloads; k 22; p 04_paramount; k 22; p 05_wetter; k 20; p 06_netflix; k 21; p 07_musik; k 21; p 08_downloads; k 20; p 09_unten
st --es aus music; sleep 8; k 20 20 20 19 19 22 22 22 22 22 22 22 20; p 10_drei_netflix; k 21; p 11_drei_paramount
st --es aus netflix,paramount --es an music; sleep 8; p 12_wie_frueher
st --es aus weather --es an netflix,paramount; sleep 8; p 13_ohne_wetter
st --es an weather; sleep 8; p 14_alle
adb logcat -d | grep -E "FEHLER|FATAL" | tail -50 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
