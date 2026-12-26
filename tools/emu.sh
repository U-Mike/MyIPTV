#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320; adb shell settings put global window_animation_scale 1
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.5; done; }
p(){ sleep 2; adb exec-out screencap -p > $O/$1.png; }
OK=23; U=19; D=20; L=21; R=22; B=4
X=; [ $1 -ge 29 ] && X=$D
st --ei sel -1; sleep 16; p 00_dresden; k 82; sleep 3; k $X $D $D $D $OK; sleep 2; k $D $D $D $D $OK; sleep 2; k $D $OK; sleep 3
ort(){ adb shell input text $1; k 66; sleep 5; k $OK; sleep 4; k $B; sleep 1; k $B; sleep 5; p $2; k $U; k $U; sleep 4; k $L; sleep 4; p $2_ruhe; k $OK; sleep 3; k $R; }
menu(){ k 82; sleep 3; k $D $D $D $OK; sleep 2; k $D $D $D $D $OK; sleep 2; k $D $OK; sleep 3; }
ort Wehrsdorf 01_wehrsdorf; menu; ort Tokio 02_tokio; menu; ort Wehrsdorf 03_zurueck
st --ei sel -1; sleep 14; p 04_neustart
adb logcat -d | grep -E "AndroidRuntime|FATAL|Force finishing" | tail -200 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
