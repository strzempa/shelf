#!/bin/bash
# Builds build/Shelf.apk without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
#
# Needs the Android SDK (build-tools and a platform) and a JDK 17+. Signing key, in order:
#   KEYSTORE / KEYSTORE_PASS / KEY_ALIAS from the environment or from ./local.env,
#   otherwise a throw-away key is generated in ./local.keystore on the first build.
set -euo pipefail
cd "$(dirname "$0")"
[ -f local.env ] && . ./local.env

SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${ANDROID_SDK:-}}}
[ -d "$SDK" ] || { echo "Set ANDROID_HOME to your Android SDK" >&2; exit 1; }
BT=$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)
JAR=$(ls -d "$SDK"/platforms/android-*/android.jar | sort -V | tail -1)

KEYSTORE=${KEYSTORE:-local.keystore}
KEYSTORE_PASS=${KEYSTORE_PASS:-android}
KEY_ALIAS=${KEY_ALIAS:-shelf}
[ -f "$KEYSTORE" ] || keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KEYSTORE_PASS" -keypass "$KEYSTORE_PASS" \
  -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Shelf" >/dev/null

# Release builds set VERSION_NAME (from the git tag, e.g. 1.2.0); the code is derived from it.
VERSION_ARGS=()
if [ -n "${VERSION_NAME:-}" ]; then
  IFS=. read -r v1 v2 v3 <<< "$VERSION_NAME"
  VERSION_CODE=${VERSION_CODE:-$(( ${v1:-0} * 10000 + ${v2:-0} * 100 + ${v3:-0} ))}
  VERSION_ARGS=(--version-name "$VERSION_NAME" --version-code "$VERSION_CODE" --replace-version)
fi

rm -rf build && mkdir -p build/gen build/classes build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$JAR" ${VERSION_ARGS[@]+"${VERSION_ARGS[@]}"} --manifest AndroidManifest.xml --java build/gen -o build/unsigned.apk build/res.zip
javac --release 8 -Xlint:-options -encoding UTF-8 -classpath "$JAR" -d build/classes $(find src build/gen -name '*.java')
"$BT/d8" --min-api 22 --lib "$JAR" --output build/dex $(find build/classes -name '*.class')
cp build/unsigned.apk build/with-dex.apk
(cd build/dex && zip -q ../with-dex.apk classes.dex)
"$BT/zipalign" -f -p 4 build/with-dex.apk build/aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KEYSTORE_PASS" --ks-key-alias "$KEY_ALIAS" \
  --out build/Shelf.apk build/aligned.apk
echo "OK: $(pwd)/build/Shelf.apk"
