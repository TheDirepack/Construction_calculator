#!/usr/bin/env bash
set -euo pipefail
umask 077

: "${RELEASE_KEYSTORE_BASE64:?Configure the persistent release keystore secret}"
: "${RELEASE_STORE_PASSWORD:?Configure the keystore password secret}"
: "${RELEASE_KEY_ALIAS:?Configure the release key alias secret}"
: "${RELEASE_KEY_PASSWORD:?Configure the release key password secret}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
build_tools="${BUILD_TOOLS:?BUILD_TOOLS must select the SDK build-tools package}"
[[ "$build_tools" == build-tools\;* ]]
tools="$sdk/build-tools/${build_tools#build-tools;}"

# Only sign the candidate qualified by the earlier jobs in this run.
(cd ci-release && sha256sum --check unsigned.sha256)
grep -Fx "commit=$(git rev-parse HEAD)" ci-release/BUILD-INFO.txt
[[ "${GITHUB_REF_NAME:?}" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]
grep -F "versionName='${GITHUB_REF_NAME#v}'" ci-release/BUILD-INFO.txt

keydir=$(mktemp -d "${RUNNER_TEMP:-/tmp}/release-signing.XXXXXXXX")
trap 'rm -rf -- "$keydir"' EXIT
printf '%s' "$RELEASE_KEYSTORE_BASE64" | base64 --decode > "$keydir/release.jks"
unset RELEASE_KEYSTORE_BASE64
mkdir -p release
# Alignment must happen before signing. Do not modify the signed APK afterward.
"$tools/zipalign" -P 16 -f 4 ci-release/app-release-unsigned.apk "$keydir/aligned.apk"
"$tools/apksigner" sign \
    --ks "$keydir/release.jks" \
    --ks-key-alias "$RELEASE_KEY_ALIAS" \
    --ks-pass env:RELEASE_STORE_PASSWORD \
    --key-pass env:RELEASE_KEY_PASSWORD \
    --out release/construction-calculator.apk "$keydir/aligned.apk"
unset RELEASE_STORE_PASSWORD RELEASE_KEY_PASSWORD
"$tools/apksigner" verify --verbose --print-certs release/construction-calculator.apk
"$tools/zipalign" -c -P 16 4 release/construction-calculator.apk
unzip -tq release/construction-calculator.apk
"$tools/aapt" dump badging release/construction-calculator.apk > "$keydir/signed-badging.txt"
grep "^package: " "$keydir/signed-badging.txt" > "$keydir/signed-package.txt"
grep "^package: " ci-release/BUILD-INFO.txt > "$keydir/expected-package.txt"
cmp "$keydir/expected-package.txt" "$keydir/signed-package.txt"
cp ci-release/BUILD-INFO.txt release/BUILD-INFO.txt
(cd release && sha256sum construction-calculator.apk > SHA256SUMS && sha256sum --check SHA256SUMS)
