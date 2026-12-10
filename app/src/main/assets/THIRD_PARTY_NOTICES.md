# Third-party notices

Hermes Android (Unofficial) is an independent community project. It is not a Nous Research
product, and no Nous Research trademark rights are claimed.

## Hermes (bundled webapp)

- Project: Hermes — https://github.com/NousResearch/hermes-agent
- Copyright (c) 2025 Nous Research
- License: MIT (full text in `assets/LICENSE`, shipped in this APK)
- What is redistributed: the upstream `dist-webapp` build, unmodified, under `assets/webapp/`.

The bundled bundle is upstream's own build. This app does not patch, fork, or rebuild Hermes
source, and it does not reuse Nous Research's Google Cloud OAuth client ID.

## The bundled webapp's own dependencies

The upstream bundle contains third-party JavaScript libraries built into it by upstream (for
example React). Those components remain under their own licenses and copyright notices, as
declared by the upstream project and its lockfile; this project redistributes the bundle
verbatim and adds no terms of its own to them.

## Android app dependencies

The app's own Kotlin code links the following libraries, under the licenses noted:

- Ktor (JetBrains) — Apache License 2.0
- Kotlin standard library and kotlinx-coroutines (JetBrains) — Apache License 2.0
- AndroidX Test libraries (The Android Open Source Project) — Apache License 2.0

Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0
