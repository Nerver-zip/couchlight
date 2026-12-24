# Couchlight

An Android app that shows movies from a folder on the phone, or from an online drive, in an LG TV's
own media browser over the home Wi-Fi. No TV app, no external server, no transcoding, no root.

Choose a place once, tap **Share with TV**, and pick the movie with the TV remote. Movies stream as
they are watched and are not stored on the way.

**Current state:** movies from the phone and from Google Drive play on a real LG TV, also with the phone
locked. Google Drive needs a one-time registration by the developer (see [Google Drive](#google-drive)).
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

On the phone, open **Couchlight** and then:

1. Choose where the movies are: a folder on the phone, single videos, or Google Drive once it is
   [registered](#google-drive). More places can be added later, also while sharing. With several
   places, the TV shows one folder for each.
2. Tap **Share with TV**. The drawn television tells what happens: a thin line is off, a full test
   card is shared, moving bars are a movie playing. A notification shows the same and can stop it.

Sharing ends when you tap Stop, when the Wi-Fi changes, when no place is left to read, and after an
hour in which nobody watched. That time can be changed or turned off in the settings, next to the
name the TV shows. Sharing never starts by itself. Anyone on the same Wi-Fi can open what is shared,
and the connection is not encrypted.

To judge how the app feels, build it with `-Psmooth`. Android interprets debuggable apps, which makes
animations stutter. Device tests and `scripts/probe.py` need the normal debug build.

### Languages

English is the default and Portuguese is included. Android picks the language from the phone's
language settings, and from Android 13 it can be changed for this app alone in its system settings.
To add one, translate `app/src/main/res/values/strings.xml` into `values-<language>/strings.xml`.
`TranslationsTest` fails when a translation is incomplete or its placeholders differ.

## On the LG TV

Phone and TV must be on the same Wi-Fi or router, without guest or AP isolation.

1. Press the input or source button, or open the **Media Player** / **Photo & Video** app.
2. Choose **Couchlight**, or the name you gave it in the settings.
3. Open the movie. Pause, then skip forwards and backwards with the remote.

If the server is missing, wait 10 s and reopen the list, then check that both devices use the same
network. If it appears but the movie does not play, try an MP4 with H.264 video and AAC audio: the
app does not convert formats.

### Acceptance pass

Start sharing, turn the phone's screen off, then on the TV: open the server, play the movie, pause
for 30 s, resume, jump to about 80 %, return to 20 %, and let it play for 10 minutes. Then tap Stop
and check that the server disappears from the list.

## Google Drive

Drive's entry in Android's file picker downloads each whole movie before the first byte can be read, so
the app refuses it and uses Drive's official API instead. That needs a Google Cloud project that
belongs to the developer. App users never see it.

**Only for yourself.** Google's
[Personal mode](https://support.google.com/cloud/answer/15544987) has no verification, no warning
screen and no weekly expiry, but only the Google account that creates it can log in. So create it with
the account that holds the movies. It cannot be changed to another type later. Google does not say
whether it accepts the Drive permission this app needs, which is a restricted one. If it is refused,
use the second way.

1. Open the [Personal mode page](https://console.cloud.google.com/auth/overview/personal), create a
   project and choose **Android** as the application type.
2. Enter the package `dev.cloudtv.bridge` and the SHA-1 of the certificate that signs your build:

   ```sh
   scripts/gradle.sh :app:signingReport
   ```

3. In the same project, enable the
   [Google Drive API](https://console.cloud.google.com/apis/library/drive.googleapis.com).
4. Keep `googleDrive=true` in `gradle.properties`, install the build signed with that certificate and
   choose **Google Drive**. No client id or secret goes into the code: Google matches the package
   name and the certificate.

**For a few other people too.** In another project, configure **Google Auth Platform** as External,
leave it in Testing, add each address under **Audience > Test users**, add the `drive.readonly` scope
under **Data Access**, and create the Android client under **Clients**. Up to 100 listed users can log
in. Each sees a warning and has to agree again every seven days.

A pair of package name and certificate can belong to only one Google project at a time. A build signed
with another certificate, for example from another computer, cannot log in until it is registered too.
Set `googleDrive=false` to leave Google Drive out of such a build.

The app asks for `drive.readonly`. The narrower `drive.file` is documented only for files opened or
shared through a picker, not for videos that already are in a chosen folder. `drive.readonly` is a
restricted scope, so distributing the app publicly requires Google's verification.

## Adding another provider

Dropbox, OneDrive and similar services fit in without changes to the server, the service or the
screens:

1. Implement `CloudApi` in `core`: list a folder, describe a file, and say which request reads its
   content. `CloudHttp` adds tokens, retries, limits and range checks. `SecondProviderTest` contains a
   small example of a service that works differently from Drive.
2. Implement `CloudProvider` in `app`: its login, its account and the places where choosing a folder
   starts.
3. Add it to the list in `Providers`.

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

- `core`: plain JVM code. Sources, ranges, block cache, HTTP, UPnP and the online drive adapters.
- `app`: Android code. Providers, saved places, Wi-Fi binding and the foreground service. The screens
  are in `ui`.
- `app/src/debug`: a deterministic document provider and a request trace without names. Not in release
  builds.

## Dependencies

| Library | Licence | Use |
| --- | --- | --- |
| Kotlin, kotlinx.coroutines, kotlinx.serialization | Apache 2.0 | language, state and JSON |
| Jetpack Compose, Activity, Lifecycle | Apache 2.0 | interface |
| Archivo | SIL Open Font License 1.1 | typeface |
| Google Play services Auth | Android Software Development Kit License | Drive consent only |
| JUnit 4, AndroidX Test | EPL 1.0, Apache 2.0 | tests only |

The UPnP and HTTP parts are written here. Cling is no longer maintained, and its successor jUPnP is a
CDDL Java/OSGi library without documented Android support. This project needs only discovery, two
services and byte ranges.
