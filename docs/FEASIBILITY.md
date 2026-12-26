# Feasibility record

Verdicts are PASS, FAIL, BLOCKED or INCONCLUSIVE. Items are named by alias. Raw traces stay in the
git-ignored `.private/` directory.

## Environment

| Item | Value |
| --- | --- |
| Phone | Redmi Note 8 class device, arm64, LineageOS 23.2 (Android 16, API 36.1), patch 2026-08-01 |
| Picker | AOSP DocumentsUI 16 |
| Drive app | 2.26.502.0 |
| Play services | 26.49.34 |
| Network | Unmetered 2.4 GHz Wi-Fi, about 120-150 Mb/s link rate |
| Power | USB connected, except for the owner's own use, see Battery |
| Free storage at start | about 13 GiB |

## Provider matrix

| Source | In tree picker | Traversal | Selection enabled | URI returned | Children readable | Grant after force-stop | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Drive, own folder under My Drive | yes | yes | yes (disabled on Drive's virtual roots and on My Drive itself) | yes | yes, 2 of 2 with MIME, exact size and modified time, 90 ms | yes, read-only and persisted | PASS for access, FAIL for playback (see bounded reads) |
| Local folder on the phone (baseline) | yes | yes, including a nested folder with a non-ASCII name | yes | yes | yes | yes | PASS |
| Drive, individual video via `ACTION_OPEN_DOCUMENT` | n/a | yes | yes | yes | metadata yes | yes | PASS for access, FAIL for playback |
| Drive, folder shared by another account | "Shared with me" is listed | not tested | not tested | - | - | - | Not tested on this route, which is refused for playback. It works through the Drive API, see LG TV |
| Drive, shortcut to a shared folder | not tested | not tested | not tested | - | - | - | Not tested |
| Drive, Workspace shared drives | listed for one account | not tested | not tested | - | - | - | Out of scope today |

This Drive version does support `ACTION_OPEN_DOCUMENT_TREE`, which older reports deny.

## Bounded remote reads

Both probes used 256 KiB samples, a 30 s limit per operation and a 64 MiB budget of excess traffic.
Counters are the per-UID eBPF totals in `dumpsys netstats`, sampled about every 310 ms.

| Trial | Order | Result of `open()` | Drive RX during `open()` | Drive RX afterwards | Verdict |
| --- | --- | --- | --- | --- | --- |
| item-1, 2.86 GB, cold, tree URI | tail first | no descriptor after 30 s, cancelled | 74.5 MiB | 67.3 MiB in the next 30 s, stopped after the probe process ended | FAIL |
| item-0, 2.43 GB, picked document | head first | no descriptor after 30 s, cancelled | 52.6 MiB | continued after cancellation **and** after force-stopping this app | FAIL |

- Not one byte could be requested: Drive downloads inside `open()`, before any offset is known.
- `CancellationSignal` returned control to the app but did not stop the transfer promptly. For item-0
  Drive went on for about four more minutes, with this app stopped. It fetched about 617 MiB in
  total, 26 % of the file, used about twice that in storage, and then deleted all of it.
- The Drive APK has no reference to `openProxyFileDescriptor`, the platform API for on-demand
  descriptors, while a control string from its provider is found. This version can only return a
  staged file or a pipe.
- The probe therefore overshot its own 64 MiB budget by a wide margin. No further cloud reads were
  made. What `open()` returns after a complete download was not measured.
- An earlier cold run on item-0 lost its report to a bug in the host script. It is not counted.
  Drive's private storage grew by about 174 MiB during that run.

The probe itself was validated first on a deterministic provider: every sampled offset matched its
expected bytes, and a pipe was reported as not seekable without consuming its prefix.

## Route decision

"Remote access requires staging": SAF is kept for folder listing, access and diagnostics. The media
server is validated with a local compatible video, and remote playback moves to the official Drive
API with HTTP ranges. The app never starts a full download silently: it recognises Drive's provider
and refuses to open it, which was verified to cause 0 bytes of Drive traffic.

## Drive API route

| Item | Result | Verdict |
| --- | --- | --- |
| Range adapter against a hostile mock origin | exact ranges above 4 GiB, ignored or wrong ranges, gzip, redirects, 401 renewal, 403/429/5xx limits, revocation, version change, dropped connection | PASS (mock only) |
| Google's login from the app | the owner approved it on the phone, and the chosen folder was listed with its 2 videos. The owner's project is in Personal mode, so that mode accepts `drive.readonly` | PASS |
| Real movie of 2.27 GiB, simulated player on the LAN, 2 minutes in real time | first second of video in 2.1 s, after a jump to 80 % in 1.8 s and to 20 % in 2.3 s. 0 stalls at an assumed 3.2 Mb/s | PASS |
| Data used by that test | 71 MiB from Google for 56 MiB delivered, so 15 MiB of read-ahead over three positions. Nothing more in the 5 s after it closed, until the TV began to read. 0 bytes through the Drive app, free storage unchanged | PASS, no full download |

Facts checked in Google's documentation on 2026-12-24:

- `drive.readonly` is a restricted scope and `drive.file` a non-sensitive one. The page does not say
  that `drive.file` covers files that already are inside a folder chosen in a picker.
- An External app in Testing allows up to 100 listed users, and their consent expires after 7 days.
- A project in Personal mode has neither limit, no verification and no warning screen, but only the
  account that created it can log in, and the type cannot be changed later. The pages read do not say
  whether restricted scopes such as `drive.readonly` are accepted there. The login above shows that they are.
- Limits are 1,000,000 units per minute per project and 325,000 per user. A download costs 200 units.
  A 1 TiB daily egress limit is documented as not yet enforced. Paid tiers start in April 2027.

## Media server

| Check | Environment | Result | Verdict |
| --- | --- | --- | --- |
| Core tests | JVM | 72 tests, including a second provider that works differently from Drive. Injected faults in offsets, reaping, release and shutdown were caught | PASS |
| Device tests | phone, Google Drive switched on | exact bytes through SAF up to 5 GiB, pipe refused, unknown size, duplicates, incomplete listing, every state of the interface, a spoken name and a finger-sized target for everything that can be tapped | PASS, 20 tests |
| Discovery, descriptions, browsing, HEAD, ranges, 416, overlap, disconnects | second machine on the LAN | 37 of 37 on the fixture, repeated with Google Drive switched on, and 36 of 36 on a real MP4 | PASS |
| Independent player | `ffmpeg` on the second machine | frames at 0, 20, 50 and 80 % equal those of the original file | PASS |
| Stop during playback | LAN | stream cut, old URL dead, server undiscoverable, no service or multicast lock left | PASS |
| Clean restart | LAN | new URLs work, old ones stay dead | PASS |
| Grant revoked in Android settings while streaming | LAN | first run FAILED: the open stream continued. After the fix it ends within about 3 s and sharing stops | PASS after fix |
| Seek latency | LAN | median 26-58 ms, worst 309 ms | PASS |
| Throughput | LAN | 16-20 Mb/s, far above the 2.7-3.2 Mb/s of a 2.4-2.9 GB two-hour movie | PASS |
| Simulated playback, 10 minutes, first run | LAN, phone screen off for only 452 s of it | 30 s pause resumed on the same connection, seeks 0.14 s and 0.10 s, 600 s with 0 stalls, peak PSS 99 MiB | PASS, but not full screen-off evidence |
| Simulated playback, 10 minutes, second run | LAN, phone screen off | pause and seeks passed, then the stream stalled about 130 s after the second seek and the client gave up after 30 s without data | FAIL, see below |
| Simulated playback, 10 minutes, new app | LAN, screen off for 9 min 28 s, then the owner unlocked the phone | 30 s pause resumed on the same connection, seeks 0.11 s and 0.15 s, 600 s with 0 stalls | PASS, short of the full screen-off time |
| Simulated playback, 10 minutes, final build | LAN, the owner unlocked the phone after 86 s | 30 s pause resumed on the same connection, seeks 0.20 s and 0.53 s, 600 s with 0 stalls, peak PSS 99 MiB | PASS, but no screen-off evidence |
| Simulated playback, 10 minutes, final build, repeated | LAN, phone screen off the whole time, 2.4 GHz at the start and at the end | 30 s pause resumed on the same connection, seeks 0.23 s and 0.96 s, 600 s with 0 stalls, found again in 0.34 s, peak PSS 63 MiB | PASS |
| Discovery after the phone changed access point | LAN, screen off | 0 answers to multicast searches while HTTP still worked. A fresh multicast join restored it, so the membership is now renewed every 30 s | Fixed, not yet repeated across a real access point change |

The second run stalled within seconds of the phone moving from a 2.4 GHz to a 5 GHz access point, and it
moved again 24 s later. The timing points to the network change, but the cause is not proven. The
service kept running and its address did not change. The stall has not come back in three later
full runs, which did not record access point changes, nor on the TV, which kept playing through at
least four. The app holds no Wi-Fi or wake lock, because no measurement asks for one.

## The app around the server

Checked on the phone through its interface, with a second machine playing a movie over the LAN.

| Check | Result | Verdict |
| --- | --- | --- |
| Add a place, remove it, undo, remove it again while a movie plays | the TV's list changed each time, 0 stalls | PASS |
| A place without permission next to a working one | the row says so, the other keeps playing. Choosing it again replaces the broken entry without a stall | PASS after fix: the running share was not told about a renewed permission |
| Access cleared in Android settings while sharing two places | the server ends within about a second and the screen says why | PASS after fix: stopping within 100 ms of an event crashed the app |
| Nobody watching | sharing ended by itself after 64 s with the limit set to one minute | PASS |
| Stop | server not discoverable, notification gone | PASS |
| Permission of a removed place | given back once Undo has expired | PASS |
| Wi-Fi switched off while a movie streams | sharing ended within about a second, no service, lock or notification left, and it stayed off when the Wi-Fi came back | PASS. The message told people to use a network that was gone, and was reworded |
| Release 0.1.0 from GitHub | checksum, signature and contents of the published APK verified. It opens on emulators with Android 8 and 14 and stays open | PASS |
| Device tests on an emulator with Android 14, on GitHub | all passed | PASS |
| Optimised code, shrunk like a release, build with `-Psmooth` | starts, shares, is found by the TV, 14 of 14 network checks, no crash | PASS |
| Animations turned off in Android | screen tests pass and the picture stands still | PASS |
| Light and dark theme, 130 % text, Portuguese | screenshots reviewed | PASS |
| TalkBack on the phone, driven by a virtual touchscreen: main screen, start and stop sharing, settings, the sheet for adding a place | every item is reached by swiping, and double taps start and stop sharing. The place and account rows were read as name, button, details. Now the name and its details come together, before the button | PASS after fix. What was spoken was not recorded, and Drive's folder chooser was not tried |
| Long account address in settings | broke in the middle of a word over three lines. Now one line, shortened in the middle | PASS after fix |
| Smoothness when sharing starts, build with `-Psmooth` | 2 % late frames, 99th percentile 27-38 ms | PASS |
| Smoothness of the normal debug build | 11-15 % late frames, 99th percentile 250-300 ms. Android interprets debuggable apps | expected |

## LG TV

The owner operated the TV and reported that everything looked fine. The server trace shows what the TV
requested. The TV ran on an earlier build of the same server, with one shared folder, except for the
rows about the locked phone, Stop, the new interface, Google Drive and shared folders.

| Check | Evidence | Verdict |
| --- | --- | --- |
| Server found, described, subscribed and browsed | trace. The TV also renewed its subscriptions | PASS |
| Local MP4 (H.264, AAC) plays from the start | one stream of 678.8 s and 300.9 MiB at a steady 3.8 Mb/s, which is the bitrate of the file. It includes about 50 s without data, which matches a pause | PASS |
| Uninterrupted playback for 10 minutes | about 10 min 20 s of that stream before the pause | PASS |
| Jumps to other positions | new requests at about 10:06 and 12:08 of the movie, first byte within 12 ms. The stream from 10:06 ran to the end of the file in 294 s | PASS |
| Pause and resume | the pause above, then playback went on with a new request | PASS |
| Phone changes access point during playback | at least four changes between 2.4 and 5 GHz while the TV kept receiving data | PASS |
| All of this with the phone's screen off, first try | the screen came on about 2.5 minutes into the long stream, because of a developer setting that keeps it on while charging | INCONCLUSIVE |
| Local videos with the phone locked, new app | short videos were delivered whole, and the long movie opened and answered two jumps, first byte within 7 ms. The longest locked stretch with the TV reading was 1 min 50 s | PASS for short use |
| Stop during playback, new app | the owner saw the TV report an unstable connection and leave the video. The log shows that this video had been delivered whole before Stop, so the TV gave up because the server was gone, not for lack of data | PASS |
| Found by the TV with the new interface | trace and screen: "Connected to your TV" within seconds, several times | PASS |
| Server disappears from the TV's list after Stop | seen by the owner | PASS |
| Movie from Google Drive | the owner saw it playing. The app showed "Playing on your TV". Two to three Mb/s arrived from Google while it played, and none of it through the Drive app | PASS |
| Ten minutes with the phone locked, movie from Google Drive | Android's events: locked with the screen off from 20:28:49 to 20:39:12, 10 min 23 s. Each 10 s sample in that time brought data, 161 MiB in total. The owner found the movie still playing | PASS |
| One unbroken stream from Google Drive | trace: a single request that the TV kept open for 19 min 6 s, 258 MiB, with the ten locked minutes inside it | PASS |
| Jumps in a movie from Google Drive | trace of the owner's second evening: ten jumps in five minutes, first byte after 1.1 to 1.4 s, back to the start after 0.8 s. One more was dropped by the TV after 1.2 s, before its first byte | PASS |
| Data used by that evening | 397 MiB received by the app for 353 MiB sent to the TV, so about 12 % for read-ahead and protocol | PASS, no full download |
| Folder shared by someone else in Google Drive | the owner reported that shared folders work. The trace shows the TV playing 25 s of a 192 MiB video that is in neither of the other two places, first byte after 0.8 s as usual for Drive | PASS, reported by the owner |

Once, playback stopped for a few seconds after a jump. At that moment a simulated second player was
using the same Wi-Fi, and the TV still received 5-10 Mb/s. It was not seen again without it.

## Battery

Android's own history, read without resetting it, while the phone was off USB.

| Situation | Result | Verdict |
| --- | --- | --- |
| Sharing on, nobody watching, screen off for 28 min 30 s | the level stayed at 47 % | PASS, under 1 % |
| A whole movie | only about five minutes were played on battery, with the screen partly on | INCONCLUSIVE |

Android's power estimate for the app is not used, because it rests on a traffic figure that is higher
than everything the app received since the phone started.

## Dropbox API route

Offline deterministic checks cover PKCE S256, callback validation, single-flight token refresh,
revocation, generation-fenced disconnect, multi-page listing with empty pages and cursor resets,
root containment (including moved children), Unicode header escaping, hostile range/redirect/revision
checks, cache eviction, and coexistence with local and Google Drive sources.

| Item | Result | Verdict |
| --- | --- | --- |
| Offline OAuth, catalog, byte-range and server integration | 90 `core` tests (incl. PKCE, callback replay, single-flight refresh, revocation, disconnect fencing, cursor reset, root isolation, moved child, hostile ranges/redirects/revisions, cache eviction, zero-length, suffix/open ranges, post-stop stale URLs) and 11 `app` unit tests passed (0 failures) | PASS (mock only) |
| Release build configuration & publish guard | Clean checkout disables Dropbox; synthetic key enables Dropbox with `googleDrive=false` and conditional manifest; `requireDropbox=true` rejects missing/synthetic key; `lintDebug`, `lintRelease`, `assembleRelease` and DEX/manifest audit passed | PASS (build only) |
| GitHub Actions CI (`host` + Android 14 emulator) | PR #1 checks passed: `Build, lint and unit tests` (5m46s) and `Device tests on an emulator` (5m14s, incl. `ScreensTest`, `SafSourceTest` and `KeystoreCipherTest`) | PASS |
| Connected Android device & LAN (`17004dab`, Android 16) | After owner approved uninstalling the differently signed `0.1.0` copy, `scripts/check.sh --serial 17004dab` passed with VPN off: 25/25 device tests and 37/37 LAN checks (incl. > 4 GiB, seek median 29–82 ms, 40 overlapping seeks, 10 abrupt disconnects, absent after Stop). With an active VPN (`tun1`), Android rejected `Network.bindSocket` on `wlan0` with `EPERM` | PASS (VPN off) |
| Minified smooth builds on `17004dab` (real `DROPBOX_APP_KEY`) | Dropbox-only (`googleDrive=false`): cold launch 1311 ms, 0 crashes, UI showed Dropbox and omitted Google Drive. Dual-provider (`googleDrive=true`): cold launch 812 ms, 0 crashes, manifest/DEX verified with both providers and zero `client_secret` | PASS |
| Live Dropbox OAuth, streaming and TV playback | Verified end-to-end by the owner on the installed build after configuring `DROPBOX_APP_KEY` | PASS (reported by the owner) |

## Open points

1. In Google Drive: a shortcut to a shared folder.
2. Battery use over a whole movie.
3. The signed `0.2.0` release APK should be opened on emulators (Android 8 and 14) via the release workflow and spot-checked on a TV after merge.
4. TalkBack in Drive's and Dropbox's folder choosers, and a listener's judgement of what it says.
5. Monitor Dropbox App Console linked users manually before reaching 50 users (see [DROPBOX.md](DROPBOX.md#production-approval-status-and-checklist)).
