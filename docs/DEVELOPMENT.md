# Development

## Build

Requires JDK 21 and an Android SDK with `platforms;android-37.1` and `build-tools;36.0.0`. Set
`JAVA_HOME` and `ANDROID_HOME`, or place them in the git-ignored `.toolchain/jdk` and
`.toolchain/sdk`, which `scripts/gradle.sh` picks up.

```sh
scripts/gradle.sh :app:assembleDebug
adb -s SERIAL install -r app/build/outputs/apk/debug/app-debug.apk
```

The Gradle wrapper is pinned by checksum and every dependency has a fixed version. Play Protect may ask
to send the app to Google for a check. Either answer allows the installation.

To judge how the app feels, build it with `-Psmooth`. Android interprets debuggable apps, which makes
animations stutter. Device tests and `scripts/probe.py` need the normal debug build.

## Layout

- `core`: plain JVM code. Sources, ranges, block cache, HTTP, UPnP and the online drive adapters.
- `app`: Android code. Providers, saved places, Wi-Fi binding and the foreground service. The screens
  are in `ui`.
- `app/src/debug`: a deterministic document provider and a request trace without names. Not in release
  builds.

The UPnP and HTTP parts are written here. Cling is no longer maintained, and its successor jUPnP is a
CDDL Java/OSGi library without documented Android support. This project needs only discovery, two
services and byte ranges.

## Checks

```sh
scripts/check.sh --serial SERIAL   # everything, including a LAN pass from this computer
scripts/check.sh --host-only       # build, lint, unit tests and the release audit
```

GitHub runs the second one and the device tests, on an emulator, for every push to `main` and every pull
request. The LAN pass needs a real network, so run it before a release.

Run separately when needed:

| Command | Purpose |
| --- | --- |
| `scripts/lan_check.py --reference "TITLE=FILE"` | checks a running share against a local copy of the video |
| `scripts/play_check.py --duration SECONDS --serial SERIAL` | plays in real time with a pause, seeks and the screen off |
| `scripts/screenshots.py --serial SERIAL` | draws the pictures of the README from made-up movies |
| `scripts/probe.py --serial SERIAL list` | lists the granted folder with aliases |
| `scripts/probe.py --serial SERIAL read tree:0` | measures remote reads against traffic counters |

`probe.py read` on Google Drive makes Drive download hundreds of megabytes, even after the probe
cancels.

### On a real TV

Start sharing, turn the phone's screen off, then on the TV: open the server, play the movie, pause
for 30 s, resume, jump to about 80 %, return to 20 %, and let it play for 10 minutes. Then tap Stop
and check that the server disappears from the list. [FEASIBILITY.md](FEASIBILITY.md) records the results.

## Languages

English is the default and Portuguese is included. Android picks the language from the phone's
language settings, and from Android 13 it can be changed for this app alone in its system settings.
To add one, translate `app/src/main/res/values/strings.xml` into `values-<language>/strings.xml`.
`TranslationsTest` fails when a translation is incomplete or its placeholders differ.

## Adding another provider

OneDrive and similar services fit in without changes to the server, the service or the screens
(Dropbox and Google Drive already use this interface):

1. Implement `CloudApi` in `core`: list a folder, describe a file, and say which request reads its
   content. `CloudHttp` adds tokens, retries, limits, host allow-listing and range checks.
   `SecondProviderTest` contains a small example of a service that works differently from Drive.
2. Implement `CloudProvider` in `app`: its login, its account and the places where choosing a folder
   starts.
3. Add it to the list in `Providers`.

## Dropbox configuration

Set the public PKCE app key in `local.properties` (`DROPBOX_APP_KEY=...`) or pass
`-PDROPBOX_APP_KEY=...`. Never commit or pass a Dropbox app secret. When unset, Dropbox is disabled
and no redirect activity is merged into the manifest. Official releases set the GitHub Actions
repository variable `DROPBOX_APP_KEY` and fail before signing when it is missing or invalid. See
[docs/DROPBOX.md](DROPBOX.md) for App Console settings, privacy details, and production review steps.

## Releases

1. Raise `versionCode` and `versionName` in `app/build.gradle.kts` and add a section with that version to
   `CHANGELOG.md`. It becomes the text of the release, so keep each paragraph on one line.
2. Once the checks on `main` have passed, push a tag with the same version:

   ```sh
   git tag v0.2.0 && git push origin v0.2.0
   ```

The release workflow builds and signs the APK, checks its certificate, opens it on Android 8 and 14 and then
publishes it with its checksum. Releases are built without [Google Drive](GOOGLE_DRIVE.md). To try all of that without publishing, start it by hand on the
Actions page.

The signing key is not in the repository. GitHub holds it in the secrets `RELEASE_KEYSTORE_BASE64` and
`RELEASE_PASSWORD`, which cannot be read back. **Keep a copy of the key somewhere else.** Without it, no
later version can be installed over an earlier one.

## Dependencies

| Library | Licence | Use |
| --- | --- | --- |
| Kotlin, kotlinx.coroutines, kotlinx.serialization | Apache 2.0 | language, state and JSON |
| Jetpack Compose, Activity, Lifecycle, Browser (Custom Tabs) | Apache 2.0 | interface and OAuth browser tabs |
| Archivo | SIL Open Font License 1.1 | typeface |
| Google Play services Auth | Android Software Development Kit License | Drive consent only |
| JUnit 4, AndroidX Test | EPL 1.0, Apache 2.0 | tests only |
