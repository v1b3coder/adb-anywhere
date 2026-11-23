#!/bin/sh
# build.sh - build the stub VPN the pairing screencast needs, into
# build/screencast/demo-vpn.apk. Needs the Android SDK build-tools and a JDK; no
# Gradle, because this is a fixture with two classes, not part of the app.
set -eu
cd "$(dirname "$0")"
root=$(cd ../.. && pwd)
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
tools=$(ls -d "$sdk"/build-tools/* 2>/dev/null | sort -V | tail -1)
jar=$sdk/platforms/android-36/android.jar
out=$root/build/screencast/vpn
apk=$root/build/screencast/demo-vpn.apk
keystore=$root/build/screencast/demo-vpn.keystore

test -n "$tools" || { echo "no build-tools in $sdk" >&2; exit 1; }
test -x "$tools/aapt2" || { echo "no aapt2 in $tools" >&2; exit 1; }

rm -rf "$out" "$apk"
mkdir -p "$out/classes"

javac -Xlint:-options -source 17 -target 17 -classpath "$jar" -d "$out/classes" \
	$(find src -name '*.java')
"$tools/d8" --lib "$jar" --output "$out" $(find "$out/classes" -name '*.class')

"$tools/aapt2" link -o "$out/base.apk" -I "$jar" --manifest AndroidManifest.xml
cp "$out/base.apk" "$apk"
(cd "$out" && zip -q "$apk" classes.dex)
"$tools/zipalign" -f 4 "$apk" "$out/aligned.apk"

if [ ! -f "$keystore" ]; then
	keytool -genkeypair -keystore "$keystore" -storepass android -keypass android \
		-alias demo -keyalg RSA -keysize 2048 -validity 3650 \
		-dname "CN=screencast" >/dev/null 2>&1
fi
"$tools/apksigner" sign --ks "$keystore" --ks-pass pass:android --key-pass pass:android \
	--out "$apk" "$out/aligned.apk"
echo "$apk"
