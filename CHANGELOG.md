# Changelog

## 0.2.0

Stream your movies straight from **Dropbox** to your LG TV, built into the official download with no setup required.

- Connect a Dropbox account using OAuth 2.0 with PKCE, choose an existing personal or mounted shared folder, and stream without downloading first.
- Keep Dropbox refresh credentials encrypted in the Android Keystore (excluded from backups) and short-lived access tokens in memory only.
- Share only the folders you pick over your home Wi-Fi, with strict folder isolation, revision-safe caching, rate-limit handling, and instant cleanup on disconnect.
- Keep **Google Drive** available in self-built copies (`googleDrive=true`) and unchanged for existing local folders and single videos.

Requires Android 8 or later. Tested on Android 16 (and Android 8 and 14 emulators) with an LG TV.

## 0.1.0

The first release. Watch the movies on your phone in your LG TV's own media browser, over your home Wi-Fi.

- Choose a folder or single videos, and share several places at once.
- Movies play while they are being sent, with pause and seeking from the TV remote.
- Playback goes on with the phone locked.
- The app and its notification show whether the TV is connected and what is playing.
- Sharing stops by itself when nobody watches, or when the phone leaves the Wi-Fi.
- English and Portuguese, light and dark themes, TalkBack support.

**Google Drive is not part of this download.** Google lets only registered copies in, so build your own in five steps: [Use Google Drive](https://github.com/Nerver-zip/couchlight/blob/main/docs/GOOGLE_DRIVE.md).

Requires Android 8 or later. Tested with one LG TV and an Android 16 phone.
