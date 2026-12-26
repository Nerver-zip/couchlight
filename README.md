<div align="center">

<img src="docs/images/icon.svg" width="96" alt="">

# Couchlight

**Your movies, from your phone or Dropbox, on your LG TV.**<br>
No TV app, no cable, no waiting for a download.

[![Checks](https://github.com/Nerver-zip/couchlight/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Nerver-zip/couchlight/actions/workflows/ci.yml)

[Download](https://github.com/Nerver-zip/couchlight/releases/latest) · [How to use it](#how-to-use-it) · [Dropbox](docs/DROPBOX.md) · [Google Drive](#google-drive) · [Development](docs/DEVELOPMENT.md)

<table>
<tr>
<td align="center" width="33%">
<picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/choose-dark.png"><img src="docs/images/choose-light.png" width="250" alt="First screen. It asks where your movies are and offers Google Drive, a folder on the phone and single videos."></picture>
</td>
<td align="center" width="33%">
<picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/share-dark.png"><img src="docs/images/share-light.png" width="250" alt="Sharing. The app says to open the source list on the TV and choose Couchlight."></picture>
</td>
<td align="center" width="33%">
<picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/watch-dark.png"><img src="docs/images/watch-light.png" width="250" alt="Playing. The app shows the name of the movie on the TV and a button to stop sharing."></picture>
</td>
</tr>
<tr>
<td align="center"><b>Choose</b><br>where your movies are</td>
<td align="center"><b>Share</b><br>with one tap</td>
<td align="center"><b>Watch</b><br>with the TV remote</td>
</tr>
</table>

</div>

Couchlight makes your phone appear in the TV's own media browser. The TV asks for a movie, and the phone
passes it along while it plays.

- **Starts right away.** Movies stream as you watch, including directly from Dropbox (and Google Drive in self-built copies). Nothing is downloaded first.
- **Works like any player.** Pause and jump with the TV remote.
- **Leaves your phone alone.** Playback goes on while it is locked.
- **Several places at once.** Share several folders together, from the phone and Dropbox (plus Google Drive if you build your own copy).
- **Turns itself off** when nobody watches or the phone leaves the Wi-Fi.

## Install

You need a phone with Android 8 or later and an LG TV on the same Wi-Fi.

> [!IMPORTANT]
> The download works out of the box with folders and videos on your phone and **Dropbox**. For movies in
> **Google Drive**, [build your own copy](#google-drive) instead, in five steps.

1. On the phone, download the APK from the [latest release](https://github.com/Nerver-zip/couchlight/releases/latest).
2. Open it. Android asks once whether your browser may install apps.

Each release comes with a SHA-256 checksum. To check who signed it, run
`apksigner verify --print-certs` on the APK. The certificate's SHA-256 is always:

```
070d3d560ae7adfd88559671a2581503f48cdfc1dec86d879de92b96bcb21e9a
```

## How to use it

**On the phone**, choose where your movies are and tap **Share with TV**. The drawn television shows what
is happening: a thin line is off, a test card is shared, and moving bars are a movie playing.

**On the TV**, press the input or source button, or open the **Media Player** or **Photo & Video** app.
Choose **Couchlight** and open a movie.

Tap **Stop sharing** in the app or in its notification when you are done. In the settings you can change
the name the TV shows and how long sharing waits when nobody is watching.

### If something does not work

| What happens | What to try |
| --- | --- |
| The TV does not list Couchlight | Wait 10 seconds and open the list again. Check that both use the same Wi-Fi, and not a guest network. |
| A movie is listed but does not play | The TV plays the file as it is. MP4 with H.264 video and AAC audio is a safe choice. |
| Dropbox sign-in or folder access fails | See [the Dropbox guide](docs/DROPBOX.md#unlink-and-recovery) and check that no VPN is blocking local Wi-Fi binding. |
| Google Drive is missing | The download has none. [Build your own copy](#google-drive). |
| Google Drive does not accept the app | See [the guide](docs/GOOGLE_DRIVE.md#if-it-does-not-work). |

## Google Drive

Google has to review an app before strangers may open their Drive with it. Until then, everybody registers
their own copy, so **the download has no Google Drive**. To get it, build the app yourself once. It is free
and takes five steps:

1. Get the code.
2. Run `./gradlew -q driveSetup`, which prints two values.
3. Paste them into Google's page for personal apps.
4. Press **Enable** on the Google Drive API page.
5. Connect the phone and run `./gradlew installDebug -Psmooth`.

**[The guide](docs/GOOGLE_DRIVE.md)** has the links and explains each step.

## Privacy

- Movies go straight from the phone to the TV. There is no server in between, no account with Couchlight and
  no tracking.
- In Dropbox and Google Drive, the app asks only for read access so that you can choose an existing
  folder, shares only what you pick on your Wi-Fi and never changes anything. Dropbox refresh tokens
  are encrypted with the Android Keystore and excluded from backups. The TV never receives your
  login or remote URLs.
- While you share, anyone on the same Wi-Fi can open the movies, and that connection is not encrypted. Share
  only on networks you trust. Sharing never starts by itself.

## Status

Tested with one LG TV and a phone with Android 16. Other TVs that can browse media servers (DLNA) may work,
but have not been tried. [The test record](docs/FEASIBILITY.md) lists every check, with its result and what is
still open.

## Development

```sh
scripts/gradle.sh :app:assembleDebug   # build
scripts/check.sh --host-only           # lint, unit tests and the release audit
```

[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) covers the layout of the code, the checks, releases, translations and how to
add another provider such as OneDrive. [docs/DROPBOX.md](docs/DROPBOX.md) covers Dropbox setup and production approval.

## Licence

Couchlight is released under the [MIT licence](LICENSE). The libraries and the typeface have their own, listed
[here](docs/DEVELOPMENT.md#dependencies) and in the app's settings.
