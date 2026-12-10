#!/usr/bin/env bash
# Stage a built upstream dist-webapp into the Android app's assets.
#
# This is the one stager for both a developer machine and CI:
#
#   scripts/stage-webapp.sh \
#     --bundle  C:/Users/ignam/.hermes/hermes-agent/apps/desktop/dist-webapp \
#     --upstream C:/Users/ignam/.hermes/hermes-agent \
#     --upstream-tag v1.0.0 --version-name 1.0.0.137 --version-code 100000137
#
# It copies the bundle unmodified (index.html, assets/, ds-assets/, emojibase/, hermes-frames/,
# the icons, manifest.webmanifest, notification-worker.js, renderer-manifest.json,
# hermes-build.json), carries upstream's MIT LICENSE and the fonts' OFL texts into the APK's
# assets, checks the receipt's shape, and records provenance in assets/release-info.json.
# The staged tree is gitignored: it is a build product, never a commit.
set -euo pipefail

die() { printf 'stage-webapp: %s\n' "$*" >&2; exit 1; }
note() { printf 'stage-webapp: %s\n' "$*"; }

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
bundle=""
upstream=""
dest="$repo_root/app/src/main/assets/webapp"
assets_root="$repo_root/app/src/main/assets"
upstream_tag=""
version_name=""
version_code=""
min_files=100

while [ $# -gt 0 ]; do
  case "$1" in
    --bundle) bundle="${2:?--bundle needs a directory}"; shift 2 ;;
    --upstream) upstream="${2:?--upstream needs a directory}"; shift 2 ;;
    --dest) dest="${2:?--dest needs a directory}"; shift 2 ;;
    --assets-root) assets_root="${2:?--assets-root needs a directory}"; shift 2 ;;
    --upstream-tag) upstream_tag="${2:?--upstream-tag needs a value}"; shift 2 ;;
    --version-name) version_name="${2:?--version-name needs a value}"; shift 2 ;;
    --version-code) version_code="${2:?--version-code needs a value}"; shift 2 ;;
    --min-files) min_files="${2:?--min-files needs a number}"; shift 2 ;;
    -h|--help) sed -n '2,18p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $1 (try --help)" ;;
  esac
done

[ -n "$bundle" ] || die "--bundle <dist-webapp> is required"
[ -d "$bundle" ] || die "bundle directory does not exist: $bundle"
for required in index.html hermes-build.json renderer-manifest.json manifest.webmanifest; do
  [ -f "$bundle/$required" ] || die "$bundle is not an upstream dist-webapp: missing $required"
done

PY="$(command -v python3 || command -v python || true)"
[ -n "$PY" ] || die "python3 (or python) is required to read the bundle receipt"

# Native binaries (python, git) do not translate MSYS paths on Windows; bash builtins and MSYS
# coreutils do. Convert only at those boundaries, and pass through unchanged on Linux CI.
native_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -w -- "$1"; else printf '%s' "$1"; fi
}

# The receipt is the bundle's own freshness proof; a stub or a pruned tree fails here.
"$PY" - "$(native_path "$bundle/hermes-build.json")" <<'PY'
import json, sys
path = sys.argv[1]
with open(path, encoding="utf-8") as handle:
    receipt = json.load(handle)
if receipt.get("product") != "webapp" or receipt.get("schema") != 1:
    sys.exit(f"hermes-build.json is not a webapp receipt (product={receipt.get('product')!r}, schema={receipt.get('schema')!r})")
source_hash = receipt.get("inputs", {}).get("sourceHash", "")
output_hash = receipt.get("outputHash", "")
for name, value in (("inputs.sourceHash", source_hash), ("outputHash", output_hash)):
    if len(value) != 64 or any(c not in "0123456789abcdef" for c in value.lower()):
        sys.exit(f"hermes-build.json {name} is not a sha256 hex digest: {value!r}")
PY

files="$(find "$bundle" -type f | wc -l | tr -d ' ')"
[ "$files" -ge "$min_files" ] || die "bundle at $bundle has only $files files; that is not a real webapp build (expected >= $min_files)"

if [ -n "$upstream" ]; then
  [ -f "$upstream/LICENSE" ] || die "$upstream/LICENSE is missing; upstream's MIT text must travel with the bundle"
  grep -q "Nous Research" "$upstream/LICENSE" || die "$upstream/LICENSE does not look like upstream's MIT text"
fi

# Replace the staged tree wholesale so a stale file from an older bundle can never survive.
rm -rf "$dest"
mkdir -p "$dest"
cp -R "$bundle"/. "$dest"/

staged_files="$(find "$dest" -type f | wc -l | tr -d ' ')"
[ "$staged_files" -eq "$files" ] || die "staged $staged_files files but the bundle has $files"

mkdir -p "$assets_root"

if [ -n "$upstream" ]; then
  cp "$upstream/LICENSE" "$assets_root/LICENSE"
  mkdir -p "$assets_root/licenses"
  for ofl in "$upstream/apps/desktop/src/fonts"/*-OFL.txt; do
    [ -f "$ofl" ] || continue
    cp "$ofl" "$assets_root/licenses/"
  done
fi
[ -f "$assets_root/THIRD_PARTY_NOTICES.md" ] || die "$assets_root/THIRD_PARTY_NOTICES.md is missing from the repo"

git_commit="$(git -C "$(native_path "$repo_root")" rev-parse HEAD 2>/dev/null || echo unknown)"

"$PY" - "$(native_path "$bundle/hermes-build.json")" "$(native_path "$assets_root/release-info.json")" \
  "$upstream_tag" "$version_name" "$version_code" "$staged_files" "$git_commit" <<'PY'
import json, os, sys
receipt_path, out_path, tag, name, code, files, commit = sys.argv[1:8]
with open(receipt_path, encoding="utf-8") as handle:
    receipt = json.load(handle)
info = {
    "upstreamTag": tag or None,
    "versionName": name or None,
    "versionCode": int(code) if code else None,
    "shellCommit": commit,
    "bundle": {
        "files": int(files),
        "sourceHash": receipt["inputs"]["sourceHash"],
        "outputHash": receipt["outputHash"],
        "builtNode": receipt.get("node"),
        "builtPlatform": receipt.get("platform"),
    },
}
with open(out_path, "w", encoding="utf-8") as handle:
    json.dump(info, handle, indent=2)
    handle.write("\n")
PY

# GNU find is on the runner and in git-bash; -printf also keeps filenames with spaces intact,
# which `wc -c`'s batched total lines do not.
bytes_total="$(find "$dest" -type f -printf '%s\n' | awk '{ total += $1 } END { print total + 0 }')"
note "bundle    $bundle"
note "staged    $dest ($staged_files files, $bytes_total bytes)"
note "license   $assets_root/LICENSE + $assets_root/THIRD_PARTY_NOTICES.md"
note "receipt   $(tr -d '\n' < "$bundle/hermes-build.json" | cut -c1-120)..."
if [ -n "$upstream_tag" ]; then
  note "provenance $assets_root/release-info.json (upstream $upstream_tag, version ${version_name:-unset}, code ${version_code:-unset})"
fi
note "ok"
