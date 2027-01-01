# Git Studio 0.3.1

Local-first repository studio. GTK4 desktop shell with native controls; Rust
core and SQLite metadata storage. This preview has no remote publication or
repository mutation operation.

## Run

Fedora x86_64: Python 3 with PyGObject and GTK4, system SQLite, git, gh (only
required for GitHub), GNU timeout. Use an already authorized gh session; Studio
never extracts credentials.

```sh
./git-studio-gtk
# or unpack Git-Studio-0.3.0-fedora-x86_64.tar.gz and run ./launch
cargo build --release --offline
cargo test --offline
```

Starts offline. Choose Local, GitHub or Profile, then refresh if wanted.
Local scan accepts GIT_STUDIO_ROOTS (colon-separated roots, depth 4, up to
1000 repositories, skips symlinks and common build directories). Default
roots are existing ~/src, ~/Projects and the current directory. Override with GIT_STUDIO_ROOTS to select only your intended roots.
Repository list is sorted by last update and searchable. GitHub uses only
GET requests; the release view shows tags, body and assets' metadata.
Cache toggle controls persistence of future refreshes; existing cache is
not erased when toggled. The UI keeps cached contents visible while updating.
The system button provides an on-demand Linux memory/disk snapshot via the
common abyss-metrics crate (not a continuous telemetry stream).

## 0.1 baseline storage boundaries

- Cache: optional SQLite metadata documents in private user state
  (XDG_DATA_HOME/git-studio or ~/.local/share/git-studio). Override via
  GIT_STUDIO_STATE. Refresh replaces a document transactionally; a failed
  provider call does not overwrite it.
- Snapshot: explicit metadata-only content-addressed BLAKE3 JSON, separate
  snapshots directory, deduplicated on exact content. No automatic eviction.
- Mirror: not implemented; no Git objects copied or cloned.
- Backup: not implemented; metadata snapshots are **not** restorable GitHub
  backups. Neither private credentials nor repository contents are collected.
- No background networking, no remote mutations, no analytics fabricated.

CLI examples:
```sh
target/release/git-studio refresh local /path/to/repos
target/release/git-studio refresh github --no-cache
target/release/git-studio cached github
target/release/git-studio refresh profile
target/release/git-studio refresh releases owner/repository
target/release/git-studio snapshot github
target/release/git-studio metrics
```

## 0.1 baseline verification on Fedora

- Rust tests: 2 passed; synthetic repo discovery/cached read/snapshot executed.
- Bounded local scan and authenticated read-only metadata refresh.
- GTK4 window construction succeeded without presenting the window; no
  full interactive visual regression run yet.
- 50 warm cached list reads incl. process startup: p50 3.11 ms, p95 3.91 ms
  on the test system. SQLite 28 KiB after profile, repository and release caching.
  Test cache removed; no private GitHub data shipped.
- Core x86_64 binary 1,127,216 bytes; desktop bundle ~433 KiB compressed.

## 0.1 baseline roadmap (historical)

ETag/incremental updates and per-account cache isolation, per-project cache
policies and retention, explicit snapshot history/diff/export, authentic
profile editor/release drafts with reviewed publication, genuine Git mirrors
and independently restorable backup, then agent provenance/MCP and additional
providers. No editing/sync queue or full backup claim in this prototype.

## 0.2.0 — private opt-in Git backup and restore

An independent backup slice for specifically selected local Git repositories.
This is **not a complete GitHub backup**.

From Local select a repository, then "Создать резервную копию Git…". Choose a
parent directory. A private 0700 "Git Studio Backups" store is created outside
any existing repository. The Backups tab opens this store offline, shows dated
snapshots/refs/bytes/dirty counts, checks bundle integrity on demand and
restores into a newly named bare Git repository. Existing destination paths
are always refused. Neither source refs nor its index/worktree are written.
No remote connection, GitHub API mutation, push, fetch or credentials.

CLI:

    git-studio backup-create EXACT_REPO_ROOT PRIVATE_STORE
    git-studio backup-list PRIVATE_STORE
    git-studio backup-verify SNAPSHOT_DIRECTORY
    git-studio backup-restore SNAPSHOT_DIRECTORY NEW_NONEXISTENT_DIRECTORY

Each snapshot is a full independent Git bundle (reachable committed objects
and refs), with a private manifest: exact refs/HEAD/object format/symbolic
refs, repository identity hash, state digest, bundle digest/size, timestamp,
dirty tracked/untracked **counts only**, and optionally cached offline
repository metadata document digest, selected-row digest and existing
metadata snapshot digest. Unchanged committed state reuses an integrity-checked
existing bundle. Dirty counts in an existing receipt retain creation-time
evidence; current counts are returned separately. Changed refs create a
new independent full bundle, not a fragile delta chain. No-change is
incremental dedup, not block-level incremental backup.

Standalone restore creates a bare mirror in a private staging folder, verifies
source bundle hash/ref list and Git bundle prerequisites in a fresh temporary
Git repository, clones only the local bundle, restores symbolic refs/HEAD,
removes local origin config, compares exact state and runs git fsck. Then
publishes to a new path with no-replace atomic rename. Snapshot stage cleans
up on failure; backup/restore source cannot be inside an existing repo.
An integrity hash detects modification, not a cryptographic signature/trust
seal. Offline listing is metadata only and does not imply verification.

Bounds: 1 GiB maximum bundle and per-Git-output-file cap, 10,000 refs, 4 MiB
metadata, 120 s per Git invocation (2 pack threads, 64 MiB Git pack window).
Shallow/promisor/alternate-object repositories refused for offline completeness.
A restore may use additional space; use a private destination with enough disk.

Covered: commit/tree/blob/tag/note history reachable from current refs and HEAD,
including branches, tags, remote-tracking refs, symbolic refs, detached HEAD.
Not covered: uncommitted changes, untracked files, reflog-only/unreachable
objects, Git LFS external objects, submodule repositories, local Git config
and hooks, remote GitHub issues/PR/wiki/releases/assets/traffic/settings,
or remote fetch/clone. Remote backup provider and restore semantics for those
data types remain future work. Do not use this as the sole full GitHub backup.

Synthetic end-to-end verification:
- Exact restore of six refs (branches, annotated tags, notes, remote refs,
  symbolic remote HEAD), attached and detached HEAD, committed file bytes.
- Dirty counts and linked pre-existing metadata snapshot receipt.
- Source Git index hash/ref list/worktree unchanged by backup operations;
  no overwrite/inside-repository destinations; corrupted bundle refused.
- Changed refs produced a separate snapshot; unchanged-state dedup verified.
- 20 no-change CLI runs incl process startup and Git checks: p50 60.56 ms,
  p95 63.74 ms on a small synthetic repository. Not measured on real private
  repositories. No real backup initiated.
- GTK native offline list/detail construction smoke, no live window presented.

Build: cargo test --offline; cargo build --release --offline.
Reproduce: python3 tests/backup_smoke.py target/release/git-studio.

## 0.3.0 — selected GitHub metadata archive + portable Android export

Explicitly select one **owned** GitHub repository (auth via existing gh CLI).
Default refuses private repositories; CLI explicit --allow-private permits
selected private repo only. No all-account archive. Public repo UI offers
"Архивировать состояние GitHub…" and optional local bundle receipt association.
Choose a parent for a separate 0700 "Git Studio GitHub Archives" store.
Offline Archives tab lists captures, coverage and checks integrity.

    git-studio github-archive OWNER/REPO PRIVATE_STORE [--allow-private] [--bundle SNAPSHOT]
    git-studio github-archive-list PRIVATE_STORE
    git-studio github-archive-verify SNAPSHOT
    git-studio github-archive-inspect SNAPSHOT --keys
    git-studio github-archive-inspect SNAPSHOT ENDPOINT_KEY

The inspection command is **local/private** and returns original captured data,
possibly including private issue text; never confuse it with portable export.
No token is extracted, written or provided as an argument. Authenticated GET
only; no remote mutation or release asset downloads.

Captured endpoints: repository metadata, issues including PR issue rows
(all states), issue comments, PR list/all states, review comments, individual
PR detail and reviews for up to 20 selected listed PRs, releases plus tags
and separately paginated release asset metadata for up to 20 releases.
No issue/PR/asset contents are fetched beyond API metadata/comment bodies.
No CI checks/status history, wiki, projects, Actions, secrets, Git LFS,
Git objects or binary assets. These are not complete GitHub restores.

Bounded: five pages/100 items per list endpoint; 120 API requests, 30 seconds
per request; 8 MiB response cap, 64 MiB metadata cap, 2 MiB manifest. Capture
records per-endpoint exact endpoint, pages, completeness, counts and ETags,
start/end Unix timestamp, limits/partial flag. API failure, rate limit,
interruption, malformed/duplicate paginated item or response/archive bound
failure aborts without overwriting an existing capture. Explicit page or
PR/release selection bounds are marked partial, not silently omitted.
Captures are not an atomic GitHub server state (API data can change between
requests). ETags are stored as evidence but conditional requests are future work.

Data is canonicalized by stable item ordering, preserving API values. State
digest excludes observation time and ETags but includes endpoint completeness,
limits and explicitly linked bundle receipt. Unchanged digest reuses verified
private snapshot; changed data produces a new snapshot. Separate metadata and
manifest hashes, fsync and no-replace staged publication; no asset downloads.
Local bundle association requires explicit selection and a matching normalized
`owner/repository` from direct local Git config `remote.origin.url`. Only
canonical github.com HTTPS or SSH (fixed git user) forms are accepted;
credentials, noncanonical URLs, rewrites, includes, multiple URLs and suffixes
such as query/fragment are not used. The raw URL is never saved or printed.
The receipt records state/bundle digest and local origin but **does not prove
remote identity**. No network access is needed to determine the local origin.
Legacy schema-1 bundles remain readable, verifiable and restorable, but cannot
be newly linked by basename. Run backup-create again from the original
checkout with a valid origin; schema-2 uses a new snapshot ID (including the
origin slug), produces a new independently verified bundle, and never changes
the old bundle or manifest. Missing/unsafe origin still permits a local-only
backup; it cannot establish a GitHub link.

### Portable v1 exchange, Fedora → Android

    git-studio export-portable OWNER/REPO NEW_FILE [--profile] [--allow-private] [--archive SNAPSHOT] [--bundle SNAPSHOT]

This is an offline projection from an explicitly selected cached GitHub
repository or a verified archive, plus optional profile aggregates, optional
selected local bundle/refs and archive receipt. No issue/comment/review bodies,
release bodies, raw user/URL/config fields, local paths, credentials or actual
bundle bytes. Public descriptions and selected names/tags may remain; obvious
credential-like strings are omitted. Private descriptions omitted even when
private export is expressly enabled. Export mode 0600, atomic/no overwrite,
max 8 MiB. No automatic upload or transfer. The current CLI exports one
selected repository; array schema allows future multi-repo selection.

Schema git-studio.portable/1:
- exported_at Unix seconds; profile {login, public_repos, followers, following}
  or null; repositories array.
- Repo id "github:" + lowercase slug (stable per slug, not immutable GitHub
  numeric identity), source "github", slug/name/description/branch/updated/
  language/private/stars/archived; repo-level coverage object distinguishes
  available, archived/cached/archived_partial, receipt, partial, unknown.
- releases [{tag,name,published,draft,prerelease,assets:[{name,size,downloads}]}];
  refs [{name,object_id,symbolic_target}]; backup {git_bundle,github_metadata,
  coverage[]}. Backup subdocuments may be null.
- Local origin association is not remote attestation. Old archive receipts
  using a basename remain readable and are explicitly marked legacy/unknown
  relationship in portable exports. A linked receipt without local bundle
  selection shows receipt-only and refs unknown.
- Synthetic fixture: fixtures/git-studio-portable-v1.json. Android consumer
  should accept absent optional fields as unknown and unknown enum values
  conservatively; do not infer empty data from missing coverage.

### Verification

- Five Rust tests: existing cache/snapshot + synthetic pagination (2 pages),
  ETags, canonical unchanged/changed state, full and partial coverage,
  rate-limit/interruption without writes, private default refusal, tampered
  archive refusal, HTTP status parsing.
- One explicitly authorized public-repository GET smoke: 14 GET calls,
  13 supported endpoints complete, 90,826-byte metadata snapshot verified.
  Portable projection 5,976 bytes, six releases, no profile or raw bodies.
  Temporary archive/export deleted. No private real repository accessed.
- Synthetic portable cache projection test: explicit profile, coverage,
  no leaked raw secret extras or local path, no overwrite, private refusal.
- Prior Git bundle regression test passed; GTK native archive controls and
  offline list/details constructed. No live window presented or app installed.


## 0.3.1 — Restorable backup verification and optional CI metadata

- Every new Git bundle is materialized in a disposable bare repository,
  compared with the recorded refs and HEAD, and checked with full `git fsck`
  before publication. The explicit `backup-verify` operation runs the same
  restore proof even for older schema-1 snapshots, not merely BLAKE3/header
  checks. Verification uses extra temporary disk space in the private store.
- The unchanged-state fast path performs only hash and ref-header checks and
  reports this explicitly. It is not a fresh restore proof.
- Backup CLI receipts list included/excluded categories without claiming a
  complete GitHub backup. A uniquely detached commit is covered, even when no
  branch contains that commit. Working changes, external LFS, submodule
  databases, reflog-only objects and remote identity remain excluded.
- Opt in to read-only Actions metadata for the explicitly chosen GitHub repo:

      git-studio github-archive OWNER/REPO PRIVATE_STORE --include-ci

  The GitHub archive UI also offers this separately. Requires existing owner
  authorization with Actions read access. Workflows, workflow runs and job
  metadata (up to 20 listed runs) are captured; logs, artifact binaries,
  secrets and execution are excluded. Existing request/page/size caps apply.
  Missing/truncated coverage is marked partial; a changing total or failed
  endpoint aborts the capture. Default archive does not contact Actions APIs.
  No Actions data beyond the receipt enters the Android portable projection.

Seven Rust tests include a negative control: corrupt the actual bundle pack
and recompute BLAKE3. The former header/prerequisite check still succeeds,
but the full verification and restore both reject it. Synthetic CI fixtures
verify opt-in, endpoint coverage and partial totals. No real private account
or repository is needed for tests.

Official endpoint contracts: [workflows](https://docs.github.com/en/rest/actions/workflows),
[workflow runs](https://docs.github.com/en/rest/actions/workflow-runs),
[workflow jobs](https://docs.github.com/en/rest/actions/workflow-jobs).


Desktop callback smoke (private local Broadway backend, no user session
windows; run after building the Fedora package): start `gtk4-broadwayd`
on a free localhost port/display and set `GDK_BACKEND=broadway`,
`BROADWAY_DISPLAY` to that display. With the archive unpacked, run
`python3 studio/tests/gtk_smoke.py /path/to/git-studio-gtk /path/to/git-studio`.
The synthetic test covers backup listing, actual verify button's CLI
restore/fsck, and dispatch of the opt-in CI button without networking.

## 0.3.3 — Explicit GitHub mirror + metadata backup

    git-studio github-backup OWNER/REPO PRIVATE_BUNDLE_STORE PRIVATE_METADATA_STORE [--allow-private] [--include-ci]

Select a repository owned by the current `gh` identity. The API must confirm
its exact slug, numeric ID, visibility, canonical HTTPS URL and reported size
(no more than 1 GiB). Private captures require explicit opt-in; the existing
gh credential helper is used only for private HTTPS Git, without modifying
global configuration. Public clones need no helper. Only canonical github.com
HTTPS, redirects disabled; no checkout, local/SSH transport, prompts, credential
URL or remote writes.

The private temporary bare mirror is bounded by 120 seconds and per-file
1 GiB RLIMIT, with an aggregate mirror size check during transfer and on
completion (not a filesystem quota). The two heads/tags advertisements have
30-second / 4 MiB limits. Both exact ref maps must agree with the mirror:
name and target ID, annotated tags included. Changed/missing refs refuse
publication. Existing Git bundle limits and isolated restore/fsck still apply.
Stable remote ID+slug and state identify repeated backups; existing snapshots
are not overwritten. Private stores must be separate sibling or unrelated
directories. Metadata is captured through the bounded provider after bundle
verification; if metadata fails, the already verified Git bundle is kept and
its location reported. Earlier local checkout backups remain untouched.

Use the new GitHub GUI button to choose both stores under a parent directory,
with an optional CI/private confirmation. This is not an atomic GitHub server
snapshot or a full server restore. Only advertised accessible committed Git
objects are captured; external Git LFS bodies, working tree/untracked files,
submodule object stores, binary release assets and unsupported metadata remain
excluded. Metadata is a separate bounded observation; incomplete coverage is
reported explicitly. Real selected-repository QA is separate from synthetic
verification.
