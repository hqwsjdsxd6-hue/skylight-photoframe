#!/bin/bash
# Builds build/photoframe.apk, signed with YOUR OWN key (created on first run, kept outside the repo in ~/.photoframe-signing).
# Keep that key: an update can only replace an installed copy if it is signed with the same key.
set -euo pipefail; cd "$(dirname "$0")"
[ -d sdk ] || { echo "Run ./setup-sdk.sh first."; exit 1; }
AJ=$(find sdk/platform -name android.jar | head -1); BT=$(dirname "$(find sdk/build-tools -name aapt2 | head -1)")
KEYDIR="${PHOTOFRAME_KEYDIR:-$HOME/.photoframe-signing}"; KS="$KEYDIR/release.keystore"; PW="$KEYDIR/keystore.pass"
if [ ! -f "$KS" ]; then
  mkdir -p "$KEYDIR"; chmod 700 "$KEYDIR"
  (umask 077; head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | cut -c1-24 > "$PW")
  keytool -genkeypair -keystore "$KS" -storepass:file "$PW" -keypass:file "$PW" -alias photoframe -storetype PKCS12 -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=photoframe" >/dev/null
  echo "Created a new signing key in $KEYDIR (back it up; never share or commit it)."
fi
rm -rf build; mkdir -p build/obj build/dex
java -jar sdk/ecj.jar -1.8 -encoding UTF-8 -nowarn -bootclasspath "$AJ" -d build/obj $(find src -name '*.java')
"$BT/d8" --lib "$AJ" --min-api 21 --output build/dex $(find build/obj -name '*.class')
"$BT/aapt2" link -o build/base.apk --manifest AndroidManifest.xml -I "$AJ" --min-sdk-version 21 --target-sdk-version 22
(cd build/dex && zip -q ../base.apk classes.dex)
"$BT/zipalign" -p -f 4 build/base.apk build/aligned.apk
"$BT/apksigner" sign --ks "$KS" --ks-pass "file:$PW" --out build/photoframe.apk build/aligned.apk
"$BT/apksigner" verify build/photoframe.apk && echo "built $(pwd)/build/photoframe.apk"
