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
st $P --ez wehrsdorf true --es season autumn --ef hour 13; sleep 60; p 01_tag
st $P --ef hour 18.9; sleep 15; p 02_abend
st $P --ef hour 23; sleep 15; p 03_nacht; sleep 12; p 04_nacht; sleep 12; p 05_nacht
adb shell dumpsys gfxinfo de.myiptv.tv | head -40 > $O/gfx.txt
st $P --es season winter --ef hour 23; sleep 20; p 06_winternacht
kill $SRV; cp tools/anbieter8099.log $O/ 2>/dev/null
adb logcat -d | grep -E "FEHLER|FATAL" | tail -50 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
