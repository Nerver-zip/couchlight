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
| Power | USB connected, so battery drain is not measurable |
| Free storage at start | about 13 GiB |

## Provider matrix

| Source | In tree picker | Traversal | Selection enabled | URI returned | Children readable | Grant after force-stop | Verdict |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Drive, own folder under My Drive | yes | yes | yes (disabled on Drive's virtual roots and on My Drive itself) | yes | yes, 2 of 2 with MIME, exact size and modified time, 90 ms | yes, read-only and persisted | PASS for access, FAIL for playback (see bounded reads) |
| Local folder on the phone (baseline) | yes | yes, including a nested folder with a non-ASCII name | yes | yes | yes | yes | PASS |
| Drive, individual video via `ACTION_OPEN_DOCUMENT` | n/a | yes | yes | yes | metadata yes | yes | PASS for access, FAIL for playback |
| Drive, folder shared by another account | "Shared with me" is listed | not tested | not tested | - | - | - | BLOCKED: no designated fixture |
| Drive, shortcut to a shared folder | not tested | not tested | not tested | - | - | - | BLOCKED: no designated fixture |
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
| Google's authorization UI from the app | the official account chooser opens, and cancelling returns to the app with a message | PASS up to the consent |
| Real file through the API | needs an Android OAuth client registered by the developer | BLOCKED |

Facts checked in Google's documentation on 2026-12-24:

- `drive.readonly` is a restricted scope and `drive.file` a non-sensitive one. The page does not say
  that `drive.file` covers files that already are inside a folder chosen in a picker.
- An External app in Testing allows up to 100 listed users, and their consent expires after 7 days.
- Limits are 1,000,000 units per minute per project and 325,000 per user. A download costs 200 units.
  A 1 TiB daily egress limit is documented as not yet enforced. Paid tiers start in April 2027.

## Media server

| Check | Environment | Result | Verdict |
| --- | --- | --- | --- |
| Core tests | JVM | 62 tests. Injected faults in offsets, reaping, release and shutdown were caught | PASS |
| Device tests | phone | exact bytes through SAF up to 5 GiB, pipe refused, unknown size, duplicates, incomplete listing | PASS |
| Discovery, descriptions, browsing, HEAD, ranges, 416, overlap, disconnects | second machine on the LAN | 37 of 37 on the fixture, 36 of 36 on a real MP4 | PASS |
| Independent player | `ffmpeg` on the second machine | frames at 0, 20, 50 and 80 % equal those of the original file | PASS |
| Stop during playback | LAN | stream cut, old URL dead, server undiscoverable, no service or multicast lock left | PASS |
| Clean restart | LAN | new URLs work, old ones stay dead | PASS |
| Grant revoked in Android settings while streaming | LAN | first run FAILED: the open stream continued. After the fix it ends within about 3 s and sharing stops | PASS after fix |
| Seek latency | LAN | median 26-58 ms, worst 309 ms | PASS |
| Throughput | LAN | 16-20 Mb/s, far above the 2.7-3.2 Mb/s of a 2.4-2.9 GB two-hour movie | PASS |
| Simulated playback, 10 minutes, first run | LAN, phone screen off for only 452 s of it | 30 s pause resumed on the same connection, seeks 0.14 s and 0.10 s, 600 s with 0 stalls, peak PSS 99 MiB | PASS, but not full screen-off evidence |
| Simulated playback, 10 minutes, second run | LAN, phone screen off | pause and seeks passed, then the stream stalled about 130 s after the second seek and the client gave up after 30 s without data | FAIL, see below |
| Discovery after the phone changed access point | LAN, screen off | 0 answers to multicast searches while HTTP still worked. A fresh multicast join restored it, so the membership is now renewed every 30 s | Fixed, not yet repeated across a real access point change |

The second run stalled within seconds of the phone moving from a 2.4 GHz to a 5 GHz access point, and it
moved again 24 s later. The timing points to the network change, but the cause is not proven. The
service kept running and its address did not change. The app holds no Wi-Fi or wake lock. How a TV
reacts to such a stall is not known.

## LG TV

The owner operated the TV. The server trace shows what it requested, with the phone's screen off. The
TV made seven video requests within 23 s and none in the hour after that.

| Check | Evidence | Verdict |
| --- | --- | --- |
| Server found, described, subscribed and browsed | trace. The TV also renewed its subscriptions twice | PASS |
| TV requests the video and receives data | trace: both test files, 0.6 to 4.7 s and 2.0 to 13.5 MiB per request, each closed by the TV | PASS |
| Local MP4 (H.264, AAC) plays | the owner reported correct playback, but before the first video request in this trace. The later requests are too short to show sustained playback | INCONCLUSIVE: repeat while tracing |
| Jumps to other positions | trace: ranges from about 37 %, 52 % and 74 % of the long file, first byte within 12 ms. They may be jumps with the remote or previews made by the TV | INCONCLUSIVE |
| Pause for 30 s and resume | - | INCONCLUSIVE: not yet confirmed |
| 10 minutes without interruption | - | INCONCLUSIVE: not yet done |
| Server disappears after Stop | - | INCONCLUSIVE: not yet done |
| Movie from Google Drive | - | BLOCKED: needs the OAuth client |
