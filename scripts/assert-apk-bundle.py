#!/usr/bin/env python3
"""Assert that a built APK really carries the upstream webapp bundle and its notices.

The release pipeline's last gate: a build that produced an empty or stubbed assets tree must
never reach a GitHub Release just because Gradle exited 0. Pure stdlib (zipfile), so it runs on
any runner and on a developer machine with no Android tooling on PATH.

Checks:
  assets/webapp/index.html            present, non-trivial, every referenced ./assets/* file present
  assets/webapp/hermes-build.json     product == "webapp", schema == 1, two sha256 receipts
  assets/webapp/renderer-manifest.json real Vite manifest (a dictionary, not a stub)
  assets/webapp/manifest.webmanifest  present and JSON
  assets/webapp/assets/*              at least --min-webapp-assets files (a real build emits ~900)
  assets/LICENSE                      upstream's MIT text, "Copyright (c) ... Nous Research"
  assets/THIRD_PARTY_NOTICES.md       present and naming the upstream project
  assets/release-info.json            versionName / versionCode match the expected release, when given

Usage:
    python3 scripts/assert-apk-bundle.py --apk app-release.apk \
        --expect-version-name 1.0.0.137 --expect-version-code 100000137 \
        --expect-upstream-tag v1.0.0
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import zipfile
from pathlib import Path

WEBAPP = "assets/webapp/"
HEX64 = re.compile(r"^[0-9a-f]{64}$")
ASSET_REF = re.compile(r"(?:\./)?(assets/[A-Za-z0-9._\-/]+)")


class Failure(Exception):
    pass


def check(condition: bool, message: str) -> None:
    if not condition:
        raise Failure(message)
    print(f"ok    {message}")


def read_text(archive: zipfile.ZipFile, name: str) -> str:
    try:
        raw = archive.read(name)
    except KeyError:
        raise Failure(f"{name} is missing from the APK") from None
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise Failure(f"{name} is not UTF-8 text: {exc}") from None


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Assert an APK carries the upstream webapp bundle")
    parser.add_argument("--apk", required=True, help="path to the built APK")
    parser.add_argument("--expect-version-name", default=None)
    parser.add_argument("--expect-version-code", type=int, default=None)
    parser.add_argument("--expect-upstream-tag", default=None)
    parser.add_argument("--expect-source-hash", default=None, help="sha256 of the built checkout (receipt inputs.sourceHash)")
    parser.add_argument("--min-webapp-assets", type=int, default=100, help="minimum files under assets/webapp/assets/")
    parser.add_argument("--min-apk-mb", type=float, default=5.0, help="minimum APK size; a 48 MB bundle cannot fit in less")
    args = parser.parse_args(argv)

    apk = Path(args.apk)
    if not apk.is_file():
        print(f"assert-apk: no APK at {apk}", file=sys.stderr)
        return 1
    size_mb = apk.stat().st_size / (1024 * 1024)
    try:
        check(size_mb >= args.min_apk_mb, f"APK is {size_mb:.1f} MiB (>= {args.min_apk_mb} MiB)")
        with zipfile.ZipFile(apk) as archive:
            names = set(archive.namelist())
            check("AndroidManifest.xml" in names, "AndroidManifest.xml is present")
            check("classes.dex" in names, "classes.dex is present")

            index = read_text(archive, WEBAPP + "index.html")
            check(len(index) > 1_000, f"assets/webapp/index.html is {len(index)} bytes")
            check("<!doctype html" in index.lower(), "index.html is an HTML document")

            receipt = json.loads(read_text(archive, WEBAPP + "hermes-build.json"))
            check(receipt.get("product") == "webapp", f"hermes-build.json product is {receipt.get('product')!r}")
            check(receipt.get("schema") == 1, f"hermes-build.json schema is {receipt.get('schema')!r}")
            output_hash = str(receipt.get("outputHash", ""))
            source_hash = str(receipt.get("inputs", {}).get("sourceHash", ""))
            check(bool(HEX64.match(output_hash)), f"hermes-build.json outputHash is a sha256 ({output_hash[:12]}…)")
            check(bool(HEX64.match(source_hash)), f"hermes-build.json inputs.sourceHash is a sha256 ({source_hash[:12]}…)")
            if args.expect_source_hash:
                check(
                    source_hash == args.expect_source_hash,
                    f"receipt sourceHash matches the built checkout ({source_hash[:12]}…)",
                )

            manifest = json.loads(read_text(archive, WEBAPP + "renderer-manifest.json"))
            check(isinstance(manifest, dict) and len(manifest) > 50, f"renderer-manifest.json lists {len(manifest)} chunks")
            web_manifest = json.loads(read_text(archive, WEBAPP + "manifest.webmanifest"))
            check(web_manifest.get("name") == "Hermes", f"manifest.webmanifest names {web_manifest.get('name')!r}")

            referenced = {ref for ref in ASSET_REF.findall(index)}
            missing = sorted(ref for ref in referenced if WEBAPP + ref not in names)
            check(
                bool(referenced) and not missing,
                f"all {len(referenced)} assets referenced by index.html are in the APK"
                + (f" (missing: {missing[:5]})" if missing else ""),
            )

            webapp_assets = [name for name in names if name.startswith(WEBAPP + "assets/")]
            check(
                len(webapp_assets) >= args.min_webapp_assets,
                f"assets/webapp/assets/ holds {len(webapp_assets)} files (>= {args.min_webapp_assets})",
            )

            license_text = read_text(archive, "assets/LICENSE")
            check("MIT License" in license_text, "assets/LICENSE carries the MIT text")
            check("Nous Research" in license_text, "assets/LICENSE carries upstream's copyright line")

            notices = read_text(archive, "assets/THIRD_PARTY_NOTICES.md")
            check("NousResearch/hermes-agent" in notices, "assets/THIRD_PARTY_NOTICES.md names the upstream project")
            check("Unofficial" in notices, "assets/THIRD_PARTY_NOTICES.md keeps the Unofficial disclaimer")

            info = None
            if "assets/release-info.json" in names:
                info = json.loads(read_text(archive, "assets/release-info.json"))
                print(f"ok    assets/release-info.json records {info.get('versionName')!r} / {info.get('versionCode')!r}")
            if args.expect_version_name or args.expect_version_code is not None or args.expect_upstream_tag:
                if info is None:
                    raise Failure("assets/release-info.json is missing; scripts/stage-webapp.sh writes it")
                if args.expect_version_name:
                    check(
                        info.get("versionName") == args.expect_version_name,
                        f"release-info.json versionName is {info.get('versionName')!r}",
                    )
                if args.expect_version_code is not None:
                    check(
                        info.get("versionCode") == args.expect_version_code,
                        f"release-info.json versionCode is {info.get('versionCode')!r}",
                    )
                if args.expect_upstream_tag:
                    check(
                        info.get("upstreamTag") == args.expect_upstream_tag,
                        f"release-info.json upstreamTag is {info.get('upstreamTag')!r}",
                    )
    except Failure as exc:
        print(f"FAIL  {exc}", file=sys.stderr)
        return 1
    except (zipfile.BadZipFile, json.JSONDecodeError) as exc:
        print(f"FAIL  unreadable APK content: {exc}", file=sys.stderr)
        return 1

    print(f"assert-apk: bundle present and complete in {apk.name}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
