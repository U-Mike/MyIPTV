#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320; adb shell settings put global window_animation_scale 1
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.5; done; }
p(){ sleep 2; adb exec-out screencap -p > $O/$1.png; }
OK=23; U=19; D=20; L=21; R=22; B=4
st --ei sel -1; sleep 14; k 82; sleep 3; k $D $D $D; p 00_haupt; k $OK; sleep 3; k $D $D; p 01_menue; k $OK; sleep 2; p 02_skala; k $L $L $L $L $L $D $D; p 02b_farbe; k $OK; p 03_fokus_knopf; k $OK; sleep 7; p 04_nach_wahl
k $B; sleep 1; k $B; sleep 1; k $L $R; p 05_start; k 82; sleep 3; k $U $D $D $D $D $D $OK; sleep 2; p 06_hilfe; k $B $B
if [ $1 -ge 29 ]; then st --ei sel 45 --ei edge 78 --ez stereo true; sleep 9; k $R; p 10_3d; k 82; sleep 2; p 11_3d_menue; fi
adb logcat -d | grep -E "AndroidRuntime|FATAL|Force finishing" | tail -200 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
