#!/usr/bin/env bash
# Build the tiny Android client directly with SDK tools. No server config is read.
set -euo pipefail
umask 077
cd "$(dirname "$0")"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Android/Sdk"}}
tools=${DROID_BUILD_TOOLS:-"$sdk/build-tools/35.0.0"}
jar=${DROID_ANDROID_JAR:-"$sdk/platforms/android-34/android.jar"}
signing=${DROID_SIGNING_DIR:-"$HOME/.local/share/codex-droid-signing"}
mode=${1:-debug}
flags=()
out=out/Codex-Droid.apk
case "$mode" in
  debug) flags+=(--debug-mode); out=out/Codex-Droid-debug.apk ;;
  release) ;;
  *) echo "Usage: ./build.sh [debug|release]" >&2; exit 2 ;;
esac
for file in "$tools"/{aapt2,d8,zipalign,apksigner} "$jar"; do
  [[ -f "$file" ]] || { echo "Missing Android SDK file $file" >&2; exit 1; }
done
mkdir -p out "$signing"
build=$(mktemp -d)
trap 'rm -rf -- "$build"' EXIT
mkdir -p "$build"/{classes,gen,dex,res/raw}
cp -R android/res/. "$build/res/"
python3 - "$mode" "$build" <<'PY'
import json,sys
from pathlib import Path
from codex_droid import VERSION_CODE, __version__
meta = dict(code=VERSION_CODE,version=__version__,channel=sys.argv[1])
root = Path(sys.argv[2])
(root/"res/raw/droid_release.json").write_text(json.dumps(meta))
(root/"version").write_text(f"{VERSION_CODE} {__version__}\n")
PY
read -r code name < "$build/version"
"$tools/aapt2" compile --dir "$build/res" -o "$build/resources.zip"
"$tools/aapt2" link -I "$jar" --manifest android/AndroidManifest.xml --min-sdk-version 28 \
    --target-sdk-version 34 --version-code "$code" --version-name "$name" "${flags[@]}" \
    --java "$build/gen" "$build/resources.zip" -o "$build/unsigned.apk"
"$tools/aapt2" optimize --collapse-resource-names -o "$build/resources.apk" "$build/unsigned.apk"
mv "$build/resources.apk" "$build/unsigned.apk"
mapfile -d '' java_sources < <(find android/src "$build/gen" -name '*.java' -print0)
javac -J-Xmx300m -Xlint:-options -encoding UTF-8 --release 8 -classpath "$jar" -d "$build/classes" "${java_sources[@]}"
mapfile -d '' classes < <(find "$build/classes" -name '*.class' -print0)
"$tools/d8" --release --min-api 28 --lib "$jar" --output "$build/dex" "${classes[@]}"
(cd "$build/dex" && zip -q -9 "$build/unsigned.apk" *.dex)
"$tools/zipalign" -f 4 "$build/unsigned.apk" "$build/aligned.apk"
key="$signing/$mode.p12"
pass="$signing/$mode.password"
if [[ ! -e "$key" && ! -e "$pass" ]]; then
    echo "Generating a new $mode signing identity in $signing" >&2
    python3 -c 'import secrets; print(secrets.token_hex(32))' > "$pass"
    keytool -genkeypair -storetype PKCS12 -keystore "$key" -storepass:file "$pass" \
      -alias droid -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Codex Droid $mode"
fi
"$tools/apksigner" sign --ks "$key" --ks-key-alias droid --ks-pass "file:$pass" \
    --out "$build/app.apk" "$build/aligned.apk"
"$tools/apksigner" verify --min-sdk-version 28 "$build/app.apk"
"$tools/zipalign" -c 4 "$build/app.apk"
if [[ -f "$out" ]]; then
    for package in "$out" "$build/app.apk"; do
        "$tools/apksigner" verify --print-certs "$package" | grep 'certificate SHA-256 digest:' > "$build/$(basename "$package").cert"
    done
    cmp "$build/$(basename "$out").cert" "$build/app.apk.cert" || { echo "Signing certificate changed" >&2; exit 1; }
fi
install -m 600 "$build/app.apk" "$out.tmp"
mv "$out.tmp" "$out"
if [[ "$mode" == release ]]; then
    python3 scripts/update_manifest.py "$out" out/update.json
fi
sha256sum "$out"
