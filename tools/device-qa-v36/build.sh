#!/usr/bin/env bash
set -euo pipefail
umask 077
variant="${2:-landscape}"
case "$variant" in
    landscape) manifest=AndroidManifest.xml ;;
    icon) manifest=AndroidManifest.icon.xml ;;
    *) echo 'Expected landscape or icon variant' >&2; exit 2 ;;
esac
here="$(cd -- "$(dirname -- "$0")" && pwd -P)"
out="${1:?pass an absolute output APK path}"
[[ "$out" == /* && "$out" == *.apk && ! -e "$out" ]] || { echo "Expected a new absolute APK path" >&2; exit 2; }
sdk="${ANDROID_HOME:?set ANDROID_HOME}"
bt="$sdk/build-tools/${ANDROID_BUILD_TOOLS_VERSION:-34.0.0}"
platform="$sdk/platforms/android-36/android.jar"
work="$(mktemp -d /tmp/mika-v36-landscape.XXXXXXXX)"
cleanup() {
    local path
    path="$(realpath -- "$work")" || return
    [[ "$path" =~ ^/tmp/mika-v36-landscape\.[[:alnum:]]{8}$ && ! -L "$work" ]] || return
    rm -rf -- "$path"
}
trap cleanup EXIT
mkdir -p "$work"/{classes,dex}
cp -- "$here/$manifest" "$work/AndroidManifest.xml"
"$bt/aapt" package -f -M "$work/AndroidManifest.xml" -I "$platform" -F "$work/fixture.apk"
find "$here/src" -type f -name '*.java' -print0 |
    xargs -0 javac --release 8 -encoding UTF-8 -classpath "$platform" -d "$work/classes"
jar cf "$work/classes.jar" -C "$work/classes" .
"$bt/d8" --release --min-api 29 --lib "$platform" --output "$work/dex" "$work/classes.jar"
(cd "$work/dex"; "$bt/aapt" add "$work/fixture.apk" classes.dex)
"$bt/zipalign" -p -f 4 "$work/fixture.apk" "$work/aligned.apk"
export QA_KPASS="$(openssl rand -hex 24)"
keytool -genkeypair -noprompt -keystore "$work/fixture.p12" -storetype PKCS12 -alias qa     -storepass:env QA_KPASS -keypass:env QA_KPASS -keyalg RSA -keysize 2048 -validity 3650     -dname "CN=Isolated Landscape QA Fixture" >/dev/null
"$bt/apksigner" sign --ks "$work/fixture.p12" --ks-key-alias qa --ks-pass env:QA_KPASS --key-pass env:QA_KPASS \
    --v4-signing-enabled false --out "$work/signed.apk" "$work/aligned.apk"
unset QA_KPASS
"$bt/apksigner" verify "$work/signed.apk"
"$bt/zipalign" -c -p 4 "$work/signed.apk"
"$bt/aapt" dump badging "$work/signed.apk" > "$work/badging"
! grep -Eq '^uses-(permission|implied-permission)' "$work/badging"
grep -E '^(package:|launchable-activity:)' "$work/badging"
cp --no-clobber -- "$work/signed.apk" "$out"
sha256sum -- "$out"
