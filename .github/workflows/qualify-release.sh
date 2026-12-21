#!/usr/bin/env bash
set -euo pipefail

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
build_tools="${BUILD_TOOLS:?BUILD_TOOLS must select the SDK build-tools package}"
[[ "$build_tools" == build-tools\;* ]]
tools="$sdk/build-tools/${build_tools#build-tools;}"
apk=app/build/outputs/apk/release/app-release-unsigned.apk
test -s "$apk"
mkdir -p ci-release
# Validate the APK container and manifest using the installed Android tools.
unzip -tq "$apk"
"$tools/aapt" dump badging "$apk" > ci-release/badging.txt
package_line=$(grep "^package: " ci-release/badging.txt)
[[ "$package_line" == *"name='com.thedirepack.constructioncalc'"* ]]
if [[ "${GITHUB_EVENT_NAME:-}" == push && "${GITHUB_REF:-}" == refs/tags/v* ]]; then
    [[ "$GITHUB_REF_NAME" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]
    [[ "$package_line" == *"versionName='${GITHUB_REF_NAME#v}'"* ]] || {
        echo "::error::APK versionName must match release tag $GITHUB_REF_NAME"
        exit 1
    }
fi
cp -- "$apk" ci-release/app-release-unsigned.apk
{
    printf 'commit=%s\n' "$(git rev-parse HEAD)"
    printf '%s\n' "$package_line"
} > ci-release/BUILD-INFO.txt
(cd ci-release && sha256sum app-release-unsigned.apk > unsigned.sha256)
