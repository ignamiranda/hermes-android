# Hermes Android (Unofficial)

A community Android wrapper for people who run their own [Hermes](https://github.com/NousResearch/hermes-agent). Not a Nous Research product.

The Hermes UI is bundled into the APK and served locally by a small Kotlin local-proxy shell, so the UI loads from your device and only data travels to your home gateway. The app works against a stock, unpatched Hermes gateway and stores no credentials — sign-in is your gateway's own flow.

Distribution is APKs from GitHub Releases only. Minimum Android 10.

## Licensing

Upstream Hermes (NousResearch/hermes-agent) is an **MIT project**. This project preserves upstream copyright and license notices in anything it redistributes, does not reuse Nous Research's Google Cloud OAuth client ID, and claims no Nous Research trademark rights — hence "Unofficial".

The bundled webapp is upstream's unmodified `dist-webapp` build. Upstream's MIT licence and a third-party notice ship inside the APK as `assets/LICENSE` and `assets/THIRD_PARTY_NOTICES.md`.

## Building

The bundle is not committed. Point the build at a built upstream `dist-webapp`:

```sh
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export HERMES_WEBAPP_DIST=/path/to/hermes-agent/apps/desktop/dist-webapp
./gradlew :app:assembleDebug      # or place the bundle at ./webapp-dist/ and drop the export
./gradlew test                    # JVM tests, including the fake-gateway seam
./gradlew :app:connectedDebugAndroidTest   # needs a device or emulator
```

## Docs

- [GLOSSARY.md](GLOSSARY.md) — the project's words, defined.
- [docs/release.md](docs/release.md) — the release pipeline, versioning rule and signing secrets.
- `docs/adr/` — architecture decision records.
