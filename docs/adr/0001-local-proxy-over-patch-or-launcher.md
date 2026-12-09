# ADR 0001: Local proxy over patch or launcher

## Decision

Bundle upstream's stable `dist-webapp` into the APK and serve it from a local proxy on 127.0.0.1 that forwards data traffic to the home gateway. No Hermes source patch, and not a launcher that loads the UI over the web.

## Why

The webapp's transport is origin-relative: it builds its REST and WebSocket URLs from its own origin and refuses off-origin API paths, and there is no backend-URL setting. Serving the bundle from the phone's own loopback origin makes the bundled UI work against any stock gateway with no upstream change. A launcher was rejected because loading the UI over the web gives up the APK's main benefit — a locally built-in, responsive UI.
