# Movies on TV (cloud-tv-bridge)

An Android app that shares videos you pick on the phone with an LG TV's own media browser, over the
local Wi-Fi. No TV app, no external server, no transcoding, no root.

**Current state:** the media server works and is verified over a real LAN. Google Drive's document
provider lets the app list a folder but downloads each whole movie before it can be read, so Drive
movies need the Drive API route, which needs a one-time developer registration (see below).
Evidence, measurements and open points are in [docs/FEASIBILITY.md](docs/FEASIBILITY.md).

## Build

Requires JDK 21 and an Android SDK with `platforms;android-37.1` and `build-tools;36.0.0`. Set
`JAVA_HOME` and `ANDROID_HOME`, or place them in the git-ignored `.toolchain/jdk` and
`.toolchain/sdk`, which `scripts/gradle.sh` picks up.

```sh
scripts/gradle.sh :app:assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

The Gradle wrapper is pinned by checksum and every dependency has a fixed version.

## Install and run

```sh
adb devices -l
adb -s SERIAL install -r app/build/outputs/apk/debug/app-debug.apk
```

Play Protect may ask to send the app to Google for a check. Either answer allows the installation.

On the phone, open **Movies on TV** and then:

1. Tap **Choose folder** and pick a folder, then pick one movie. Or tick **Show the whole folder on the
   network** to publish everything under it. **Choose videos** picks single files instead.
2. Tap **Start**. A notification with **Stop** stays visible while sharing is on.

Sharing stops when you tap Stop, when the Wi-Fi changes and when access to the source ends. It never
starts by itself. Anyone on the same Wi-Fi can see what is shared, and HTTP is not encrypted.

### Languages

English is the default and Portuguese is included. Android picks the language from the phone's
language settings, and from Android 13 it can be changed for this app alone in its system settings.
To add one, translate `app/src/main/res/values/strings.xml` into `values-<language>/strings.xml`.
`TranslationsTest` fails when a translation is incomplete or its placeholders differ.

## On the LG TV

Phone and TV must be on the same Wi-Fi or router, without guest or AP isolation.

1. Press the input or source button, or open the **Media Player** / **Photo & Video** app.
2. Choose **Movies on TV (phone model)**.
3. Open the movie. Pause, then skip forwards and backwards with the remote.

If the server is missing, wait 10 s and reopen the list, then check that both devices use the same
network. If it appears but the movie does not play, try an MP4 with H.264 video and AAC audio: the
app does not convert formats.

### Acceptance pass

Start sharing, turn the phone's screen off, then on the TV: open the server, play the movie, pause
for 30 s, resume, jump to about 80 %, return to 20 %, and let it play for 10 minutes. Then tap Stop
and check that the server disappears from the list.

## Google Drive through the official API

This needs a Google Cloud project that belongs to the developer. App users never see it.

1. In the [Google Cloud console](https://console.cloud.google.com/), create or choose a project and
   enable the **Google Drive API**.
2. Under **Google Auth Platform**, configure the app as External and in Testing, and add your own
   address as a test user.
3. Under **Clients**, create a client of type **Android** with package `dev.cloudtv.bridge` and the
   SHA-1 of the certificate that signs your build:

   ```sh
   scripts/gradle.sh :app:signingReport
   ```

4. Install the build signed with that certificate and tap **Connect to Google Drive**. No client id
   or secret goes into the code: Google matches the package name and the certificate.

The app asks for `drive.readonly`. The narrower `drive.file` is documented only for files opened or
shared through a picker, not for videos that already are in a chosen folder. `drive.readonly` is a
restricted scope, so distributing the app publicly requires Google's verification. In Testing, up to
100 listed users can use it and consent expires after seven days.

## Checks

```sh
scripts/check.sh --serial SERIAL   # everything, including a LAN pass from this computer
scripts/check.sh --host-only       # build, lint, unit tests and the release audit
```

Run separately when needed:

| Command | Purpose |
| --- | --- |
| `scripts/lan_check.py --reference "TITLE=FILE"` | checks a running share against a local copy of the video |
| `scripts/play_check.py --duration SECONDS --serial SERIAL` | plays in real time with a pause, seeks and the screen off |
| `scripts/probe.py --serial SERIAL list` | lists the granted folder with aliases |
| `scripts/probe.py --serial SERIAL read tree:0` | measures remote reads against traffic counters |

`probe.py read` on Google Drive makes Drive download hundreds of megabytes, even after the probe
cancels.

## Layout

- `core`: plain JVM code. Sources, ranges, block cache, HTTP, UPnP and the Drive API adapter.
- `app`: Android code. Document access, Wi-Fi binding, foreground service and the screen.
- `app/src/debug`: the probe and a deterministic document provider. Not in release builds.

## Dependencies

| Library | Licence | Use |
| --- | --- | --- |
| Kotlin, kotlinx.serialization | Apache 2.0 | language and JSON |
| Google Play services Auth | Android Software Development Kit License | Drive consent only |
| JUnit 4, AndroidX Test | EPL 1.0, Apache 2.0 | tests only |

The UPnP and HTTP parts are written here. Cling is no longer maintained, and its successor jUPnP is a
CDDL Java/OSGi library without documented Android support. This project needs only discovery, two
services and byte ranges.
