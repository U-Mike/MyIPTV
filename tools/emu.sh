#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320; adb shell settings put global window_animation_scale 1
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.7; done; }
p(){ sleep 2; adb exec-out screencap -p > $O/$1.png; }
OK=23; U=19; D=20; L=21; R=22; B=4
st; sleep 55; p 01_start_mike
st --es profil frank; sleep 9; p 02_start_frank
st --es profil frank --es page DownloadsActivity; sleep 7; p 03_downloads_frank; k $D; p 04_filme_frank
st --es profil mike --es page DownloadsActivity; sleep 7; p 05_downloads_mike; k $D; p 06_filme_mike; k $U $OK; sleep 1
k $R $OK; sleep 1; k $D $D $D $D $D; p 07_menue; k $OK; p 08_profil_aendern
adb logcat -d | grep -E "PROFILTEST|MyIPTV-Listen|MyIPTV-Profil|AndroidRuntime|FATAL|Force finishing" | tail -200 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
