#!/usr/bin/env bash
# Assert that upstream's toolchain pins still match what the release workflow installs.
#
# Upstream pins Node (`.nvmrc`, `package.json` engines) and a pnpm build (`pm/lock.json`
# packages.pnpm.version, enforced by scripts/build/node-deps.mjs and the root preinstall guard).
# If upstream moves a pin, this fails with an actionable message instead of letting a release
# build die 15 minutes later inside `pnpm install`.
#
#   scripts/check-upstream-pins.sh --upstream C:/Users/ignam/.hermes/hermes-agent \
#     --node-version 26 --pnpm-version 12.15.0
#   ... --installed            # also compare the node/pnpm actually on PATH (what CI does)
set -euo pipefail

die() { printf 'check-upstream-pins: %s\n' "$*" >&2; exit 1; }

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
upstream="$repo_root/upstream"
expected_node="26"
expected_pnpm="12.15.0"
check_installed=false

while [ $# -gt 0 ]; do
  case "$1" in
    --upstream) upstream="${2:?--upstream needs a directory}"; shift 2 ;;
    --node-version) expected_node="${2:?--node-version needs a value}"; shift 2 ;;
    --pnpm-version) expected_pnpm="${2:?--pnpm-version needs a value}"; shift 2 ;;
    --installed) check_installed=true; shift ;;
    -h|--help) sed -n '2,12p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $1 (try --help)" ;;
  esac
done

[ -d "$upstream" ] || die "no upstream checkout at $upstream; check it out first (CI: actions/checkout with repository/path)"

PY="$(command -v python3 || command -v python || true)"
[ -n "$PY" ] || die "python3 (or python) is required"
native_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -w -- "$1"; else printf '%s' "$1"; fi
}

read -r pinned_pnpm nvmrc_node engines_node < <(
  "$PY" - "$(native_path "$upstream")" <<'PY'
import json, sys
from pathlib import Path

root = Path(sys.argv[1])
lock = json.loads((root / "pm/lock.json").read_text(encoding="utf-8"))
pnpm = lock.get("packages", {}).get("pnpm", {}).get("version") or ""
nvmrc = (root / ".nvmrc").read_text(encoding="utf-8").strip()
engines = (json.loads((root / "package.json").read_text(encoding="utf-8")).get("engines") or {}).get("node") or ""
print(pnpm, nvmrc, engines.replace(" ", "_"))
PY
)

problems=0
report() { printf 'check-upstream-pins: %s\n' "$*"; }

if [ "$pinned_pnpm" != "$expected_pnpm" ]; then
  report "pm/lock.json pins pnpm $pinned_pnpm but the workflow installs $expected_pnpm"
  problems=$((problems + 1))
fi
if [ "${nvmrc_node%%.*}" != "$expected_node" ]; then
  report ".nvmrc asks for Node $nvmrc_node but the workflow installs Node $expected_node"
  problems=$((problems + 1))
fi
case "${engines_node//_/ }" in
  *">=$expected_node"*|*">=$expected_node."*) ;;
  *) report "package.json engines.node is '${engines_node//_/ }' and does not admit Node $expected_node" ; problems=$((problems + 1)) ;;
esac

if [ "$check_installed" = true ]; then
  command -v node >/dev/null 2>&1 || die "node is not on PATH"
  command -v pnpm >/dev/null 2>&1 || die "pnpm is not on PATH"
  installed_node="$(node --version | sed 's/^v//')"
  installed_pnpm="$(pnpm --version)"
  if [ "${installed_node%%.*}" != "$expected_node" ]; then
    report "node on PATH is $installed_node, the workflow pin is $expected_node"
    problems=$((problems + 1))
  fi
  if [ "$installed_pnpm" != "$expected_pnpm" ]; then
    report "pnpm on PATH is $installed_pnpm, pm/lock.json pins $expected_pnpm"
    problems=$((problems + 1))
  fi
  report "installed node $installed_node, pnpm $installed_pnpm"
fi

if [ "$problems" -ne 0 ]; then
  cat >&2 <<'EOF'
check-upstream-pins: the toolchain pins do not line up.
  Either upstream moved a pin — update NODE_VERSION / PNPM_VERSION in .github/workflows/release.yml
  (and docs/release.md) — or this machine's node/pnpm are not the pinned ones (local dev often runs
  older ones; CI installs the pins). Do not let the build discover this 15 minutes into pnpm install.
EOF
  exit 1
fi

report "upstream pins match: node $expected_node, pnpm $expected_pnpm"
