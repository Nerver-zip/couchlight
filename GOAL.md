# Android cloud media server for LG TVs

## Mission

Implement and validate the smallest useful vertical slice today. A person selects My Drive → Filmes/ on a signed-in Android phone, starts sharing, opens the phone in the LG TV's native media browser, plays a compatible movie before a full download, pauses and seeks both ways with the phone screen off. Eventually support a folder shared by another account and an existing shortcut to it. No end-user Cloud Console setup, external backend, root dependency, transcoding or TV app.

Own implementation, experiments, debugging, regression tests and documentation through the strongest outcome the hardware permits. Read AGENTS.md and inspect the repository first. Preserve unrelated work. In an empty repository bootstrap Kotlin, Gradle wrapper and a small Android app. Choose maintained compatible dependencies and verify licenses, Android support and current target SDK requirements. Keep the build reproducible. Work locally on a feature branch with focused commits. Respect existing quality gates. No publishing or remote CI required. Give progress and the final report in Brazilian Portuguese. Keep code and technical docs in English.

## Operating envelope

- The owner provides an unlocked rooted Android phone with authorized ADB and Google Drive signed in. Run adb devices -l, pin every command to the intended serial and ask if ambiguous. Check SDK, provider and picker versions, free storage, Wi-Fi, metering, SDK tooling and build feasibility. Never include the serial or account in reports.
- Install/update only this project's debug build, preserving data. Use ordinary Android permissions and the system picker. Automate through ADB/UI Automator when possible. Use root only for narrowly scoped read-only diagnostics such as aggregate UID traffic or storage counters when ordinary tools are insufficient. Never extract tokens, inspect private file contents outside the grant, bypass the picker, grant privileged permissions, change SELinux, clear Drive data, reboot or modify system power policies.
- Read only Filmes/ at My Drive root and explicitly designated shared test folders or shortcuts. Navigate ancestors only to reach the target. Do not index the account, create shortcuts, change sharing, enable offline copies or alter cloud files. If a shared fixture is missing, mark that row untested and continue. Ask only for indispensable human interaction such as account consent, identifying a shared test folder or operating the TV. Continue independent work while waiting.
- Use trusted unmetered Wi-Fi only. Start with one movie, preferably a large non-offline MP4 with H.264/AAC if available. No copying a movie to the workstation. Keep names, URIs, IDs, signed links, addresses, UI dumps, media, account details and credentials out of logs, commits and reports. Use opaque aliases. Keep transient diagnostics private and clean them up.
- Prioritize the real provider experiment, then an HTTP client on the LAN, then LG playback. Defer visual polish. Timebox unproductive provider debugging to roughly 45 minutes after a working probe. Preserve negative evidence and continue with the fallback. Do not spend the session on OAuth setup.

## 1. Build a diagnostic slice first

Use a tiny screen with separate Choose folder and Choose video actions, persisted access status, Run probe, Cancel and redacted results. Run blocking work off the main thread. Provide reproducible debug-only instrumentation and a host script for reruns. No exported debug control server.

1. Establish a baseline with a local app-owned deterministic seekable fixture. Test ACTION_OPEN_DOCUMENT_TREE separately for a local selectable subfolder, Drive Filmes/, a designated folder shared from another account and its existing shortcut under My Drive. Distinguish Shared with me from Workspace shared drives. Record whether the provider appears, traversal works, selection is enabled, a URI is returned and children are readable. Never infer tree support from the file picker.
2. Independently test ACTION_OPEN_DOCUMENT with CATEGORY_OPENABLE and video/* for a movie in Filmes/. Try a broader MIME filter if metadata is incomplete. Confirm the selected document actually comes from the intended cloud source. Never infer remote behavior from a local mirror.
3. Take only the read permission offered by the result using takePersistableUriPermission. Persist the URI privately, verify persistedUriPermissions, force-stop only this app, relaunch and reopen without selection. Record session-only grants separately. A device reboot is outside today's automatic run. Provide Forget to release grants and clear associated cached state.
4. For trees use DocumentsContract child queries through ContentResolver. Load one level at a time. Verify a nested folder if available. Handle loading cursors, null size, pagination where supported, duplicate names, non-ASCII, revoked grants, cycles and errors. Keep document IDs opaque. Never turn a content URI into a guessed path. Do not follow shortcut targets beyond the authorized scope.
5. Write the matrix to docs/FEASIBILITY.md immediately. Record actual outcomes per provider/version before building the full server UI.

## 2. Prove bounded remote reads

Prefer a previously unopened movie of at least 1 GiB. Establish idle traffic and free-space baselines for 15 seconds. Disable the app's own cache for this experiment. Track monotonic timestamps for open, first byte, each read and close. Observe network RX for the provider and app separately when possible, total Wi-Fi RX as a noisy cross-check, storage changes including provider cache where measurable and app PSS. Record counter granularity and concurrent traffic. Never reset device statistics.

- Obtain length from metadata or descriptor where reliable. Open read-only with cancellation support. Try positional reads via Os.pread or a seekable channel with independent descriptors. Respect asset offsets and declared lengths if applicable. Detect pipes, ESPIPE, short reads, EOF, delayed opens and failures. Never emulate a far seek by consuming the prefix.
- Read 256 KiB from the head, last 256 KiB, middle and head again. Reopen and repeat a known sample, comparing bytes in memory. Verify offset accuracy against deterministic data in tests. Repeat warm. When safe, use a second untouched movie for a tail-first cold trial if the first was ambiguous. Observe traffic for 30 seconds after closing to catch continued fetching.
- Initial experimental guardrails per cold trial are 30 seconds per operation and the smaller of 64 MiB or 10% of file length in observed excess RX. Monitor during open as well as reads. Cancel and close on breach or low storage. Provider work may outlive cancellation. Stop further probes if background transfer continues. Report overshoot. These limits apply to probes only.
- Aim for first bytes and distant reads within 5 seconds each on good Wi-Fi. Separate latency from correctness. A fast seek alone cannot prove partial transfer. Require credible cold network evidence well below movie size, correct reads and no sustained whole-file fill. If counters are unreliable, the file is warm or length cannot be established, mark the result inconclusive. Never claim the app's cache limit bounds Drive's own storage.

## 3. Choose the route based on evidence

| Observation | Action |
| --- | --- |
| Persistent tree and bounded random reads | Implement lazy folder browsing and playback through SAF. |
| Only individual documents pass | Expose a virtual folder containing selected videos. Test the real movie on LG. Mark folder support unresolved. |
| Read works only during this session | Allow explicit temporary sharing and require reselection later. |
| Remote access requires staging, is sequential only or remains unproven | Keep diagnostics. Validate the entire server with a local compatible video and pursue the official API if feasible. No silent full download. |
| TV unavailable | Run LAN discovery, SOAP and byte tests. Leave a short repeatable LG checklist and label TV playback unverified. |

Use a small source contract for listing, metadata and cancellable offset reads with explicit capability flags. Keep local, SAF and optional Drive adapters independent of HTTP and UPnP. Implement only useful adapters. Keep a runnable path even if cloud credentials are unavailable.

For the API fallback, check for existing authorized developer configuration without printing it. If available, use supported Google Android authorization, developer-owned OAuth client tied to package and signing certificate, and the least privilege that actually permits reading the target. Test whether drive.file covers pre-existing children before relying on it. Explain any need for restricted drive.readonly and obtain user consent through official UI. No embedded client secret. If setup is missing, document precise developer steps and validate the range adapter against a mock origin. Do not create cloud projects, incur charges or submit verification.

Use files.list with parent filter, trashed=false, page tokens and minimal fields. Distinguish shared items, shortcuts, resource keys and shared drives. Respect canDownload and scope boundaries. Use files.get with alt=media and Range for blobs. Validate 206, Content-Range and identity encoding. Abort ignored distant ranges before streaming incorrect bytes. Bound retries for 429/5xx, handle auth expiry and revoked access, and never forward bearer tokens to the TV. Check current quota, billing and verification documentation before making distribution claims.

## 4. HTTP bridge

- Start manually on the active trusted Wi-Fi address. Never bind all interfaces or advertise on cellular, VPN, Tailscale or WAN. Restrict clients to the intended local network. Start with one explicitly selected movie even when a whole tree was granted. Make folder publication a separate explicit choice. Use opaque per-session random media URLs, no arbitrary paths or upstream URLs. Explain that LAN clients can browse what is published and HTTP is unencrypted. Stop invalidates URLs and closes active clients.
- Support HEAD with GET metadata and no body, full GET 200 and single byte ranges 206 including closed, open-ended and suffix forms. Use 64-bit offsets, inclusive end, exact Content-Length, MIME, Accept-Ranges and Content-Range. Clamp end to EOF. Return 416 with bytes */N for unsatisfiable requests. Define and test malformed and multiple-range handling per RFC 9110. Never advertise seekability without reliable length and offset access.
- Stream with backpressure and bounded buffers. Cancel upstream promptly on disconnect or seek. Support short overlapping TV requests without shared cursor races. Bound concurrency, waiting time and retries. Never concatenate different file versions. Prefer a small memory LRU, initially 8 MiB total with 256 KiB blocks, keyed by source, document, version and offset. Avoid speculative fetching initially. Invalidate on changes, grant loss and Stop. No persistent media cache needed.
- Test with a separate LAN client. Compare bytes against the controlled fixture for first byte, last byte, suffix, crossing block boundaries, overlapping reads, repeated seeks, EOF, empty file and offsets above 4 GiB using a virtual source. Test disconnects, stalled reads, revoked access, unknown length, origin ignoring Range and Stop. ADB forwarding can isolate HTTP faults but cannot validate LAN reachability.

## 5. Minimum interoperable media server

Implement a UPnP MediaServer discoverable by the LG native browser. Prefer an existing maintained stack if it runs correctly on Android. No renderer control required.

- Implement SSDP multicast on 239.255.255.250 UDP 1900 with M-SEARCH responses, correct ST/USN, reachable LOCATION, stable random device UUID, alive refresh and byebye. Acquire WifiManager.MulticastLock only while needed. Verify from another LAN host.
- Serve device and service descriptions, ContentDirectory BrowseMetadata and BrowseDirectChildren, pagination, counts, UpdateID, capability actions and ConnectionManager GetProtocolInfo. Supply valid SOAP, escaped DIDL-Lite, root object 0, stable IDs, parent IDs, containers, videoItem, title, resource URL, accurate MIME, size and duration when known cheaply. Handle unsupported actions cleanly. Bound XML inputs and disable external entities.
- Match advertised protocolInfo and actual HTTP behavior. Support relevant LG requests for content features and streaming transfer mode. Advertise only implemented byte seek and known profiles. Never invent duration, transcoding or time-seek capabilities. Avoid metadata extraction that forces full provider downloads.
- Trace redacted SSDP → description → Browse → HEAD/GET → ranges → disconnect. If LG fails, isolate multicast/AP isolation, permissions, XML, HTTP, container and codecs with a known playable local control. Verify actual remote-control seeking separately from HTTP success.

## 6. Android lifecycle and UX

One compact screen in Portuguese is enough. Show source, temporary or persistent access, what will be visible, Start, Stop, Forget, serving status and useful recovery messages. No login UI on the SAF route. Never expose a folder automatically after restart.

Start the foreground service from a visible user action. Check current foreground service type and permissions for connected-device network interaction against the chosen SDK and actual prerequisites. Check local network permission rules on the test OS. Provide a persistent notification with Stop. Use scoped wake or Wi-Fi locks only when measurements justify them. Release locks, sockets, jobs, cache and discovery on Stop, permission loss or network change. Require a new Start on another network. No boot receiver, broad storage permissions, battery exemptions or root in the APK.

## 7. Live acceptance and handoff

Run all applicable Gradle build, lint, unit, instrumentation and repository gates. Fix failures and rerun. Provide a single documented host command for repeatable checks with explicit device selection. Verify the debug APK installs and launches. Audit release manifests, logs and Git diff for debug hooks and private data.

On the real LG and phone connected to the same Wi-Fi, ask the owner for one concise remote-control pass if needed. Open the server, browse Filmes/ or the virtual folder, play one movie, pause 30 seconds, resume, jump to about 80%, return to 20%, then play continuously for 10 minutes with the phone screen off. Measure discovery time, first picture, seek recovery, stalls, bytes, peak PSS, storage delta and battery/charging state. Distinguish observed picture/audio from server request evidence. USB charging invalidates battery-drain estimates. Report unavailable readings honestly. Verify Stop during playback, stale URL rejection, disappearance after refresh and clean restart. Leave sharing off.

Deliver working source, debug APK path, README.md with exact build/run and LG steps, repeatable tests and docs/FEASIBILITY.md with environment, evidence matrix, measurements, gate results, failures and remaining risks. Do not commit binaries or raw personal traces. Use PASS, FAIL, BLOCKED or INCONCLUSIVE per test. Give separate verdicts for own folder, shared folder, shortcut, individual cloud movie, bounded reads, LAN and LG. A local demo proves only the server. A single remote movie proves only the tested file route. Recommend the next investment from the strongest evidence and identify the smallest missing prerequisite.

## Primary references

- [Android SAF](https://developer.android.com/training/data-storage/shared/documents-files)
- [Android foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types)
- [Android local network protections](https://developer.android.com/privacy-and-security/local-network-permission)
- [Drive downloads](https://developers.google.com/workspace/drive/api/guides/manage-downloads)
- [Drive scopes](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)
- [Drive limits](https://developers.google.com/workspace/drive/api/guides/limits)
- [HTTP ranges](https://www.rfc-editor.org/rfc/rfc9110#section-14)
- [UPnP specifications](https://openconnectivity.org/developer/specifications/upnp-resources/upnp/)
