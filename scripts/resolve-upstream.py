#!/usr/bin/env python3
"""Resolve the upstream stable release tag to bundle.

Upstream is a different repository, so this repo cannot subscribe to its release event; the
pipeline polls `releases/latest` daily instead (ADR 0003). This script is that poll, kept in one
place so the workflow stays readable and the rule is testable offline with --tag.

`releases/latest` already excludes drafts and prereleases; the tag is re-validated here because a
stable tag that is not vMAJOR.MINOR.PATCH cannot produce a versionName.

Usage:
    python3 scripts/resolve-upstream.py                     # prints v1.0.0
    python3 scripts/resolve-upstream.py --format github      # upstream_tag=v1.0.0, for $GITHUB_OUTPUT
    python3 scripts/resolve-upstream.py --tag v1.0.1         # manual override, still validated
    python3 scripts/resolve-upstream.py --format json
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.request

API = "https://api.github.com"
STABLE = re.compile(r"^v(\d+)\.(\d+)\.(\d+)$")


class ResolveError(Exception):
    pass


def validate(tag: str) -> str:
    tag = tag.strip()
    if not STABLE.match(tag):
        raise ResolveError(
            f"{tag!r} is not a stable vMAJOR.MINOR.PATCH tag; the pipeline releases stable only"
        )
    return tag


def fetch_latest(repo: str) -> dict:
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    request = urllib.request.Request(
        f"{API}/repos/{repo}/releases/latest",
        headers={
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "hermes-android-release-pipeline",
            **({"Authorization": f"Bearer {token}"} if token else {}),
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return json.load(response)
    except urllib.error.HTTPError as exc:
        raise ResolveError(f"GitHub API answered {exc.code} for {repo}/releases/latest: {exc.reason}") from None
    except (urllib.error.URLError, TimeoutError) as exc:
        raise ResolveError(f"cannot reach the GitHub API: {exc}") from None


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Resolve upstream's latest stable release tag")
    parser.add_argument("--repo", default=os.environ.get("UPSTREAM_REPO", "NousResearch/hermes-agent"))
    parser.add_argument("--tag", default=None, help="use this tag instead of polling (manual dispatch)")
    parser.add_argument("--format", choices=("tag", "github", "json"), default="tag")
    args = parser.parse_args(argv)

    try:
        if args.tag:
            release = {"tag_name": args.tag, "html_url": f"https://github.com/{args.repo}/releases/tag/{args.tag}"}
        else:
            release = fetch_latest(args.repo)
            if release.get("draft") or release.get("prerelease"):
                raise ResolveError(f"{release.get('tag_name')!r} is a draft or prerelease; stable releases only")
        tag = validate(release["tag_name"])
    except ResolveError as exc:
        print(f"resolve-upstream: {exc}", file=sys.stderr)
        return 3

    if args.format == "tag":
        print(tag)
    elif args.format == "github":
        print(f"upstream_tag={tag}")
        print(f"upstream_url={release.get('html_url', '')}")
    else:
        print(json.dumps({"tag": tag, "url": release.get("html_url", ""), "published_at": release.get("published_at")}, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
