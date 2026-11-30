# Pulse source review and migration record

Reviewed upstream: [Xnet2/pulse](https://github.com/Xnet2/pulse), commit [`06f680d0a133cdf3e6c197f831d33522b8c8e0a7`](https://github.com/Xnet2/pulse/tree/06f680d0a133cdf3e6c197f831d33522b8c8e0a7), version 1.5. The review covered all executable Android, JavaScript, Node.js, PowerShell and build files present in that snapshot.

This record explains which behaviors informed the new application and which components were replaced. Music Updater contains an independently written Android implementation.

## Original responsibilities

| Upstream file | Findings |
| --- | --- |
| [`android/AndroidManifest.xml`](https://github.com/Xnet2/pulse/blob/06f680d0a133cdf3e6c197f831d33522b8c8e0a7/android/AndroidManifest.xml) | Package `il.offlineplayer.music`, min SDK 19, target SDK 25. No Internet permission. |
| [`android/src/il/offlineplayer/music/MainActivity.java`](https://github.com/Xnet2/pulse/blob/06f680d0a133cdf3e6c197f831d33522b8c8e0a7/android/src/il/offlineplayer/music/MainActivity.java) | Activity plus local WebView. Polls external app directories every 800 ms and exchanges request/status files through the attached computer. |
| [`android/assets/app.js`](https://github.com/Xnet2/pulse/blob/06f680d0a133cdf3e6c197f831d33522b8c8e0a7/android/assets/app.js) | Feed/search/status UI, download requests, heartbeat handling and keypad navigation. Download availability depends on PC status. |
| [`bridge/lib/sources.js`](https://github.com/Xnet2/pulse/blob/06f680d0a133cdf3e6c197f831d33522b8c8e0a7/bridge/lib/sources.js) | Public HTML/JSON adapters for three sources, Drive download URL construction, feed merge and search. |
| [`bridge/agent.js`](https://github.com/Xnet2/pulse/blob/06f680d0a133cdf3e6c197f831d33522b8c8e0a7/bridge/agent.js) | Windows background process. MTP polling, catalog refresh, audio download, metadata rewrite, transfers and automatic-download history. |
| [`bridge/lib/id3.js`](https://github.com/Xnet2/pulse/blob/06f680d0a133cdf3e6c197f831d33522b8c8e0a7/bridge/lib/id3.js) | Reads supported embedded artwork; rewrites a restricted subset of MP3 ID3 frames. |
| [`bridge/ps/mtp.ps1`](https://github.com/Xnet2/pulse/blob/06f680d0a133cdf3e6c197f831d33522b8c8e0a7/bridge/ps/mtp.ps1) | Windows Shell COM device enumeration and file transfers, plus image conversion. |
| [`android/build.ps1`](https://github.com/Xnet2/pulse/blob/06f680d0a133cdf3e6c197f831d33522b8c8e0a7/android/build.ps1) | Manual Windows compilation using machine-specific JDK/SDK paths. No portable Gradle project or CI/test pipeline in the reviewed snapshot. |

## Data protocols identified

| Source | Original protocol | Migration treatment |
| --- | --- | --- |
| Nigun | Root HTML; `button.pp` attributes; relative `/d/` or `/dl/` MP3 links; adjacent Gregorian date. | Native jsoup parser scoped to each card. Only advertised same-host HTTPS pagination is followed. Historical coverage gaps are surfaced. |
| News blog | Root HTML; `post-outer`; archive audio or Drive file link; `datePublished`. | Native archive-month traversal and older-page navigation; separate items for multiple tracks in one post. |
| Bot | `assets/data/new_songs.json` and `all_songs.json`; fields `serial`, `name`, `singer`, `album`, `driveId`. | The original feeds remain a name-search path. Ordinary/date updates now use the actual Hebrew-month archive, with stable Drive IDs and persisted month snapshots. |
| Drive audio | `drive.usercontent.google.com/download?id=...&export=download&confirm=t`. | Preserved public-link compatibility with resource-key support. Folder discovery is newly implemented. |

The original Android catalog used compact field names and contained latest items plus a searchable Bot index. The PC sent timestamp/byte-length named catalog, status and binary cover packs. Android wrote empty `hello-*`, `req-*`, `cfg-*` and `cov-*` files whose names encoded commands. These mailbox files, MTP polling and USB heartbeat are retired in Music Updater.

## Review findings and implementation decisions

### Download ownership

Upstream Android never performs Internet downloads. Every transfer depends on the Windows agent. Music Updater moves source discovery, queue state, storage checks, streaming and completion records onto Android workers. Its new application ID makes it a separate installed application.

### Date coverage

The original adapters fetch only front pages and the last 60 entries of the Bot recent list for the main feed. They contain no historical page traversal. Bot items do not receive publication dates. Music Updater uses explicit date meanings, traverses the blog archive, and since 1.0.6 reads ShirBot archive months rather than treating its entire index as undated update candidates. Missing or incomplete archive data remains a reported source error/partial result.

### Duplicate handling

Original feed duplicate detection removes punctuation and lowercases titles. Device duplicate detection compares normalized filenames; automatic history stores source IDs. This cannot reliably recognize a renamed file and can collapse different recordings with the same title. The PC-wide history is also limited to 5,000 IDs and is not scoped per attached device.

Music Updater 1.0.4 retains exact source/file identity and adds bounded metadata matching plus local decoded-audio fingerprints. The original mechanism was checked again in the pinned `bridge/lib/sources.js`, `bridge/agent.js`, and `android/assets/app.js`: it normalizes complete title/filename strings, while the agent retains the last 5,000 automatic source IDs. `id3.js` rewrites tags and is not a perceptual duplicate detector. There is no upstream advanced matcher or Drive-album grouping implementation to transplant.

The new matcher separates title/artist candidates, protects version labels, limits spelling edits and handles some Hebrew/Latin transliterations. Unknown or weak names do not suppress a transfer. Optional content-only mode avoids metadata-only decisions. Exact hashes remain authoritative; a local spectral fingerprint can compare reencoded audio when platform codecs support it. The fingerprint samples bounded windows and is not proof of every unsampled part or an arbitrary semantic name translation. These new components and their limits are documented in [ARCHITECTURE.md](ARCHITECTURE.md).

### File integrity and memory

Upstream downloads whole audio files into memory and creates additional buffers while retagging. Its ID3 rewrite preserves only selected title/artist/album/artwork information and discards other frames. Music Updater streams to staging and preserves original file bytes. It validates response and audio/container signatures, verifies declared size and optional MD5, and commits a complete destination document using a temporary name.

### Refresh and persistence

The original full Bot catalog caches a successful promise for the life of the PC process. Automatic failure counts are in memory and retries stop after two attempts in that process. Music Updater refreshes provider data on each requested run and keeps item status, errors, completed identities and byte accounting in SQLite.

### New requested controls

Daily byte limits, an independent Android schedule, custom SAF destination, historical date selection, monthly calendar folders and subscribed Drive folders do not exist in the original implementation. They are new Android components rather than settings layered over the USB bridge.

## Verification and remaining provider constraints

Deterministic tests use synthetic fixtures for parsing, dates, Drive versions and redirect credentials. Public structural checks also confirmed current card/archive layouts, escaped Drive listing data and the absence of publication date fields in the Bot feeds. These are observations of the reviewed source/service state, not a guarantee that external HTML will remain unchanged.

Public Drive HTML is an explicitly limited compatibility path. The official API path requires the user's own API key and public folder access; no private account OAuth login is configured. Both paths have request and item bounds and report incomplete coverage. The original code contains no Drive-folder implementation to reuse.

## Attribution and licensing record

The reviewed Pulse tree does not contain a `LICENSE` file. This repository does not assign a license to Pulse or to its original assets. The upstream project and commit are acknowledged here and in the README. External dependencies retain their own licenses. No permission or right concerning third-party music is inferred from the presence of a download link.

## ShirBot archive correction in 1.0.6

Pulse's pinned source was inspected again before implementation. `bridge/lib/sources.js` reads the final 60 records from `new_songs.json`; `botSong` passes no date, so `makeSong` emits zero. `loadBotAll` merges the recent and full JSON catalogs by Drive ID for search. Neither adapter reads `/archive/`. In `bridge/agent.js`, `autoDone` persists successful/already-present source IDs (at most 5,000) and the feed refreshes about every ten minutes. That is download history, not a publication-date detector or a complete per-month observed-song snapshot.

The live [ShirBot archive](https://shir-bot.ze-kal.top/archive/) exposes `.archive-year-group` headings and links to individual Hebrew months. A monthly `tbody.songs-list` contains `tr[data-song-serial][data-drive-id]`, title, `[data-album-name]` and `[data-singer-name]`. Actual HTTP responses on 2026-11-30 confirmed that these rows are present in the server HTML, without JavaScript execution. No per-song publication day was supplied in the inspected structure.

The correction therefore reads only advertised month pages whose intervals overlap the requested dates, converts Hebrew months using Android ICU, and labels their precision as `archive-month`. A date search for a day inside such a month includes the month's tracks; it does not claim a precise release day. A failed archive never falls back to importing the undated full index. Name search retains its full-index behavior.

A complete accepted month and its stable Drive-ID membership are committed atomically with the catalog. The first snapshot establishes a baseline; new identities in later snapshots receive a separate first-observed time. Pending downloads and successful-download history are retained. Incomplete months, cancellation and manual search do not replace the baseline. Old cached Bot rows without a known date/month are excluded from automatic updates even when general undated inclusion is enabled.

The [captured HTTP/parser evidence](verification-1.0.6/shirbot-archive.json) records 23 advertised months and 54 unique current-month files, successfully read by the production parser and provider. Repeating a scan keeps all pending month items; date search produces no persistent snapshots. Only public HTML/metadata were requested, with no live audio downloads.

### Follow-up: exact upload timestamps

A second bounded [public metadata check](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46432580161) inspected every record in both live JSON catalogs: 2,712 recent records and 7,512 full-index records. Their complete key set was `album`, `driveId`, `name`, `serial`, `singer`; neither supplied a per-song date field. The inspected `core.js` and `search.js` also did not expose a named addition/upload timestamp. An anonymous public Drive viewer returned HTML, but its visible page and named metadata did not establish an upload date. The available evidence therefore does not support an exact historical site-addition day.

Google's [Drive file schema](https://developers.google.com/workspace/drive/api/reference/rest/v3/files) defines `createdTime` as file creation and `modifiedTime` as last file modification; neither field by itself establishes when ShirBot added a file to its own archive. The implementation retains the verified archive month and a separate durable observation timestamp rather than substituting these different meanings. The exact response sizes, hashes, inspected key sets and limits are recorded in [shirbot-date-fields.json](verification-1.0.6/shirbot-date-fields.json). No audio was requested.
