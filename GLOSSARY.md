# Glossary

**Home gateway** — The one Hermes gateway the shell is pointed at. Its URL is collected on the shell's own first-launch screen and saved. Every other machine is reached through it, managed in Hermes' own Machines page. The shell saves exactly one.

**Local-proxy shell** — The plain-Kotlin Android app itself: a Ktor server on 127.0.0.1 that serves the bundled webapp from the APK, injects the `__HERMES_*` boot globals into the page it serves, and proxies all other traffic to the home gateway (rewriting Host and Origin), with OkHttp on the gateway leg. It stores the home gateway URL and no credentials.

**Shell revision** — The final component of the app version, counting shell builds for one bundled Hermes version. Version 1.0.0.1 is Hermes v1.0.0, first shell build.

**Bundled webapp** — Upstream's stable `dist-webapp` build, packaged into the APK by CI at release time, unmodified and with no source patch.
