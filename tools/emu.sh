#!/bin/bash
O=shots/$1; mkdir -p $O
adb shell wm size 1920x1080; adb shell wm density 320
adb logcat -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
st(){ adb shell am force-stop de.myiptv.tv; adb shell am start -W -n de.myiptv.tv/de.myiptv.tv.TestSetup "$@"; }
k(){ for x in "$@"; do adb shell input keyevent $x; sleep 0.7; done; }
p(){ sleep 1; adb exec-out screencap -p > $O/$1.png; }
st --ez netflix true --ez paramount true; sleep 55; k 82; sleep 2; k 4; sleep 1; k 20 20; p 01_sync; k 19; p 02_prime
k 19 22 22 22 22 22 22 20; p 03_netflix; k 20; p 04_paramount; k 23; p 05_ok_fehlt; k 20; p 06_musik; k 21; p 07_downloads; k 20; p 08_unten
# Ersatz-App „Paramount+“ mit unbekanntem Paketnamen
SDK=$ANDROID_HOME; BT=$(ls -d $SDK/build-tools/* | tail -1); PL=$(ls -d $SDK/platforms/android-* | tail -1)
D=$(mktemp -d); mkdir -p $D/res/drawable
echo '<shape xmlns:android="http://schemas.android.com/apk/res/android"><solid android:color="#FF8800"/><size android:width="48dp" android:height="48dp"/></shape>' > $D/res/drawable/ic.xml
cat > $D/AndroidManifest.xml <<X
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.viacom.probe"><uses-sdk android:minSdkVersion="23" android:targetSdkVersion="30"/>
<application android:hasCode="false" android:label="Paramount+" android:icon="@drawable/ic"><activity android:name="android.app.Activity" android:exported="true"><intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LEANBACK_LAUNCHER"/></intent-filter></activity></application></manifest>
X
{ $BT/aapt2 compile --dir $D/res -o $D/r.zip && $BT/aapt2 link -I $PL/android.jar --manifest $D/AndroidManifest.xml -o $D/u.apk $D/r.zip && $BT/zipalign 4 $D/u.apk $D/a.apk
keytool -genkeypair -keystore $D/k -storepass android -keypass android -alias a -dname CN=a -keyalg RSA -validity 99
$BT/apksigner sign --ks $D/k --ks-pass pass:android $D/a.apk; adb install -r $D/a.apk; } > $O/ersatz.txt 2>&1
st; sleep 8; k 20 20 19 19 22 22 22 22 22 22 20 20; p 09_symbol; k 23; sleep 3; adb shell dumpsys activity activities | grep -iE "mResumedActivity|topResumed" > $O/vorn.txt
adb logcat -d | grep -E "FEHLER|FATAL" | tail -50 > $O/log.txt
adb logcat -d -b crash > $O/crash.txt
true
