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
st; sleep 55; p 01_ohne; k $D; f "ohne: Live runter"; k $U; k $L $L; 
k 82; sleep 2; k $D $D $D $OK; sleep 2; p 02_darstellung; k $B $B
st --ez netflix true; sleep 9; p 03_mit
k $D; k $U; k 3; sleep 2; f "Start"; k $L; f "Live links"; k $D; f "YouTube runter"; k $D; f "Prime runter"; p 04_netflix_fokus; k $OK; p 05_nicht_installiert; sleep 4
k $R; f "Netflix rechts"; k $D; f "Live runter"; k $U; f "Sync hoch"
adb logcat -d | grep -E "FEHLER|FATAL" | tail -50 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
