# GitHub preview releases

Build locally with the documented build scripts and signer configuration. Keep Android signing keys outside the checkout. Update version and the corresponding concise note in notes/, and commit/push source before publishing. For each platform run the command below, with the new version and matching artefact path. With no --publish, the tool verifies locally; with --publish, it creates an immutable tag, uploads a draft, verifies downloaded SHA-256, and publishes.

- Android: `python scripts/publish.py --repo 8Dionysus/Git-Studio --tag android-v0.2 --title 'Git Studio Android 0.2' --notes notes/android-v0.2.md --asset release-assets/Git-Studio-Android-0.2-arm64.apk --apk-cert 4fd58d240c3c38cc5cbd30519fec7beff0ff447077600131b84de5f690e4ecab --publish`
- Fedora: `python scripts/publish.py --repo 8Dionysus/Git-Studio --tag fedora-v0.3.0 --title 'Git Studio Fedora 0.3.0' --notes notes/fedora-v0.3.0.md --asset release-assets/Git-Studio-0.3.0-fedora-x86_64.tar.gz --publish`

For future versions, update all version references consistently. The script checks the signed APK's pinned certificate and does not upload keys. Preview is the default; only explicit --stable marks stable. An existing tag/release is never overwritten.
