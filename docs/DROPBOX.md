# Use and maintain Dropbox

Couchlight supports Dropbox as a read-only source using OAuth 2.0 authorization code flow with PKCE
(S256) and a public app key. Official GitHub release APKs include Dropbox without requiring an app
secret, a backend server, public links, Google Play services, or full-file downloads.

## Supported folders and boundaries

- **Personal folders** in the connected account, including nested folders and Unicode names.
- **Mounted shared folders** already added to the user's Dropbox namespace (including read-only
  shares when Dropbox permits downloading).
- **Not supported**: unmounted shared folders, shared-link-only URLs, unrelated team spaces,
  non-downloadable files (such as Paper docs), and writing/modifying/uploading files.

Only the folder explicitly selected by the user is exposed over the home Wi-Fi after tapping
**Share with TV**. Couchlight checks folder containment on metadata reads so a file moved outside a
selected folder stops being served on revalidation.

## App Console setup (maintainer)

1. Open the [Dropbox App Console](https://www.dropbox.com/developers/apps) and click **Create app**.
2. Choose **Scoped access**.
3. Choose **Full Dropbox**. **App folder** cannot browse arbitrary existing video folders that the
   user already has in Dropbox.
4. Name the app (for example, `Couchlight`).
5. Under **Permissions**, enable only:
   - `files.metadata.read` — browse folders and read file metadata/revisions.
   - `files.content.read` — stream byte ranges via `/2/files/download`.
   - Do **not** enable `account_info.read` (Couchlight uses the `account_id` returned by
     `/oauth2/token` and displays a neutral Connected status in Settings).
   - Do **not** enable any write, sharing-management, or team admin scopes.
   Click **Submit** to save permissions.
6. Under **Settings**:
   - Note the public **App key** (10–32 lowercase alphanumeric characters).
   - **Never copy, commit, or ship the App secret.** Couchlight uses PKCE as a public client.
   - Under **OAuth 2 > Redirect URIs**, add the exact redirect URI derived from your app key:
     ```
     db-<APP_KEY>://dev.cloudtv.bridge/oauth2redirect
     ```
   - Set **Allow public clients** to **Allow** (required for PKCE without an app secret).
   - Click **Enable additional users** when you are ready for non-owner development testing.
7. Under **Branding**, add an app icon, description, and links to the repository/privacy information
   before submitting for production approval.

## Build configuration

Couchlight reads a single public Gradle input: `DROPBOX_APP_KEY`.

### Local development

Add the public key to the git-ignored `local.properties` file:

```properties
DROPBOX_APP_KEY=your_public_app_key
```

Or pass it on the command line:

```sh
scripts/gradle.sh :app:assembleDebug -PDROPBOX_APP_KEY=your_public_app_key
```

When `DROPBOX_APP_KEY` is omitted, Couchlight builds normally with Dropbox disabled and no `db-`
redirect activity in the merged manifest.

### GitHub Actions releases

1. Open repository **Settings > Secrets and variables > Actions > Variables**.
2. Create a repository **variable** (not a secret) named `DROPBOX_APP_KEY` containing the public app
   key.
3. Verify the release build without publishing by running the **Release** workflow manually via
   **Actions > Release > Run workflow** (`workflow_dispatch`).
4. Official release builds fail before signing if `DROPBOX_APP_KEY` is missing, malformed, or uses
   a synthetic test key (`synthetic*`).

### Unlink and recovery

- **Stop sharing** stops the LAN server while keeping Dropbox authorized.
- **Removing a place** removes only that folder and leaves authorization intact.
- **Disconnect** (in **Settings > Accounts**) immediately invalidates in-flight refreshes and
  streams, clears encrypted local credentials and cached blocks, removes Dropbox places, and makes a
  best-effort call to `https://api.dropboxapi.com/2/auth/token/revoke`. If offline, the app reports
  that local removal succeeded while remote revocation could not be reached. Users can also revoke
  Couchlight directly at [dropbox.com/account/connected_apps](https://www.dropbox.com/account/connected_apps).
- If the Android Keystore key is lost or corrupted, decryption returns `null`, stale credentials are
  cleared, and the user is asked to reconnect cleanly.

## Privacy and security

- **No backend or tracking**: OAuth and media requests go directly from the phone to Dropbox over
  HTTPS (`www.dropbox.com`, `api.dropboxapi.com`, `content.dropboxapi.com`). Redirects are never
  followed and bearer tokens are restricted to fixed Dropbox hosts.
- **Token storage**: Short-lived access tokens stay in memory only. The refresh token is encrypted
  with a non-exportable AES-256-GCM key in the Android Keystore and stored in private preferences
  excluded from Android cloud backup and device-to-device transfers.
- **Data sent to Dropbox**: PKCE authorization parameters, file IDs for metadata/download requests,
  and HTTP `Range` headers. No local file paths, TV identifiers, or analytics are sent.
- **LAN exposure**: While sharing is active, any device on the same Wi-Fi can browse and read files
  inside the selected folders over unencrypted HTTP. The TV never receives Dropbox tokens, remote
  URLs, or provider headers.
- **Cache retention**: Only small in-memory LRU blocks (global 8 MiB budget) are held while sharing;
  blocks are evicted immediately when a source is withdrawn or sharing stops. Nothing is staged to
  storage.

## Production approval status and checklist

Per Dropbox's current developer documentation:

- New apps start in **Development** mode (owner-only until **Enable additional users** is clicked).
- After enabling additional users, development mode allows up to **500** linked users.
- At **50** linked users, a **two-week window** starts to apply **and** receive production status
  approval. New links may freeze before the 500-user ceiling if approval is not completed in time.
- Dropbox generally begins reviewing production requests only once the app reaches 50 linked users.
- Monitor the linked-user count in the App Console manually and submit when eligible.

### Prepared reviewer walkthrough

1. Install the official Couchlight APK on Android 8+ (no Google account or Dropbox app required).
2. Tap **Dropbox** on the home screen. Review the read-only access explanation and tap **Continue**.
3. Sign in to the Dropbox account in the system browser / Custom Tab and approve
   `files.metadata.read` and `files.content.read`.
4. Navigate into a folder containing a compatible MP4 video (H.264/AAC) and tap **Show this folder on
   the TV**.
5. Tap **Share with TV** on a trusted home Wi-Fi network.
6. On a DLNA renderer (such as an LG TV), open **Couchlight**, browse the selected folder, play,
   pause, and seek.
7. Tap **Stop sharing** to close the local server. Optionally open **Settings > Accounts > Disconnect**
   to clear local credentials and revoke the token.

### Permission rationale (for submission)

- **Full Dropbox access (`files.metadata.read`, `files.content.read`)**: Users install Couchlight
  to watch videos already stored in folders they organized in Dropbox. App Folder access cannot see
  existing folders. Only read scopes are requested; Couchlight never creates, edits, moves, shares,
  or deletes files, and exposes only the folder(s) the user selects on the local network.

### Branding and policy checklist

- [ ] App icon uploaded in App Console Branding tab.
- [ ] App name does not imply Dropbox endorsement or misuse Dropbox trademarks.
- [ ] Public repository URL, privacy notes, and support contact link added.
- [ ] Only `files.metadata.read` and `files.content.read` enabled.
- [ ] Exact `db-<APP_KEY>://dev.cloudtv.bridge/oauth2redirect` registered and **Allow public clients** enabled for PKCE.
- [ ] Live OAuth, non-owner development user linking, remote byte-range probe, and LG TV playback verified.

## Remaining live smoke checks (after configuring `DROPBOX_APP_KEY`)

1. **Real OAuth**: Install the release-equivalent build (`googleDrive=false`, real `DROPBOX_APP_KEY`),
   connect an authorized account, cancel once, reconnect, verify folder browsing, rotation, and
   disconnect/re-link.
2. **Non-owner linking**: After clicking **Enable additional users**, verify a second consenting
   Dropbox account can link in development mode.
3. **Cold-cache remote range probe**: On unmetered Wi-Fi with a large compatible MP4, request small
   head, tail, and middle ranges and verify upstream transfer stays bounded to requested blocks
   plus read-ahead (abort immediately on any unexpected 200 full-file response).
4. **LG TV playback**: Browse natively on the LG TV, play, pause 30 s, resume, seek to 80% then 20%,
   play 10 minutes with the phone screen locked, verify Stop removes the server, and leave sharing off.
