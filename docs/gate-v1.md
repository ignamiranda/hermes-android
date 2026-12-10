# v1 release gate — Galaxy S10e, real stock gateway

This gate is **manual and blocking**: v1.0.0.1 does not ship until every box passes on the reference
device. It is deliberately outside CI (issue #12), because it needs a real phone, a real browser and
a real Hermes gateway the tests can only imitate.

Nothing in this document has been executed by an agent: no physical device was attached to the
machine that built this branch. Treat every box as unticked until a person ticks it.

## Before you start

- Phone: Galaxy S10e (Android 10+), USB debugging on, `adb devices` shows it.
- Gateway: a **stock, unpatched** Hermes with a stable release, reachable from the phone's network.
  Note its version (`GET /api/health`).
- An APK signed with this app's key: the `v<version>` APK from GitHub Releases (not a debug build).
  Debug builds are accepted for a dry run, not for the shipping decision.
- A baseline browser on the same phone, same network, pointed at the same gateway.

Record: `app versionName=______`, gateway `version=______`, date `______`.

## 1. Password sign-in (v1 blocker)

1. Fresh install → "Connect to your gateway" → enter the gateway URL → Save and continue.
2. If the gateway is plain HTTP, the unencrypted-traffic warning must appear and the flow must
   continue only after "Continue anyway".
3. Tap Sign in. The **system browser** opens on the gateway's own sign-in page (the app must not
   show its own password field).
4. Sign in with the gateway's password provider. The browser returns to the app via
   `http://127.0.0.1:<port>/callback` and shows "return to the Hermes app".
5. Return to the app: the sign-in panel is gone and your Hermes loads — sessions, history, a live
   chat that streams.

- [ ] Panel disappears and the user's own Hermes is loaded
- [ ] A message sent after sign-in streams a reply (chat path, not just page load)
- [ ] No credential is stored: after force-stop and relaunch, the app asks to sign in again, and
      `adb shell run-as io.github.ignamiranda.hermesandroid cat /data/data/io.github.ignamiranda.hermesandroid/shared_prefs/hermes_gateway.xml`
      shows only `home_gateway_url`

## 2. OAuth / Nous Portal sign-in (v1 blocker)

Repeat from a fresh install against a gateway configured with the Nous Portal provider.

- [ ] The Portal round trip completes in the system browser and lands back in the app signed in
- [ ] A second sign-in after force-stop works (no stale PKCE state, no replayed code)
- [ ] The gateway is stock: no patch, no fork, no extra config beyond its own provider setup
- [ ] No Nous Research Google Cloud OAuth client ID exists anywhere in this app or its releases

## 3. Responsiveness vs the browser baseline (v1 requirement)

The promise is UI load and navigation only — chat speed is the gateway's and is **not** judged here.

Measure 5 cold runs of each, take the median, same gateway, same Wi-Fi, screen already warm:

**App:** force-stop, then `adb shell am start -W -n io.github.ignamiranda.hermesandroid/.gateway.LauncherActivity`
and record `TotalTime` until the shell page is interactive (visually: the composer is there and focus
accepts typing). Record `TotalTime` from `am start -W` as the machine number and the visual time as
the user number.

**Browser baseline:** force-stop the browser, open the gateway's webapp URL, record from tap to the
same interactive state (Chrome's own `chrome://inspect` timeline, or a stopwatch on the same visual
state — use the same method for both).

| Run | App `am start -W` TotalTime | App visual → interactive | Browser visual → interactive |
|---|---|---|---|
| 1–5 | | | |
| median | | | |

- [ ] App median is measurably faster than the browser baseline (state both medians here)
- [ ] Navigating between panes (open a session, open Settings → Machines) is not slower than the browser
- [ ] Chat response time is not claimed as an app win in the release notes

## 4. Spot checks on the device

- [ ] Attaching a file from the system picker works in a chat
- [ ] Downloading a file produced by Hermes saves to the phone and notification appears
- [ ] An outside link opens in the phone browser, not inside the app
- [ ] Back walks the app's history and exits at the root (no double-tap-to-exit)

## 5. Only then

- [ ] Publish v1.0.0.1 — the release pipeline does this automatically on merge to `main`; the gate
      is what makes merging to `main` legitimate, not a manual publish step
- [ ] Record the numbers above in the release notes or the ticket, so "more responsive" is a claim
      with evidence behind it

## Recording the outcome

Post the completed table and the ticked boxes on issue #12 and close it. If any blocker fails, the
issue stays open and `main` does not receive the merge — a failed gate publishes nothing.
