#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.7; done; }
p(){ sleep 1; adb exec-out screencap -p > $O/$1.png; }
st --es an netflix,paramount; sleep 55; k 82; sleep 2; k 4; sleep 1; k 20 20 20 19 19 22 22 22 22 22 22; p 01_netflix; k 20; p 02_paramount
k 22; p 03_musik; k 19; p 04_wetter; k 21; p 05_netflix; k 20 21; p 06_downloads
st --es aus music; sleep 8; k 20 20 20 19 19 22 22 22 22 22 22 20; p 07_ohne_musik; k 22; p 08_wetter; k 21; p 09_netflix
st --es aus weather; sleep 8; p 10_nur_beide
st --es aus paramount --es an weather,music; sleep 8; p 11_ohne_paramount
st --es an paramount; sleep 8; p 12_alle
st --es aus netflix; sleep 8; p 13_ohne_netflix
adb logcat -d | grep -E "FEHLER|FATAL" | tail -50 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
