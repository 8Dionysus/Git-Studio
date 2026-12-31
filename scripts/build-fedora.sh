#!/usr/bin/env bash
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root/studio"
# Keep compiler diagnostics useful without embedding the maintainer's personal paths.
sep=$'\x1f'
export CARGO_ENCODED_RUSTFLAGS="--remap-path-prefix=$root=/src/git-studio${sep}--remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/build/cargo${sep}--remap-path-prefix=$HOME=/build/home"
version="$(awk -F'"' '/^version *=/ {print $2;exit}' Cargo.toml)"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
flags=(--locked); [[ "${CARGO_OFFLINE:-0}" != 1 ]] || flags+=(--offline)
cargo test "${flags[@]}"
cargo build --release "${flags[@]}"
target="${CARGO_TARGET_DIR:-$PWD/target}/release/git-studio"
target="$(realpath "$target")"; [[ -x "$target" ]]
python3 tests/backup_smoke.py "$target"
python3 tests/portable_smoke.py "$target"
stage="$(mktemp -d)"; trap 'rm -rf -- "$stage"' EXIT
mkdir -p "$root/release-assets" "$stage/fixtures"
install -m755 "$target" "$stage/git-studio"
install -m755 git-studio-gtk "$stage/git-studio-gtk"
install -m755 launch-standalone "$stage/launch"
install -m644 README.md "$stage/README.md"
install -m644 fixtures/git-studio-portable-v1.json "$stage/fixtures/"
out="$root/release-assets/Git-Studio-$version-fedora-x86_64.tar.gz"
# Neutral ownership/timestamps; archive is the standalone application only.
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -C "$stage" -cf - . | gzip -n > "$out.tmp"
mv "$out.tmp" "$out"
"$root/scripts/verify-fedora.sh" "$out"
(cd "$root/release-assets"; sha256sum "$(basename "$out")" >"$(basename "$out").SHA256SUMS")
