# Git Studio

Local-first repository studio: Rust/SQLite + native GTK4 on Fedora, Kotlin/Jetpack Compose on Android. Preview releases are separated by platform.

- **Fedora 0.3.3**: read-only GitHub metadata, local Git repository bundles and verified restore, explicit bounded GitHub metadata archives (optionally CI metadata) and portable snapshots. No automatic network jobs or full GitHub restore.
- **Android 0.3**: portable snapshot import, optional official GitHub App device flow with transient retry, authenticated encrypted cache, readonly metadata. Offline import works without login. No cloning, push or restore.

[Desktop documentation](studio/README.md) · [Android documentation](android/README.md) · [Release instructions](RELEASES.md)

Fedora archives are unpacked and launched using `./launch` (no installation or sudo). Android APKs require Android 14+ and ARM64.

The app does not automatically share repository data. Keep snapshots and credentials private. The builds are previews; real user-authorized Android login and physical-device end-to-end QA remain outstanding.
