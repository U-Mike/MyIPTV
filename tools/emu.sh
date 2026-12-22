#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320; adb shell settings put global window_animation_scale 1
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.5; done; }
p(){ sleep 2; adb exec-out screencap -p > $O/$1.png; }
OK=23; U=19; D=20; L=21; R=22; B=4
C="--ei sel 45 --ei back 104"
st $C; sleep 14; k $L $R $R $R $R $R $R; p 01_wetter; k $D; p 02_musik; k $OK; p 03_meldung; sleep 3; k $L; p 04_links_von_musik; k $R; p 05_rechts
for x in Help Login Downloads Guide Browse Weather; do st $C --es page ${x}Activity; sleep 5; k $D $D; p 1_$x; done
st $C --es hide weather,music; sleep 8; k $R $R $R $R $R $R; p 20_ohne_rechts
st $C --es hide weather,prime; sleep 8; p 21_je_eine
if [ $1 -ge 29 ]; then
 st $C --ez stereo true; sleep 9; k $R; p 30_3d; k 82; p 31_3d_menue; k $D $D $D $OK $OK; p 32_3d_farbe; k $B $B $B
 for x in Downloads Help; do st $C --ez stereo true --es page HomeActivity; sleep 4; [ $x = Downloads ] && k $R $R $R $R $R $OK || k 82 $U $D $D $D $D $D $OK; sleep 3; p 33_3d_$x; done
fi
adb logcat -d | grep -E "AndroidRuntime|FATAL|Force finishing" | tail -200 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
