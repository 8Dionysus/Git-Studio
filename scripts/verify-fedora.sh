#!/usr/bin/env bash
set -euo pipefail
umask 077
archive="$(realpath "${1:?archive}")"
stage="$(mktemp -d)"; trap 'rm -rf -- "$stage"' EXIT
python3 - "$archive" <<'PY'
import tarfile,sys
expected={"git-studio","git-studio-gtk","launch","README.md","fixtures/git-studio-portable-v1.json"}
with tarfile.open(sys.argv[1]) as t:
    files=set()
    for m in t:
        p=m.name.removeprefix("./")
        if m.isdir(): assert p in ("",".","fixtures"),p
        else:
            assert m.isfile() and p in expected and m.uid==0 and m.gid==0,p
            files.add(p)
    assert files==expected, files
PY
tar -xzf "$archive" -C "$stage" --no-same-owner
export GIT_STUDIO_STATE="$stage/state"
"$stage/git-studio" metrics >/dev/null
"$stage/git-studio" cached local >/dev/null
python3 -m py_compile "$stage/git-studio-gtk"
# An offline CLI smoke; does not touch any real repository or user's GitHub.
file "$stage/git-studio" | grep -q 'x86-64'
root="$(cd "$(dirname "$0")/.." && pwd)"
build_path_patterns=(-e "$HOME/" -e "$root/")
[[ -z "${CARGO_HOME:-}" || "$CARGO_HOME" == / ]] || build_path_patterns+=(-e "$CARGO_HOME/")
if strings "$stage/git-studio" | grep -F "${build_path_patterns[@]}" >/dev/null; then
    echo 'Private build path detected in executable; refusing release.' >&2; exit 1
fi
printf 'Verified standalone Fedora archive: %s\n' "$(basename "$archive")"
