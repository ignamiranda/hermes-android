# Releases

APKs ship from GitHub Releases only. `.github/workflows/release.yml` is the single pipeline that
builds and publishes them; ADR 0003 records why it publishes with no manual gate.

## One pipeline, three triggers

| Trigger | What it does |
|---|---|
| `schedule` — daily at 06:17 UTC | Polls `NousResearch/hermes-agent` `releases/latest`. A repository cannot subscribe to another repository's release event, so this poll is how a new Hermes stable is noticed. |
| `workflow_dispatch` | Rebuild on demand. Optional `upstream_tag` input pins a specific stable tag instead of polling. |
| `push` to `main` | A shell merge ships through the same pipeline, with the shell revision bumped. |

All three resolve to the same four jobs:

1. **resolve** — resolve the upstream stable tag (`scripts/resolve-upstream.py`), derive the
   version from repo state (`scripts/version.py`), and decide whether this run builds and whether
   it may publish.
2. **build** — check upstream out at that tag in `upstream/`, install Node/pnpm at upstream's own
   pins, run upstream's own `pnpm run build:webapp`, verify the bundle's freshness receipt, stage
   the bundle into the app (`scripts/stage-webapp.sh`), build a signed release APK, then assert the
   APK really carries the bundle (`scripts/assert-apk-bundle.py`), is signed (`apksigner verify`)
   and carries the release version (`aapt2 dump badging`).
3. **publish** — upload the APK and its `.sha256` to a GitHub Release tagged `v<versionName>`.
4. **report-failure** — runs only when an earlier job failed: publishes nothing and opens one issue
   per failing ref.

### Publication only on `main`

`resolve` sets `publish=false` for any ref other than `refs/heads/main`; the run still builds and
asserts, so the whole pipeline can be exercised on a ticket branch without touching Releases.
A run on `main` whose version is already released exits cleanly at `resolve`, before the expensive
build ("already released: this upstream tag is covered").

### Failures

* Nothing is published unless every assertion above the `publish` job passed — `publish` is a
  separate job that is skipped when `build` fails.
* `report-failure` opens an issue titled `Release pipeline failed on <ref>` (label
  `release-failure`) with the run URL, the tag and version that were being built. It is deduplicated
  per ref: the daily poll retrying the same failing ref comments on that issue instead of opening a
  new one every morning. Close it when a release succeeds.

## Versioning

`versionName = <bundled Hermes version>.<shell revision>` — `1.0.0.137` is "Hermes v1.0.0, shell
commit 137" (GLOSSARY.md). Nothing is edited to cut a release:

| Input | Source | Moves when |
|---|---|---|
| bundled Hermes version | the upstream tag the run bundles (`v1.0.0` → `1.0.0`) | a new upstream stable appears |
| shell revision | `git rev-list --count HEAD` at the release commit | any commit lands on the branch, including a merge from a ticket |

`versionCode` is a pure function of the same two inputs, so it is deterministic and strictly
increasing:

```
versionCode = major * 100_000_000 + minor * 1_000_000 + patch * 10_000 + shell revision
```

Bounds: `major <= 9`, `minor <= 99`, `patch <= 99`, `revision <= 9_999`, which keeps the code below
1_000_000_000 (Android's ceiling is 2_100_000_000) and makes every higher component outrank the sum
of the lower ones, so no bump can collide with an already-shipped code. `scripts/version.py` refuses
a tag or revision outside those bounds rather than wrapping.

Examples (`v1.0.0`, 137 commits): `versionName 1.0.0.137`, `versionCode 100000137`. After a shell
merge (138 commits): `1.0.0.138` / `100000138`. After upstream publishes `v1.0.1`:
`1.0.1.139` / `100010139`.

Why the commit count rather than a date or a hand-bumped number: it is deterministic from repo
state, needs no edit, and moves on every shell change. A date would not change for two releases in
one day; a hash is not ordered.

`app/build.gradle.kts` reads `SHELL_VERSION_NAME` and `SHELL_VERSION_CODE`; `assembleDebug` keeps a
local placeholder (`1.0.0.1`, code 1), while `assembleRelease` refuses to run without them so a
release can never quietly ship the placeholder.

## Signing

One key for this app. The original is backed up by the owner; the repository holds no key material,
and a copy exists only as CI secrets (issue #1, "Signing"). The workflow never echoes them: Gradle
reads the environment itself and decodes `KEYSTORE_BASE64` into `app/build/keystore/` at build time.

Required secrets (`gh secret set <NAME>`):

| Secret | Meaning |
|---|---|
| `KEYSTORE_BASE64` | the `.jks` keystore, base64-encoded (`base64 -w0 hermes-release.jks`) |
| `KEYSTORE_FILE` | alternative to `KEYSTORE_BASE64`: a filesystem path to the keystore (local/self-hosted only; leave unset in CI) |
| `KEYSTORE_PASSWORD` | store password |
| `KEY_ALIAS` | key alias inside the keystore |
| `KEY_PASSWORD` | key password |

`GITHUB_TOKEN` is provided by Actions; no other secret is needed.

Setting them without printing key material:

```sh
base64 -w0 hermes-release.jks > hermes-release.jks.b64
gh secret set KEYSTORE_BASE64 < hermes-release.jks.b64
gh secret set KEYSTORE_PASSWORD    # prompts on stdin
gh secret set KEY_ALIAS             # prompts
gh secret set KEY_PASSWORD          # prompts
rm hermes-release.jks.b64
```

If any of them is missing, `:app:packageRelease` fails with the list of missing names
(`app/build.gradle.kts`) instead of emitting `app-release-unsigned.apk`. A debug build still works
with no secrets at all.

Rotating the key changes the signing certificate identity, so keep the current key backing it up:
Android only installs an update over an app signed by the same key.

## No manual gate

Per ADR 0003 nothing waits for a human approval. The gate is the pipeline's own checks: upstream's
bundle builds from the tag and its receipt is current, the bundle is present and complete inside
the APK, the APK is signed, and the version matches the tag plus the shell revision. A run that
fails any of them publishes nothing and files an issue. Do not add an approval step; fix the check
instead.

## Rebuild on demand

```sh
# rebuild for the latest upstream stable
gh workflow run release.yml --repo ignamiranda/hermes-android

# rebuild for a specific stable tag
gh workflow run release.yml --repo ignamiranda/hermes-android -f upstream_tag=v1.0.0

# dry run on a branch: builds and asserts, publishes nothing
gh workflow run release.yml --repo ignamiranda/hermes-android --ref ticket/10-release-pipeline
```

The same run locally, without GitHub Actions:

```sh
export JAVA_HOME="C:/Program Files/Java/jdk-17"
export ANDROID_HOME="C:/Users/ignam/AppData/Local/Android/Sdk"

eval "$(python scripts/version.py --upstream-tag v1.0.0 --format shell)"   # SHELL_VERSION_* + tag
export HERMES_WEBAPP_DIST="C:/Users/ignam/.hermes/hermes-agent/apps/desktop/dist-webapp"

bash scripts/stage-webapp.sh --bundle "$HERMES_WEBAPP_DIST" \
  --upstream C:/Users/ignam/.hermes/hermes-agent \
  --upstream-tag v1.0.0 --version-name "$SHELL_VERSION_NAME" --version-code "$SHELL_VERSION_CODE"

export KEYSTORE_FILE=... KEYSTORE_PASSWORD=... KEY_ALIAS=... KEY_PASSWORD=...
./gradlew :app:assembleRelease
python scripts/assert-apk-bundle.py --apk app/build/outputs/apk/release/app-release.apk \
  --expect-version-name "$SHELL_VERSION_NAME" --expect-version-code "$SHELL_VERSION_CODE" \
  --expect-upstream-tag v1.0.0
```

A machine with no release key can prove everything except signing by building `:app:assembleDebug`
and asserting that APK; the assertion checks assets, not the certificate.

## Helper scripts

| Script | Role |
|---|---|
| `scripts/resolve-upstream.py` | poll `releases/latest` (or `--tag`), reject prereleases and non-`vMAJOR.MINOR.PATCH` tags |
| `scripts/version.py` | versionName/versionCode from the upstream tag plus the shell commit count |
| `scripts/check-upstream-pins.sh` | fail early if upstream moved its Node/pnpm pins (`pm/lock.json`, `.nvmrc`, `engines`) |
| `scripts/stage-webapp.sh` | copy `dist-webapp` into `app/src/main/assets/webapp`, carry `LICENSE` + OFL texts, validate the receipt, write `assets/release-info.json` |
| `scripts/assert-apk-bundle.py` | the last gate: index.html + its referenced chunks + `hermes-build.json` + `renderer-manifest.json` + notices + version inside the APK |

All of them are stdlib-only and run on a developer machine, so each claim above can be reproduced
without Actions.

One caveat on the receipt check: `freshness.mjs` compares the receipt's builder platform, arch and
Node, so the check is only meaningful in the job that built the bundle (same runner, same Node).
It is deliberately not a separate cache-restoring job.

## What the first real run must prove

This workflow has never executed on Actions — the branch it was written on has no published run to
point at. The first dispatch (or the first push to `main`) is the acceptance run, and it must show:

1. `resolve` logs the resolved tag (`v1.0.0` today) and a version like `1.0.0.<commits>`, with
   `build=true`.
2. `build` installs Node 26 / pnpm 12.15.0, `check-upstream-pins.sh` passes with `--installed`,
   upstream's `pnpm run build:webapp` finishes (a clean build is ≈937 files / ≈50.7 MB — the local
   63 MB bundle carries an extra retained generation), and the receipt prints `true`.
3. `stage-webapp.sh` reports the staged file count and the version it records.
4. `assert-apk-bundle.py` prints every `ok` line, `apksigner verify` shows one signer, and
   `aapt2 dump badging` shows `versionName='<version>'`.
5. `publish` creates `v<version>` with the APK and its `.sha256`, or — on any failure — publishes
   nothing and files exactly one issue for the ref.

Do not treat a green workflow as proven until a run has actually done this; the local verification
described above stops short of the Actions runner (no Node 26, no release key, no release
publication).
