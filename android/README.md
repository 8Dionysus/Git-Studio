# Git Studio Android

Native GitHub App and offline companion for Git Studio on Fedora (0.2). Android 14+, ARM64, Kotlin and
Jetpack Compose. Separate package `work.maister.gitstudio`; no account, internet,
or broad storage permissions.

## Open a snapshot

1. On Fedora, refresh/cache the chosen repository using Git Studio 0.3.
2. Export a portable metadata snapshot (one explicit repository per current Fedora export):
   ```sh
   git-studio export-portable owner/repository snapshot.json
   ```
   Add `--profile` only if you want captured account figures. Private repository
   metadata requires Fedora's explicit `--allow-private`; use `--archive` or
   `--bundle` with a selected existing snapshot to include verified source receipts.
3. Transfer the JSON file yourself, then select it in **Import snapshot** on Android.
   Git Studio never copies credentials or discovers files on its own.

The Android reader validates `git-studio.portable/1`: repositories, source
identity, profile, release tags/assets, refs, backup and metadata receipts,
coverage and dates. Unknown/absent coverage is not shown as an empty complete result.
The current portable exporter produces one chosen repository; Android also accepts
multi-repository arrays and keeps imported snapshots separately in local history.

- Search and sort captured repositories, filter local/GitHub source.
- Overview, releases/assets, refs, and Git bundle/GitHub archive receipt detail.
- Captured profile and aggregate statistics, explicitly separate from full account figures.
- Import a newer snapshot or reopen an older one. Validated immutable cache blobs
  are selected through an atomic history pointer; malformed imports cannot replace
  existing data. A damaged active blob can fall back to a previous valid snapshot.
- No background synchronization, clone, push, restore,
  or actual bundle verification on the phone. This is a metadata reader, not a
  Git client. A receipt reports evidence from Fedora, not live device verification.

## Privacy and limits

Only explicit SAF-selected JSON enters the app; URI grants are not retained.
The cache is app-private and excluded from automatic backups/transfer. It is
not an app-level encrypted vault. Import is bounded (16 MiB, 5,000 repositories,
10,000 refs/repo, 2,000 releases and assets per respective list, 100 snapshots).
Strict field validation rejects unknown credential fields and known credential-like
text markers; a SHA-256 of the source is calculated locally, not a signature or
proof of provenance. The cached canonical parsed document excludes hidden duplicate
JSON key values. No raw GitHub access tokens, auth sessions, working trees, issue
bodies, comments, local paths or release bodies are part of the portable schema.
The user may explicitly import private metadata; it remains local to the app.

## Build / QA

Use Android SDK 37.2, Build Tools 37.0.0, JDK 21 and Gradle 9.9.4:

```sh
cd телефон
gradle --offline -Pabi=x86_64 assembleDebug
GIT_STUDIO_SIGNING_PROPERTIES=/path/to/signing.properties gradle --offline -Pabi=arm64-v8a assembleRelease
```

Signing credentials are external to source. Debug-only instrumentation
`work.maister.gitstudio/.SnapshotQaInstrumentation` tests the actual Fedora exporter
fixture, partial coverage, malformed/credential input rejection, history and corrupt
active-cache fallback. `qa/emulator.py` only accepts an explicitly chosen emulator
serial for end-to-end synthetic SAF UI tests.

## GitHub App authorization (0.2)

Build with the public identifiers from an owner-registered GitHub App:
`GIT_STUDIO_GITHUB_CLIENT_ID` and `GIT_STUDIO_GITHUB_APP_SLUG`.
The App must enable Device Flow and expiring user tokens. Use metadata read access
and only required additional read permissions. No OAuth `repo` scope, PAT, client
secret, private key, webhook or write permission is used by Android. A build with
no client ID keeps offline import functional and explicitly shows configuration
required. Login is the GitHub-controlled browser device-code flow; polling runs
only while the screen is resumed, honors intervals and cancels when leaving.

The app fetches the user's profile, their public owned repositories, and the
repositories available through explicitly selected App installations. It rejects
installations returning write permissions. The live cache is separate from
portable imports and stores only selected metadata, not response bodies or Git
objects; data is authenticated-encrypted with a device-only Android Keystore
AES-GCM key. On explicit refresh, expiring user tokens rotate without any client
secret; on rotation failures reauthorization may be required. Local logout
removes the key and encrypted cache; remote authorization can be revoked in
GitHub settings (the user must complete this browser action). No app-level
screen lock or vault-style authentication is asserted. Device compromise and
unlock-state memory remain outside this threat model.

Source documentation: [Device Flow for GitHub Apps](https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/generating-a-user-access-token-for-a-github-app),
[refresh tokens](https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/refreshing-user-access-tokens),
[installation endpoints](https://docs.github.com/en/rest/apps/installations),
[revoking authorization](https://docs.github.com/en/apps/using-github-apps/reviewing-and-revoking-authorization-of-github-apps).

Debug-only `GithubQaInstrumentation` verifies synthetic pending/slow-down,
rotation/expiry, bounded pagination, selected private/public coverage, failure
preservation and Android Keystore ciphertext tamper detection. It never calls
GitHub or uses a real account. Real login requires a registered App and user's
browser authorization.


## 0.3 — Device-code recovery

Copy the one-time code with the explicit Copy button (marked sensitive) and
open github.com in the system browser. Temporary network/poll timeout and
HTTP 5xx failures now retain the current code and retry with backoff respecting
Retry-After; polling remains foreground-only and stops at expiry. Terminal
OAuth denial, expiry, TLS/identity and authorization errors still require a
fresh sign-in. The added synthetic timeout/503/pending test is in debug
instrumentation. A separate JVM test runs the compiled production poll
logic for timeout, 503 Retry-After, bounded backoff, TLS/permission refusal
and expiry, via `scripts/verify-android-source.sh` from the repo root after the
release Kotlin compilation. No real account or phone is accessed by these tests.

Physical acceptance checklist (requires owner): install the update using the
same signer, open GitHub, click Sign in, copy the displayed code and open
official github.com. Choose the intended account (Google SSO if offered by
GitHub), enter the one-time code and approve only the intended App. Return
to Git Studio; confirm the profile and selected installations, refresh,
disconnect network and verify cached catalog, then reconnect and refresh.
Never send passwords or device codes in chat. Offline import remains usable
without signing in.
