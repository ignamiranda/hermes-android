#!/usr/bin/env python3
"""Compute the Android version for a release from repo state alone.

Rule (docs/release.md): versionName = <bundled Hermes version>.<shell revision>, e.g. 1.0.0.137,
where the shell revision is the number of commits reachable from HEAD. No file is edited by hand:
a new upstream tag moves the first three components, any shell commit moves the fourth.

versionCode is a pure function of the same two inputs, so it is deterministic and strictly
increasing:  major * 100_000_000 + minor * 1_000_000 + patch * 10_000 + shell_revision.
Bounds (major <= 9, minor <= 99, patch <= 99, revision <= 9_999) keep it below 1_000_000_000,
well inside Android's 2_100_000_000 ceiling, and each higher component outranks the sum of every
lower one, so a bump to any component can never produce a code we already shipped.

Usage:
    python3 scripts/version.py --upstream-tag v1.0.0
    python3 scripts/version.py --upstream-tag v1.0.0 --format github   # key=value, for $GITHUB_OUTPUT
    python3 scripts/version.py --upstream-tag v1.0.0 --format shell    # export lines
    python3 scripts/version.py --upstream-tag v1.0.0 --format json
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

MAJOR_SCALE = 100_000_000
MINOR_SCALE = 1_000_000
PATCH_SCALE = 10_000
REV_MAX = 9_999
STABLE_TAG = re.compile(r"^v?(\d+)\.(\d+)\.(\d+)$")


class VersionError(Exception):
    pass


def parse_upstream_tag(tag: str) -> tuple[int, int, int]:
    match = STABLE_TAG.match(tag.strip())
    if not match:
        raise VersionError(
            f"upstream tag {tag!r} is not a stable vMAJOR.MINOR.PATCH tag; "
            "prereleases and build metadata are not released"
        )
    major, minor, patch = (int(part) for part in match.groups())
    if major > 9 or minor > 99 or patch > 99:
        raise VersionError(
            f"upstream version {major}.{minor}.{patch} is outside the versionCode scheme "
            "(major <= 9, minor <= 99, patch <= 99); widen it in scripts/version.py"
        )
    return major, minor, patch


def shell_revision(repo: Path) -> int:
    try:
        count = subprocess.run(
            ["git", "-C", str(repo), "rev-list", "--count", "HEAD"],
            check=True,
            capture_output=True,
            text=True,
        ).stdout.strip()
    except (OSError, subprocess.CalledProcessError) as exc:
        raise VersionError(
            f"cannot count commits at {repo}: {exc}. Pass --shell-revision, or check out with "
            "fetch-depth: 0 so the history is present"
        ) from exc
    if not count.isdigit():
        raise VersionError(f"git rev-list --count returned {count!r}, expected a number")
    return int(count)


def compute(upstream_tag: str, revision: int) -> dict[str, str | int]:
    major, minor, patch = parse_upstream_tag(upstream_tag)
    if revision < 1:
        raise VersionError(f"shell revision {revision} must be at least 1")
    if revision > REV_MAX:
        raise VersionError(
            f"shell revision {revision} exceeds {REV_MAX}; the versionCode scheme needs widening "
            "in scripts/version.py"
        )
    code = major * MAJOR_SCALE + minor * MINOR_SCALE + patch * PATCH_SCALE + revision
    if not 0 < code < 2_100_000_000:
        raise VersionError(f"computed versionCode {code} is outside Android's valid range")
    return {
        "upstream_tag": upstream_tag if upstream_tag.startswith("v") else f"v{upstream_tag}",
        "upstream_version": f"{major}.{minor}.{patch}",
        "shell_revision": revision,
        "version_name": f"{major}.{minor}.{patch}.{revision}",
        "version_code": code,
    }


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--upstream-tag", required=True, help="stable upstream release tag, e.g. v1.0.0")
    parser.add_argument(
        "--shell-revision",
        type=int,
        default=None,
        help="override the commit count (default: git rev-list --count HEAD)",
    )
    parser.add_argument("--repo", default=str(Path(__file__).resolve().parent.parent), help="repo to count commits in")
    parser.add_argument(
        "--format",
        choices=("json", "github", "shell", "name", "code"),
        default="json",
        help="json (default), github (key=value), shell (export lines), name, code",
    )
    args = parser.parse_args(argv)

    try:
        revision = args.shell_revision if args.shell_revision is not None else shell_revision(Path(args.repo))
        values = compute(args.upstream_tag, revision)
    except VersionError as exc:
        print(f"version.py: {exc}", file=sys.stderr)
        return 1

    if args.format == "json":
        print(json.dumps(values, indent=2))
    elif args.format == "github":
        for key in ("version_name", "version_code", "upstream_tag", "upstream_version", "shell_revision"):
            print(f"{key}={values[key]}")
    elif args.format == "shell":
        print(f"export SHELL_VERSION_NAME={values['version_name']}")
        print(f"export SHELL_VERSION_CODE={values['version_code']}")
        print(f"export HERMES_UPSTREAM_TAG={values['upstream_tag']}")
    elif args.format == "name":
        print(values["version_name"])
    else:
        print(values["version_code"])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
