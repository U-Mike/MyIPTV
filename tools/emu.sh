#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.7; done; }
p(){ sleep 1; adb exec-out screencap -p > $O/$1.png; }
(cd tools && python3 anbieter.py 8099) & SRV=$!; sleep 2; adb reverse tcp:8099 tcp:8099
P="--es profil probe"
st $P; sleep 60; st $P --es page GuideActivity; sleep 20; p 01_epg_beide
st $P --ei menu 18; sleep 10; k 20 19; p 02_menue; k 23; sleep 1; p 03_orte; k 20 23; sleep 2; p 04_gewaehlt; k 23; sleep 1; p 05_orte2; k 4 4 4; sleep 8; p 06_wehrsdorf
st $P --es season winter; sleep 15; p 07_winter
st $P --ei menu 19; sleep 8; k 20 19 23; sleep 1; p 08_epgmenue; k 23; p 09_nfl_aus; k 4; p 10_wert
st $P --es page GuideActivity; sleep 12; p 11_epg_cl
st $P --es page GuideActivity --es sportaus nfl,cl; sleep 12; p 12_epg_ohne; k 22; sleep 1; k 20; p 13_epg_ohne2
kill $SRV; cp tools/anbieter8099.log $O/ 2>/dev/null
adb logcat -d | grep -E "FEHLER|FATAL" | tail -50 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
