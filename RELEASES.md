# Releases
Platform versions are independent. Use tags `fedora-v0.3.3` and `android-v0.3`, with brief notes in notes/.

## Build / verify
Fedora x86-64, Rust with Cargo, system SQLite, Python 3/PyGObject/GTK4, git, gh (only for explicit GitHub GET).
```sh
scripts/build-fedora.sh
scripts/verify-fedora.sh release-assets/Git-Studio-0.3.3-fedora-x86_64.tar.gz
```
Android: JDK 21, Gradle 9.9.4, Android SDK 37.2 + Build Tools 37.0.0. Existing signed APKs are update-compatible only with the same signer; do not create a new signing key for preview updates.
```sh
export ANDROID_HOME=/path/to/android-sdk
export GIT_STUDIO_SIGNING_PROPERTIES=/secure/local/signing.properties
export GIT_STUDIO_GITHUB_CLIENT_ID=PUBLIC_APP_CLIENT_ID
export GIT_STUDIO_GITHUB_APP_SLUG=public-app-slug
scripts/build-android.sh
scripts/verify-android.sh release-assets/Git-Studio-Android-0.3-arm64.apk
```
Optional GRADLE_BIN, GRADLE_OFFLINE=1 and CARGO_OFFLINE=1 use installed tools/cache. Signing file and sibling polka.p12 never enter Git. The desired public GitHub App client ID/slug are external build settings, not secrets; no client secret/private key. Build configuration may be blank to retain offline-only mode, but do not publish an offline-only APK as the configured release.

Scripts verify version/ABI and the established signing certificate for release APKs. Use locally generated SHA256SUMS; publish the staged, verified artifact and corresponding notes only, with a preview flag until actual devices are verified. Do not upload private app state, real account fixtures, signing files, debug artifacts or credentials.
