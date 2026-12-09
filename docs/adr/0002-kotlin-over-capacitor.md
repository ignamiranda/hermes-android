# ADR 0002: Plain Kotlin over Capacitor

## Decision

Build the shell in plain Kotlin (Ktor for the local server, OkHttp for the gateway leg). No Capacitor.

## Why

The local proxy — including WebSocket proxying — has to be native code either way; Capacitor's built-in local server offers no proxy and no WebSocket support. Capacitor would only add a plugin/bridge layer and an upgrade treadmill on top of the same native work.
