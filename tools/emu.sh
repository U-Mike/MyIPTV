#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320; adb shell settings put global window_animation_scale 1
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
S="adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup"
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.5; done; }
p(){ sleep 2; adb exec-out screencap -p > $O/$1.png; }
OK=23; U=19; D=20; L=21; R=22; B=4
adb shell settings put secure immersive_mode_confirmations confirmed
$S; sleep 14; p 01_start
k $R $R $R $R $R; p 02_wetter; k $D; p 03_musik; k $OK; p 04_nicht_installiert; sleep 3
k 82; p 05_einstellungen; k $D $D; k $OK; p 06_speicher; k $B; k $D; k $OK; p 07_darstellung
k $OK; p 08_farbe; k $L $L $L $L $L $L $L $L $L $D; p 09_farbe_gruen; k $OK; sleep 5; p 10_nach_wahl
k $D; k $OK; p 11_hintergrund; k $R $R $R $R $R $R $R $R $R $U; p 12_hg_neu; k $D $D $D $D $D $D; p 13_knopf; k $OK; sleep 5; p 14_nach_hg
k $D; k $OK; p 15_kacheln; k $OK $D $OK; p 16_aus; k $D $D $D $OK; p 17_dienst; k $D $OK; p 18_spotify; k $B $B $B; p 19_start_ohne_links
k $L; k $L; p 19b_fokus
$S --ei sel 40 --ei back 100 --es page HelpActivity; sleep 3; p 20_hilfe
$S --ei sel 40 --ei back 100 --es page LoginActivity; sleep 3; p 21_login
$S --ei sel 40 --ei back 100 --es page DownloadsActivity; sleep 4; p 22_downloads
$S --ei sel 40 --ei back 100 --es page GuideActivity; sleep 4; p 23_programm
$S --ei sel 5 --ei back 60 --es hide weather,music; sleep 6; p 24_ohne_rechts
if [ $1 -ge 29 ]; then
 $S --ez stereo true --ei sel 95 --ei back 120; sleep 6; p 30_3d; k 82; p 31_3d_menue; k $D $D $D $OK $OK; p 32_3d_farbe; k $B $B $B
fi
adb logcat -d | grep -E "AndroidRuntime|FATAL|de.myiptv|ActivityManager: (Process|Force)" | tail -300 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
