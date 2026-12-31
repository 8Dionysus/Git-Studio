#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
apk="$(realpath "${1:?signed APK required}")"
tools="${ANDROID_HOME:?Android SDK required}/build-tools/37.0.0"
version="$(sed -n 's/.*versionName = "\([0-9.]*\)".*/\1/p' "$root/android/телефон/build.gradle.kts")"
report="$("$tools/apksigner" verify --verbose --print-certs "$apk")"
grep -q '^Number of signers: 1$' <<<"$report"
grep -q 'certificate SHA-256 digest: 4fd58d240c3c38cc5cbd30519fec7beff0ff447077600131b84de5f690e4ecab' <<<"$report"
metadata="$("$tools/aapt2" dump badging "$apk")"
grep -Fq "package: name='work.maister.gitstudio'" <<<"$metadata"
grep -Fq "versionName='$version'" <<<"$metadata"
grep -Fq "native-code: 'arm64-v8a'" <<<"$metadata"
printf 'Verified signed update-compatible ARM64 APK %s\n' "$version"
