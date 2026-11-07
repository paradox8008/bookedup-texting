# BookedUp Texting

(Repo and package keep the earlier working name "texter": `com.paradoxdatasystems.bookeduptexter`,
link scheme `bookeduptexter://`.)

A small, hidden helper app that sends BookedUp's automatic appointment texts (reminders,
confirmations) **from the salon owner's own phone**, as normal texts from their own number.

It is distributed as a signed APK from our website, **not Google Play**: Play's SMS-permission
policy doesn't allow this use, which is why it's separate from the main BookedUp app. The owner
installs it once; after that it is controlled only from inside BookedUp. It has **no app-drawer
icon**.

- Package: `com.paradoxdatasystems.bookeduptexter`
- Kotlin, plain Android SDK + Gradle (no Expo / React Native, no Firebase, no analytics)
- minSdk 26 (Android 8.0), target/compile SDK 37
- Dependencies: AndroidX core, appcompat, lifecycle, WorkManager, Material Components, kotlinx-coroutines

## Safety scan

BookedUp Texting 1.2.2 (`BookedUp-Texting-1.2.2.apk`, SHA-256
`59bee5a8852191fafc49106bba1d7608e408feddc92a29aa963ddacdf9739ad3`) was scanned by VirusTotal on
November 7, 2026: **0 of 63 security vendors flagged it.** Report: https://www.virustotal.com/gui/file/59bee5a8852191fafc49106bba1d7608e408feddc92a29aa963ddacdf9739ad3

To check that your copy is the same file, compare its SHA-256 with the one above.

## Thanks

Special thanks to **capcom6**, the creator of
[SMS Gateway for Android™ (SMSGate)](https://github.com/capcom6/android-sms-gateway)
([sms-gate.app](https://sms-gate.app), Apache-2.0), for building it and making it free and open
source. SMSGate showed how an Android phone can send automatic texts from its owner's own number,
and BookedUp Texting follows that approach. We studied its design; no SMSGate code was copied.
See [CREDITS.md](CREDITS.md).

## License

Copyright 2026 Paradox Data Systems LLC. Licensed under the [Apache License 2.0](LICENSE).

## How it works

There is one screen, reached three ways:

| Opened by | Shows |
|---|---|
| `bookeduptexter://pair?server=…&key=…&business=…` (BookedUp) | **Guided setup**: "Turn on texting for *business*", then only the steps still needed — *Allow texts*, *Allow notifications*, *Keep running* (battery exemption) — one button each. When they're done it connects by itself (the link is the confirmation) and shows "Texting is on. You can go back to BookedUp." with a *Back to BookedUp* button. |
| `bookeduptexter://status` (BookedUp), the notification, or App info → Open while connected | **Status**: business, "Connected · last checked …", texts sent today, last 20 texts (time, last 4 digits, first ~40 characters, ✓ or the error), *Check now*, *Pause sending*, SIM picker (2+ SIMs), *Turn off texting*, update banner, and a "Fix" card if a permission was turned off. |
| App info → Open (or the installer's Open) while **not** connected | **Guided setup with 6-digit code entry**, for owners who set things up from the web dashboard. |

Details:

- *Allow texts* is required. *Notifications* and *Keep running* get a "Skip for now" button after
  one try, so an owner whose phone refuses can't get stuck.
- A pairing link to any server other than `https://app.paradoxdatasystems.com` shows the host name
  and needs one extra tap ("Connect to *host*") before it connects. Non-https links are rejected.
- The links are deliberately **not BROWSABLE**: a web page can't open them, only an app on the phone.
  BookedUp's `Linking.openURL` sends a plain VIEW intent, which works. This matters because the
  pair link connects without a confirm tap.
- *Back to BookedUp*: `finish()`. If this screen is the root of its own task (which is what
  `Linking.openURL` does, since it adds `NEW_TASK` for other apps), it also opens
  `com.paradoxdatasystems.bookedup`, which brings BookedUp's task back to the front.
- *Turn off texting* forgets the key on the phone right away, then (in the background) sends any
  unreported results and calls `POST /api/texter/unpair?key=…`. 200 or 403 both count as done;
  offline is fine.
- A foreground service (quiet notification "BookedUp Texting is on"; tap opens the status screen)
  checks the server every 60 seconds. Each check: report finished texts → fetch the outbox → send each
  text (2 s apart) → wait for Android's "sent" result for every part → report.

### Permissions (complete list)

| Permission | Why | Owner sees |
|---|---|---|
| `SEND_SMS` | Send the texts. The **only** permission from Android's SMS group: no `READ_SMS`, `RECEIVE_SMS`, contacts, phone, storage, location, camera or accounts. | "Allow texts" (Android's dialog says "send and view SMS messages" because it names the whole SMS group) |
| `POST_NOTIFICATIONS` | The "BookedUp Texting is on" notification and problem alerts | "Allow notifications" (Android 13+) |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Lets it ask once to be exempt from battery optimization | "Keep running" |
| `INTERNET`, `ACCESS_NETWORK_STATE` | Talk to BookedUp; notice when the connection comes back | nothing (granted at install) |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | Keep running in the background with its notification | nothing |
| `RECEIVE_BOOT_COMPLETED` | Start again after the phone restarts | nothing |
| `WAKE_LOCK` | Keep the phone awake for the few seconds a check takes | nothing |
| `…bookeduptexter.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | Added by AndroidX; private to this app (signature-level), grants nothing on the phone | nothing |

The dual-SIM picker uses only calls that need no permission (Android 10+; on Android 8–9 the
picker is hidden and the phone's default texting SIM is used).

**Android's warning.** On Android 13+ texting is a "restricted setting" for apps installed from a
browser or file. The first *Allow texts* tap shows "App was denied access… can put your personal
and financial info at risk". The guided screen explains this up front in a "Heads up" card, with the
one-time unlock steps and an *Open settings* button: App info → ⋮ → *Allow restricted settings* →
back → *Allow texts*. On Android 12 and below the card only says what the app does and can't do.
The status screen has a "What this app can and can't do" link with the same points.

### No launcher icon

`MainActivity` has no `MAIN/LAUNCHER` filter, only `MAIN/INFO` (that gives App info and the package
installer an "Open" button without adding a launcher icon). Android 10 added "synthesized" launcher
icons that open App info for apps that hide their icon. Current AOSP only synthesizes one when the app
requests permissions **and** declares a LAUNCHER activity that is enabled by default (meant for apps
that disable their icon at runtime). An app that declares no LAUNCHER activity at all, like this one,
gets none. Some early Android 10 builds synthesized one for any app that requested permissions.
A sideloaded app can't opt out on those (only system apps, device/profile-owner apps, or apps with no
permissions are exempt), apart from the adb-only global setting `show_hidden_icon_apps_enabled=0`.
The app always appears under Settings → Apps with its icon.

### Staying alive

| Mechanism | What it does |
|---|---|
| Foreground service, type `specialUse` | Main loop, 60 s interval. No daily time limit. |
| Inexact allow-while-idle alarm after every check | Wakes the CPU for the next check when the phone dozes (Android stretches this to roughly every 10 min in deep Doze). |
| WorkManager periodic job (15 min) | Restarts the service if it was killed; if Android refuses a background start, does one check itself. |
| `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` | Restarts after a reboot or an update. |
| Network callback | Checks right away when the connection comes back after a failure. |

**Why `specialUse`:** `dataSync` is limited to 6 hours a day on Android 15+ and can't be started
from `BOOT_COMPLETED`; `remoteMessaging` is meant for continuing a conversation across devices.
`specialUse` has no time limit, may start at boot, and its reason is declared in the manifest
(`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`). Google Play would review that reason, but we aren't on Play.

### Not texting twice

The server marks messages "handed to the phone" when it returns them, so:

- Checks are serialized by a mutex, so the outbox is never fetched twice at the same time.
- Each id is written to a **sent-id guard** (kept 2 days) *before* it is handed to Android, and
  any id already in the guard is skipped. This holds even if the app crashes mid-send.
- Results are kept in a **report queue** on disk and retried every check until the server takes them.
- Texts with no "sent" result from Android after 3 minutes are reported as failed
  ("The phone never confirmed this text was sent").

### Privacy and security

- The pairing key is stored in app-private storage, excluded from cloud backup and device
  transfer, and never logged or shown. HTTP error details (which could contain the URL and key)
  are never surfaced.
- Only https servers are accepted; redirects are not followed.
- History keeps only the last 4 digits of the number and the first ~40 characters of the text.
- The pairing link always asks "Connect to *business*?" first, and shows the server's host name
  if it isn't `app.paradoxdatasystems.com`.

## Server contract

Base URL defaults to `https://app.paradoxdatasystems.com`; the app stores whatever `server` the
pairing returns (https only).

| | Request | Response |
|---|---|---|
| Pair by code | `POST {server}/api/texter/pair` `{"code":"123456","device_name":"<Build.MODEL>"}` | `200 {"key","business","server"}` · `400 {"error"}` wrong/expired · `429` too many tries |
| Pair by link | `bookeduptexter://pair?server=<urlenc base>&key=<secret>&business=<urlenc name>` | Guided setup, connects when steps are done (other servers: one extra tap) |
| Status link | `bookeduptexter://status` | Status screen (setup screen if not connected) |
| Unpair | `POST {server}/api/texter/unpair?key=<key>` body `{}` | `200 {"ok":true}` · `403` already gone; both = done |
| Poll | `GET {server}/api/shortcut/outbox?key=<key>&device=android` | `200 {"messages":[{"id":123,"phone":"+1…","body":"…"}],"count":N,"note":"…"}` · `403` key removed → app disconnects · `429` → back off (honors `Retry-After`, else 2/4/8/15 min) |
| Report | `POST {server}/api/shortcut/report?key=<key>` `{"results":[{"id":123,"ok":true},{"id":124,"ok":false,"error":"…"}]}` | `200 {"ok":true}` (any 2xx accepted) · `403` → disconnect |
| Update check | `GET {server}/texter/latest.json` | `{"versionCode":N,"versionName":"x","url":"https://…/BookedUp-Texter.apk","notes":"…"}` |

Details the server side should know:

- `id` may be a JSON number or a numeric string; it is reported back as a number.
- Phone numbers may contain spaces, dashes, dots and parentheses (they're stripped); a leading `+`
  is kept. Entries with a missing/invalid phone or empty body are reported `ok:false` with
  `"Missing phone number or message"`.
- `error` strings are plain English and end with the Android code, e.g.
  `"No cell service (code 4)"`, `"The phone couldn't send this text (code 1)"`.
  Others: `"Not sent — sending was paused on the phone"` (owner paused mid-batch),
  `"The phone never confirmed this text was sent"`, `"Texting isn't allowed — …"`.
- Up to 100 results per report request.
- In the pairing link, encode spaces as `%20` (a literal `+` in `business` is shown as a space).
- `note` (when present) is shown under the status line.
- Reports for a key are dropped when that key is disconnected.

## Building

Requirements: JDK 17+ (built here with 21) and the Android SDK (platform 37, build-tools 37).
Gradle is downloaded by the wrapper.

```sh
echo "sdk.dir=/path/to/android-sdk" > local.properties   # or set ANDROID_HOME
./gradlew testDebugUnitTest lintDebug   # unit tests + lint
./gradlew assembleDebug                 # debug build (package ...bookeduptexter.debug)
./gradlew dist -PreleaseNotes="What changed"   # signed release → dist/
```

`dist` builds the signed, minified release APK, copies it to
`dist/BookedUp-Texter-<versionName>.apk`, and writes `dist/latest.json` (url
`https://app.paradoxdatasystems.com/texter/BookedUp-Texter.apk`). It refuses to run without
the signing key. `dist/` is git-ignored.

### Signing

The release key is kept **outside** this repo, in `../texter-signing/`:

- `release.jks` — PKCS12 keystore, RSA 2048, alias `bookeduptexter`, valid 30 years
- `keystore.properties` — `storeFile`, `storePassword`, `keyAlias`, `keyPassword`

Point the build at another location with `-PtexterSigning=/path/to/keystore.properties` or the
`TEXTER_SIGNING` environment variable. **Back both files up somewhere safe.** If the key is lost,
updates can't be installed over the existing app; every phone would have to uninstall and pair again.

Certificate SHA-256: `ba8e515ef2aef273f7452c0c5fb562eef3d8032e7d5f83f854f2e636e8b5a8e3`

## Releasing an update

1. Bump **both** values in `gradle.properties`:
   ```properties
   texterVersionCode=6      # whole number, always +1
   texterVersionName=1.3.0
   ```
2. `./gradlew testDebugUnitTest lintDebug dist -PreleaseNotes="What changed"`
3. Upload `dist/BookedUp-Texter-<version>.apk` to the server as `/texter/BookedUp-Texter.apk`,
   then upload `dist/latest.json` as `/texter/latest.json` (APK first, so the banner never points
   at a file that isn't there yet).

The app checks `latest.json` when opened and every 6 hours. If `versionCode` is higher, it shows an
"Update available" banner that opens the APK link in the browser.

## Notes for owners and support

- **Finding the app:** there's no app icon. Open it from BookedUp, or from Settings → Apps →
  BookedUp Texting → Open.
- **Installing:** Android asks to allow installs from the browser. Play Protect may warn about
  an app that sends texts and isn't from Play. That's expected; choose *Install anyway*.
- **"Restricted setting" warning:** see *Android's warning* above; the app walks the owner through it.
- **Sent texts** show up in the phone's normal Messages app (Android saves texts sent by other apps).
- **Many texts at once:** Android's built-in limit (about 30 texts in 30 minutes from one app) may
  show an "Allow BookedUp Texting to send a large number of messages?" prompt. Tap *Always allow*.
  Until then those texts fail with "Android paused texting because many texts went out quickly".
- **Dual SIM:** pick the SIM under *Send texts from* (Android 10+; no extra permission).

## Project layout

```
app/src/main/java/com/paradoxdatasystems/bookeduptexter/
  Protocol.kt         server contract: JSON, pairing-link parsing, URL checks (pure, unit tested)
  State.kt            SentIdGuard, ReportQueue, PendingSends, History (pure, unit tested)
  SmsErrors.kt        SmsManager result codes → plain English (pure, unit tested)
  Api.kt              HttpURLConnection client (wire format tested against a local server)
  Store.kt            SharedPreferences persistence
  Sms.kt              SIM list, SmsManager sending, sent-result receiver
  Engine.kt           one check cycle (report → fetch → send → report)
  TexterService.kt    foreground service, alarm + boot receivers
  KeepAliveWorker.kt  15-minute WorkManager fallback
  Notifications.kt    channels and notifications
  MainActivity.kt     the one screen: guided setup / done / status, link routing
```
