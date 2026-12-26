# Changelog

## Unreleased

- Add Dropbox as a first-class read-only cloud provider for official release APKs using OAuth 2.0 with PKCE S256 and a public app key (no app secret or backend required).
- Keep refresh credentials encrypted with the Android Keystore and excluded from backups; keep short-lived access tokens in memory only.
- Enforce strict folder isolation, revision-bound block caching, bounded retries, rate-limit handling, and immediate cache eviction on disconnect or removal.
- Add conditional `DROPBOX_APP_KEY` build/manifest wiring and release workflow checks while keeping Google Drive excluded from official releases.
- Add `docs/DROPBOX.md` with App Console setup, privacy details, and production review guidance.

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
