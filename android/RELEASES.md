# Releases

## 0.1 — Offline Android studio
- Native repository list, search, sorting and source filters.
- Profile and captured language/visibility/stars aggregate.
- Releases/assets, refs, Git bundle and GitHub metadata archive receipts.
- Validated portable snapshot import, offline cache and previous snapshot history.
- No internet or account permissions. Android 14+ / ARM64.

## 0.2 — GitHub App authorization

- Official browser Device Flow, no client secret or broad OAuth repo scope.
- Profile and accessible repos, paginated; public ownership plus chosen App installs.
- Encrypted device cache and rotating tokens, offline fallback; local sign-out and GitHub revoke page.
- Requires an owner-registered App client ID and actual user authorization; no clone, push or private access outside the installation.

## 0.3 — Recoverable device-code sign-in

- Keep the current authorization code through transient timeout and server 5xx failures, with bounded retry/backoff and Retry-After support.
- Copy one-time device code explicitly; terminal denial/expiry remains fail-closed.
- Preview: real sign-in and physical device QA remain outstanding.
