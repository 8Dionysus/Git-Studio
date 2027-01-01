#!/usr/bin/env bash
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/.." && pwd)"
: "${ANDROID_HOME:?Android SDK required}"
: "${GIT_STUDIO_SIGNING_PROPERTIES:?local signing properties required}"
: "${GIT_STUDIO_GITHUB_CLIENT_ID:?public GitHub App client ID required}"
: "${GIT_STUDIO_GITHUB_APP_SLUG:?public GitHub App slug required}"
[[ -r "$GIT_STUDIO_SIGNING_PROPERTIES" && -r "$(dirname "$GIT_STUDIO_SIGNING_PROPERTIES")/polka.p12" ]]
export GIT_STUDIO_SIGNING_PROPERTIES="$(realpath "$GIT_STUDIO_SIGNING_PROPERTIES")"
cd "$root/android/телефон"
version="$(sed -n 's/.*versionName = "\([0-9.]*\)".*/\1/p' build.gradle.kts)"
[[ "$version" =~ ^[0-9]+\.[0-9]+(\.[0-9]+)?$ ]]
flags=(--console=plain --max-workers=2); [[ "${GRADLE_OFFLINE:-0}" != 1 ]] || flags+=(--offline)
"${GRADLE_BIN:-gradle}" "${flags[@]}" -Pabi=arm64-v8a assembleRelease
"$root/scripts/verify-android-source.sh"
mapfile -t apks < <(find build/outputs/apk/release -maxdepth 1 -name '*.apk' -type f)
[[ "${#apks[@]}" == 1 ]]
mkdir -p "$root/release-assets"
out="$root/release-assets/Git-Studio-Android-$version-arm64.apk"
cp "${apks[0]}" "$out.tmp"; mv "$out.tmp" "$out"
"$root/scripts/verify-android.sh" "$out"
(cd "$root/release-assets"; sha256sum "$(basename "$out")" >"$(basename "$out").SHA256SUMS")
