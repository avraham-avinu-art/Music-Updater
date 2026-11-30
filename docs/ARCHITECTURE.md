# Architecture — מעדכן MUSIC

The Android application combines a packaged interface, native source adapters, WorkManager jobs, SQLite state and two supported storage modes. This document describes their implemented behavior and trust boundaries.

## Runtime boundaries

| Component | Responsibility |
| --- | --- |
| `MainActivity` | Hosts packaged HTML/CSS/JavaScript at a synthetic HTTPS origin, exposes an allowlisted native command bridge, coordinates destination selection and opens completed files in an installed player. |
| `FolderPicker` | Launches Android's tree picker and validates returned directory access, persisted read/write permission and a temporary write/read probe. |
| `ManagedMusicDirectory` | Creates a fixed application-owned Music directory and enforces canonical path boundaries for local file destinations and operations. |
| `MusicFileProvider` | Shares completed files through temporary content-URI read grants, restricted to the application's two Music directories. |
| `AppSettings` | Validates and persists synchronization, network, date, provider, quota and folder settings. |
| `Scheduler` | Configures unique periodic WorkManager work and unique manual requests with network, storage and optional charging constraints. |
| `SyncWorker` | Owns each synchronization/indexing/refresh session, serializes work, publishes progress and performs source refresh, local indexing, download, duplicate checking and commit. |
| `SourceRepository` | Discovers remote items using isolated provider adapters; emits items and a status for each enabled/disabled source. |
| `NetClient` | Enforces HTTPS, bounded redirects, timeouts, bounded text responses and credential-header removal across redirect origins. |
| `DownloadEngine` | Streams audio into private staging, enforces byte reservations, size/free-space checks and cancellation, and rejects obvious error-document responses. |
| `Storage` | Supports persisted Storage Access Framework trees or a validated application Music directory, indexes files and commits temporary outputs without overwriting existing names. |
| `AudioHasher` | Produces full SHA-256, MD5 and metadata-independent MP3 audio SHA-256 where supported; identifies supported audio/container signatures. |
| `Store` | SQLite catalog, durable completed identities, indexed-file hashes, per-day byte reservations, source/sync state and pending output documents. |
| `Secrets` | Encrypts the optional Drive API key using AES-GCM and an Android Keystore AES key. |
| `CoreRules` | Pure date/window/path/identity helpers shared by production code and tests. |

The application targets SDK 35 and requires API 26 or later. Java 17 is used for compilation. AndroidX WorkManager, DocumentFile and jsoup are the application dependencies.

## Session lifecycle and scheduling

`Scheduler.configure()` creates a unique 15-minute periodic work request when automatic updates are enabled and a destination is selected. An automatic worker verifies the configured local-time window before work begins. It checks the window again between downloads, and `DownloadEngine` checks it while reading audio. A midnight-crossing window is supported; equal endpoints mean all day.

Manual requests use a separate unique work name and `KEEP`, so repeated button taps do not create a parallel queue of identical manual sessions. A process-wide lock serializes manual and automatic sessions. A contending worker asks WorkManager to retry. Manual work ignores the time window while retaining quota, network and optional charging constraints. Wi-Fi-only mode requires both an actual Wi-Fi transport and Android's unmetered network classification for audio transfers; an unmetered mobile connection does not satisfy it. A specifically selected song bypasses the bulk date filter.

Each worker has an approximately eight-minute application deadline. This is below ordinary WorkManager's execution budget. Incomplete work remains in SQLite and can be reconsidered later. Manual sessions use a data-sync foreground notification with a cancellation action; scheduled sessions do not create a persistent foreground service.

Stop requests advance a cancellation generation and cancel the pending/current manual work. The active automatic session also observes the generation. Periodic scheduling remains configured unless automatic updates are disabled. A stopped/failed download does not become a completed identity.

WorkManager execution is deferrable. The code does not promise an exact trigger minute, bypass Doze, or guarantee that a manufacturer permits work after the user force-stops the application. The user can open the platform battery settings from the UI.

## Catalog and provider behavior

`Song` carries source identity, title/artist/album, an HTTPS download address, optional Drive ID/resource key/MD5/revision, a date, date meaning and size. `date == 0` means unknown. Publication dates, Drive modification dates and discovery time are not silently conflated.

Each provider contributes independent `ok`, `partial`, `error` or `disabled` status with a label, safe message, item count and last successful refresh timestamp. Partial results from a provider survive a later failure. A failed provider does not prevent the following provider from being attempted. Cancellation is propagated instead of being disguised as successful refresh.

### Built-in providers

- **Nigun:** parses scoped `article.song` cards with jsoup, allowing reordered attributes and multiple button classes. Associates the download link, date and title within the same card. Follows same-host HTTPS pagination only when the source actually advertises it. The currently observed front page does not advertise historical pages, so an older requested range is explicitly reported as partial.
- **News blog:** starts at the archive month containing the requested end date and follows advertised same-host older links. Stops after reaching the beginning of the requested range or a configured bound. Parses every audio item in a multi-track post and prefers concrete archive audio links over alternate Drive links. Dates come from the post's published metadata.
- **Bot catalog:** reads the public JSON endpoints consumed by Pulse. The recent list is always fetched when the source is enabled; the larger historical list is added when undated inclusion is enabled. Duplicate records with the same Drive ID are collapsed. Missing publication dates stay unknown.

Provider HTML is parsed as data in native code. It is never navigated to inside the privileged WebView.

### Google Drive

The source accepts a validated Drive folder URL or folder ID. It preserves a resource key present in the supplied URL. Two transports are supported:

1. **Public HTML:** reads the folder's publicly served `_DRIVE_ivd` data, with a bounded linear scanner and JavaScript-string unescaping. It does not execute remote scripts. This is a compatibility path whose incomplete-page and metadata limitations are visible in source status. Subfolders are optionally visited with a cycle check. It does not authenticate private folders.
2. **Drive API v3:** uses `files.list` with a parent query, `trashed = false`, explicit fields, pagination and optional recursive traversal. The API key is sent through `X-Goog-Api-Key`; the folder's resource key is sent through `X-Goog-Drive-Resource-Keys`. API keys do not grant user authorization to private content.

Drive items use `modifiedTime` for date filtering, with `createdTime` only as a fallback. `dateKind` identifies that meaning. Revisions prefer a valid MD5 checksum and otherwise use a hash of modification time. This allows a changed file ID to create a new catalog revision. A modified timestamp is not proof that the audio changed; the downloaded content hashes make the final decision.

There is no OAuth client or private-account login in this version. Google Docs exports, Drive shortcuts and remote deletion mirroring are not implemented. The destination retains files already downloaded when a remote item disappears. Direct public audio downloads are used; an authentication/confirmation/error HTML document is rejected rather than saved as music.

### Bounded work

| Bound | Implemented value |
| --- | --- |
| Items per provider refresh | 5,000 |
| Archive pages per provider refresh | 16 |
| Drive API requests | 64 |
| Drive API visited folders | 100 |
| Public Drive visited folders | 64 |
| One fetched HTML document | 6 MiB |
| One fetched JSON document | 12 MiB |
| Redirect chain | 8 redirects |
| Connection/read timeout | 15 / 30 seconds |
| One audio download | 1 GiB |
| Local index | 20,000 directories / 50,000 audio entries |
| Displayed catalog/history snapshot | Up to 1,500 rows per list |

These bounds prevent unlimited work or allocations from an external source. A provider limit is not evidence of complete archive coverage. The status explains a partial scan. The persisted catalog and processing queue are distinct from the bounded UI snapshot.

## Durable state and identity

SQLite uses write-ahead logging and parameterized values. The tables are:

| Table | Contents |
| --- | --- |
| `songs` | Source JSON, effective date, download state, local URI and error/completion information. |
| `identities` | Completed source identities and their local URI. |
| `files` | Indexed URI, selected tree, display name, size/modification metadata and full/audio/MD5 hashes. |
| `usage` | Reserved catalog/audio response bytes by local calendar day. |
| `state` | Current source reports, synchronization summary and timestamps. |
| `pending` | Output documents created by the application but not fully committed. |

Refresh merges source metadata without resetting completed states. Each successful or partial provider refresh marks its returned items as the active catalog; retained older rows remain available as history rather than being treated as current discoveries. A failed provider does not discard its previous catalog. Changing the configured Drive folder invalidates its former active catalog. Interrupted `downloading` and `queued` states become eligible for another attempt. Errors remain visible and can be reset for retry.

Before downloading, known completed source/Drive identities and available MD5 matches can avoid network transfer. Drive identities include the checksum revision or modification revision when available, so a changed remote file is not suppressed solely because its Drive ID is unchanged. Hash matches are checked for actual local availability; stale file-index entries are removed while intentional completed-history records remain. After download, exact full SHA-256 or supported MP3 audio SHA-256 can identify an existing file even when its name differs. Local indexing includes subfolders and skips rehashing a URI only when usable size and modification metadata are unchanged.

The MP3 audio hash excludes recognized leading ID3v2 data and trailing ID3v1/APE tags. It does not decode or fingerprint audio perceptually. Other supported formats get full-file identity. A non-seekable SAF provider gets full-stream identity for existing files. Different encodings of the same performance can therefore remain separate files, deliberately avoiding unsupported claims of acoustic recognition.

Names alone are not used to suppress a different file. Filename generation sanitizes control/path characters and bounds UTF-8 length. If a chosen name already exists, a content-hash suffix and, if necessary, a numeric suffix are used. Existing files are never replaced merely because the filename matches.

Completed identity history intentionally survives manual deletion of an output file. This prevents a user-deleted song from being automatically restored at every refresh. It is not a two-way folder mirror.

## Destination selection and storage access

The user can choose a directory through Android's Storage Access Framework (SAF), or choose the application's Music folder. The latter is also offered when the system picker cannot launch or returns an unusable result. The interface explains before selection that uninstalling the application removes files in the application folder. No broad storage permission is requested for either mode.

`MainActivity` launches `ACTION_OPEN_DOCUMENT_TREE` on the main thread with read, write, persistable and prefix grant flags. `FolderPicker.launch()` returns a failure signal for unavailable, disabled, restricted or otherwise failing picker launchers. The resulting native dialog offers retry, cancellation or the application folder. A normal picker cancellation preserves the previous destination and does not force a fallback choice.

A successful activity result is validated before settings change. The URI must be a content tree backed by an existing readable, writable directory. The application requires a persisted read/write grant, acquiring it from the returned flags when necessary, and checks actual access by creating a one-byte temporary document, writing it and reading it back. The probe is then deleted on a best-effort basis. If validation fails after acquiring a new grant, that new grant is released; an older existing grant is preserved. Missing or invalid successful results lead to the fallback choice without replacing the saved destination.

The application-folder mode first tries `getExternalFilesDir(null)/Music`, then `getFilesDir()/Music` if the external location is unavailable or unusable. Creation and a write/read probe must succeed before the destination is saved. The stored file URI is an internal representation; arbitrary local paths are not accepted. `ManagedMusicDirectory` canonicalizes the trusted application roots and every requested path. A configured destination must equal one of these fixed roots, and subsequent operations must stay within a root. Traversal, similarly named sibling directories and symbolic links escaping the approved roots are rejected, including a Music root that itself points elsewhere.

`Storage` applies that local path policy during root access, recursive indexing, hashing, output creation, availability checks, pending-file cleanup and playback. Monthly folders and collision-safe filenames use the same commit workflow as SAF. Existing SAF destinations retain their normal persisted-grant behavior.

## Byte budget and commit integrity

The budget applies to bytes read from both catalog and audio response bodies. Refreshing source lists therefore consumes budget even if no audio is downloaded. It excludes HTTP headers, TLS and network-stack overhead. Transfers that later fail, are stopped or are found to be duplicates still consumed response bytes and remain counted.

`Store.reserve()` transactionally reserves a buffer-sized amount before reading. Unused bytes from a successful shorter read are refunded to the same day that owns the reservation. If the process dies or reading throws before the unused portion is known, the reservation remains conservative. At most one normal 64 KiB buffer reservation is outstanding for the single active download.

The day key uses the device's local calendar day. The user-entered MB amount uses 1,048,576 bytes per unit. Content-Length and advertised Drive size are used for early checks, but each read is also budgeted so missing Content-Length does not disable enforcement.

The transfer sequence is:

1. Create a private cache staging file and check quota, connectivity and available temporary space.
2. Stream bounded data; enforce cancellation, optional schedule window and network policy while reading.
3. Verify nonempty/complete size, detect a supported audio/container signature, and compute identities.
4. If identical content is already indexed, record a duplicate result and discard staging.
5. Otherwise create a `.mu-*.part` document in the chosen destination and persist it in `pending` before copying.
6. Copy and verify the destination size, rename to its final collision-safe name, record file hashes and completion, then clear pending state.

Cleanup only removes incomplete documents recorded as created by this application and still using its temporary prefix. Instrumentation exposed an ExternalStorageProvider behavior in which rename moves the file but its subsequent metadata lookup reports failure. Recovery now accepts the final-name document only when the old document no longer exists and both length and full SHA-256 match the expected staged bytes. A genuinely failed rename still yields an actionable error. No range-resume implementation is claimed: a partial transfer is retried from the beginning.

## UI and security boundaries

The interface is packaged locally, with Hebrew RTL layout, and served through `https://music-updater.local` by the activity's asset interceptor. Only `index.html`, `style.css` and `app.js` are served. All other WebView requests are blocked. File/content access, universal file URL access and mixed content are disabled. The native command bridge has an explicit command switch and a payload-size limit.

The display name is **מעדכן MUSIC**. The interface uses a minimum explicit text size of 16 CSS pixels, larger controls and labels, and WebView text zoom derived from Android's font-scale preference. Narrow layouts stack the time/date fields instead of truncating their values. The navigation background is opaque so older WebViews do not show page text through the navigation labels.

The validated `theme` setting is `dark` or `light`, with dark as the default for existing installations. Selecting a theme previews it immediately; saving settings persists the choice. The `previewTheme` command changes native system-bar colors, icon brightness and dialog appearance without recreating the activity or saving unrelated draft fields. Initial hydration and restoration synchronize native and web colors only when the applied theme changes.

Folder examples come from the native `folderExamples` snapshot map. Both the preview and file saving call `Storage.monthFolder` with the same device timezone and Android ICU calendar implementation. The UI does not use WebView's `Intl` calendar support to infer a year; it displays a placeholder until native values arrive. Existing numeric-year folder names stay unchanged.

Destination changes pass through native selection flows: the system picker grants a chosen SAF tree, while the explicit application-folder choice selects a fixed validated Music root. A JavaScript settings payload cannot replace `treeUri` or `treeName`, and the application-folder command does not accept a path. Download addresses and Drive resource keys are removed from song-list snapshots before display.

Local file URIs are never sent to external players. `Storage.playbackUri()` validates the requested file and converts an application-owned file to a content URI through `MusicFileProvider`. The provider is not exported, allows temporary URI grants and exposes only `Music/` under the application's external files and internal files directories. Playback uses a temporary read grant and `ClipData`; other application files are outside the provider's configured roots. SAF files retain their content URIs and are shared with the same temporary read permission.

Networking uses platform certificate validation; there is no trust-all TLS manager. HTTPS redirects are revalidated, and authorization, cookies, API keys and Drive resource-key headers are removed when the redirect origin changes. API keys are encrypted in app preferences with an Android Keystore key. Application backup is disabled; no application backend or analytics endpoint is introduced.

## Build and verification

The repository contains a pinned Gradle Wrapper, Android SDK target and GitHub Actions workflow. CI runs unit tests, `lintDebug` and `assembleDebug`, and publishes an installable development APK plus test/lint reports. The owner delivery uses an R8-optimized release APK signed with a dedicated private key. The key and its recovery bundle are retained outside the repository. Release signing uses the environment variables documented in README. Debug builds on unrelated environments do not guarantee the same signing certificate and cannot update the separately signed release installation.

The recorded **1.0.0** integration verification passed **60 JVM tests**: 14 CoreRules, 15 AudioHasher, 13 SourceRepository and 18 NetClient tests. It also passed **16 instrumented tests on Android 9 / API 28**: 13 SQLite tests and three real Storage Access Framework integration tests. Both `lintDebug` and `lintRelease` completed with zero errors, and `assembleDebug` and `assembleRelease` completed successfully for that version.

The SQLite suite uses isolated databases and covers an eight-thread byte-quota race, durable reservations, day-specific refunds, Drive revisions, active catalogs, stale file identities and date filtering. The storage suite exercises Android's real ExternalStorageProvider: monthly output, filename collision handling without overwrite, readback SHA-256, cancellation cleanup and Hebrew leap-month grouping. Source and network fixtures cover parser boundaries, unknown dates, public Drive escaped payloads, revision/resource-key preservation, body-byte accounting, truncated responses, redirects, credential stripping and bounded cancellation.

The 1.0.0 debug application was launched in the Android emulator, granted a persisted SAF destination, and reopened after force-stop with its settings retained. A WorkManager indexing request successfully processed two synthetic MP3 fixtures. The actual Chromium 66 WebView exposed a layout gutter issue, which was corrected. This verification does not establish physical-device coverage, exact background execution timing, or a full live music download from an external provider through to device storage. Live provider checks verified catalog structure/parsing on the host.

Version 1.0.1 passed 67 JVM tests and 18 targeted Android instrumented tests on API 28. Added coverage includes seven `ManagedMusicDirectoryTest` cases for canonical path boundaries, three `FolderPickerInstrumentedTest` cases for launch/result handling, four `ManagedStorageInstrumentedTest` cases for application-folder writes, indexing, collision handling, cancellation, restricted sharing and internal-storage fallback, and eight `CalendarInstrumentedTest` cases for native Hebrew month/year formatting, timezones and preview consistency. The three real SAF integration tests were also rerun. See [VERIFICATION.md](VERIFICATION.md) for version-specific execution records, signed-upgrade checks and the CI reference.

The source provider fixtures are deterministic and do not download copyrighted music. Live structural checks read public catalogs and report counts/schema/date availability, without copying song descriptions into tests.
