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
- `CancellationSignal` returned control to the app but did not reliably stop the transfer.
- The Drive APK has no reference to `openProxyFileDescriptor`, the platform API for on-demand
  descriptors, while a control string from its provider is found. This version can only return a
  staged file or a pipe.
- The probe overshot its own 64 MiB budget because Drive ignored the cancellation.
- An earlier cold run on item-0 lost its report to a bug in the host script. It is not counted.
  Drive's private storage grew by about 174 MiB during that run.

The probe itself was validated first on a deterministic provider: every sampled offset matched its
expected bytes, and a pipe was reported as not seekable without consuming its prefix.

## Route decision

"Remote access requires staging": SAF is kept for folder listing, access and diagnostics. The media
server is validated with a local compatible video, and remote playback moves to the official Drive
API with HTTP ranges. The app never starts a full download silently.
