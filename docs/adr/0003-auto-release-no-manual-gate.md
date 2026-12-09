# ADR 0003: Auto-release with no manual gate

## Decision

One pipeline auto-releases with no manual gate. It is fed by a daily poll of upstream's latest stable release, by manual dispatch, and by merges to the shell. A failed build publishes nothing and automatically opens an issue.

## Why

The app's value is staying current with upstream stable without a person watching for releases. The safety comes from the pipeline's checks (build succeeds, bundle present in the APK, APK signed) and from publishing nothing on failure — not from a human approving each release.
