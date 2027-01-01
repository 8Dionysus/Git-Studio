#!/usr/bin/env bash
# Verify compiled production JVM branches, no account, API call or emulator.
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/.." && pwd)"
classes="$root/android/телефон/build/intermediates/built_in_kotlinc/release/compileReleaseKotlin/classes"
kotlin_version=2.5.0
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/$kotlin_version"
mapfile -t jars < <(find "$cache" -type f -name "kotlin-stdlib-$kotlin_version.jar")
[[ "${#jars[@]}" == 1 ]] || { echo "Cannot identify pinned Kotlin stdlib"; exit 1; }
androidjar="${ANDROID_HOME:?Android SDK required}/platforms/android-37.2/android.jar"
[[ -f "$androidjar" && -f "$classes/work/maister/gitstudio/GithubApi.class" ]]
t="$(mktemp -d)"; trap 'rm -rf -- "$t"' EXIT
classpath="$classes:${jars[0]}:$androidjar"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$classpath" -d "$t" "$root/android/qa/PollRecoveryHost.java"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$t:$classpath" work.maister.gitstudio.PollRecoveryHost
