# Architecture — מעדכן music

The Android application combines a packaged interface, native source adapters, WorkManager jobs, SQLite state and three supported storage modes. This document describes their implemented behavior and trust boundaries.

## Runtime boundaries

| Component | Responsibility |
| --- | --- |
| `MainActivity` | Hosts packaged HTML/CSS/JavaScript at a synthetic HTTPS origin, exposes an allowlisted native command bridge, coordinates destination selection and opens completed files in an installed player. |
| `FolderPicker` | Launches Android's tree picker and validates returned directory access, persisted read/write permission and a temporary write/read probe. |
| `LocalFolderPicker` | Provides a native directory browser with location shortcuts, parent navigation, folder creation and explicit destination selection. Directory I/O runs on a worker thread. |
| `RuntimePlatform` | Identifies Gesher through its public Android Build identity fields so the UI can use its documented Windows-picker integration. |
| `ManagedMusicDirectory` | Creates a fixed application-owned Music directory and enforces canonical path boundaries for local file destinations and operations. |
| `SharedMusicDirectory` | Discovers platform-exposed shared volumes and approved emulator-share shortcuts, checks current storage permission and registers selected directories with their volume identity and resolved target. |
| `SharedPathPolicy` | Enforces both logical selected-root and canonical-target containment, preserves policy-qualified virtual paths, rejects traversal and symlink escapes, and blocks private/system paths plus protected Android data directories. |
| `MusicFileProvider` | Shares completed files through temporary content-URI read grants, restricted to the application's two Music directories. |
| `SharedMusicProvider` | Shares one registered shared-storage file through an expiring, read-only token and revalidates storage permission and path access when opened. |
| `AppSettings` | Validates and persists synchronization, network, date, provider, quota and folder settings. |
| `Scheduler` | Configures unique periodic WorkManager work, observes enqueue failures and routes explicit actions to the foreground update service. |
| `ManualUpdateService` | Starts an explicit user request immediately, promotes before I/O, owns a bounded wake lock and exposes token-scoped cancellation. |
| `SyncWorker` | Runs the shared session for deferrable automatic updates and maps its result to WorkManager success/retry/failure. |
| `SyncSession` | Serializes updates and owns catalog refresh, local indexing, download, duplicate checks, progress, cancellation and final state. |
| `UpdateConditions` | Checks the actual network route/cost and optional charging rule for both manual and automatic sessions. |
| `SourceRepository` | Discovers remote items using isolated provider adapters; emits items and a status for each enabled/disabled source. |
| `NetClient` | Enforces HTTPS, bounded redirects, timeouts, bounded text responses and credential-header removal across redirect origins. |
| `DownloadEngine` | Streams audio into private staging, enforces byte reservations, size/free-space checks and cancellation, and rejects obvious error-document responses. |
| `Storage` | Supports persisted Storage Access Framework trees, fixed application Music directories and native-registered shared directories; indexes files and commits temporary outputs without overwriting existing names. |
| `AudioHasher` | Produces full SHA-256, MD5 and metadata-independent MP3 audio SHA-256 where supported; identifies supported audio/container signatures. |
| `Store` | SQLite catalog, durable completed identities, indexed-file hashes, per-day byte reservations, source/sync state and pending output documents. |
| `Secrets` | Encrypts the optional Drive API key using AES-GCM and an Android Keystore AES key. |
| `CoreRules` / `HebrewYearFormatter` | Pure date/window/path/identity helpers and Hebrew-letter year formatting shared by production code and tests. |

The application targets SDK 35 and requires API 26 or later. Java 17 is used for compilation. AndroidX WorkManager, DocumentFile and jsoup are the application dependencies.

## Session lifecycle and scheduling

`Scheduler.configure()` creates a unique 15-minute periodic work request when automatic updates are enabled and a destination is selected. An automatic worker verifies the configured local-time window before work begins. It checks the window again between downloads, and `DownloadEngine` checks it while reading audio. A midnight-crossing window is supported; equal endpoints mean all day.

Manual requests start `ManualUpdateService` from the visible activity instead of depending on WorkManager admission. One token identifies each request; repeated taps are rejected while a request or session is active. A 15-second startup watchdog reports an explicit failure if the service never starts. Foreground promotion happens before network/disk work. A process-wide lock serializes manual and automatic sessions. A contending automatic worker asks WorkManager to retry. Legacy unique manual work is canceled after upgrade.

Manual work ignores the time window while retaining quota, network and optional charging conditions. The Wi-Fi setting permits an unmetered Wi-Fi or Ethernet route; unmetered mobile transport does not satisfy it. OS `NET_CAPABILITY_VALIDATED` is deliberately not required: a failed OS validation probe is not proof that the selected HTTPS source is unreachable. The actual request must still pass platform TLS and return a valid response. Automatic WorkManager requests retain storage-not-low and optional charging constraints; the same live condition checks also run inside the session.

A specifically selected available song bypasses the bulk date filter and skips unrelated catalog refreshes. Disabled-source, inactive-catalog and already-completed rows are validated natively before dispatch, with a reason exposed to the UI. An automatic or bulk update still refreshes enabled sources before choosing candidates.

Each worker has an approximately eight-minute application deadline. This is below ordinary WorkManager's execution budget. Incomplete work remains in SQLite and can be reconsidered later. Manual sessions use a data-sync foreground notification with a cancellation action; scheduled sessions do not create a persistent foreground service.

Stop requests advance a cancellation generation and cancel the pending/current manual work. The active automatic session also observes the generation. Periodic scheduling remains configured unless automatic updates are disabled. A stopped/failed download does not become a completed identity.

`lastAttempt` advances only when a session actually begins. `lastSync` advances after the download loop finishes, including an honest no-new-items result; preflight rejection, cancellation and failure of every enabled source do not manufacture a successful update time. Per-source partial failures remain visible. Application startup preserves terminal results and converts genuinely interrupted running/queued state to a stopped state.

Operational settings changes serialize with the next session's configuration snapshot. They cancel the old generation before invalidating a changed Drive catalog. The generation check and catalog merge are atomic under the Store monitor, preventing an old response from repopulating the previous folder. Theme-only and no-op saves preserve an active transfer. The UI keeps an edit revision so an acknowledgement for an earlier save cannot discard newer edits.

Before new work, the session removes only `download-*.part` files from its private staging directory, while holding the update lock. Destination cleanup remains limited to tracked application-created pending files; completed audio is never included in this cleanup.

WorkManager execution is deferrable. The code does not promise an exact trigger minute, bypass Doze, or guarantee that a manufacturer permits work after the user force-stops the application. The user can open the platform battery settings from the UI.

## Catalog and provider behavior

Display snapshots remain bounded to 1,500 rows per list. Eligible undelivered items are ranked before saved/out-of-range items, so a historical requested range cannot be hidden by newer excluded rows. Search normalizes title/artist/album and filters before this cap; metadata states the matching total and truncation. At most two query-page results are cached, keyed by query, date/source policy and the song-data revision. Byte/progress updates do not invalidate that cache, but actual catalog/status/file changes do.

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
| Remembered shared destination roots | 32 |
| Shared-file playback tokens | 64, each valid for at most 24 hours |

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

The three destination modes have separate access rules:

| Mode | Selection and access |
| --- | --- |
| Android Storage Access Framework (SAF) | The system picker returns a chosen directory and a persisted read/write URI grant. No broad storage permission is required. |
| Application Music folder | Native code selects a fixed external or internal application-files Music directory. No broad storage permission is required. The selection dialog explains that uninstalling the application removes these files. |
| Native shared-directory browser | The user explicitly opens the application's directory browser and grants the applicable Android storage permission. Native code validates and registers the selected shared directory before updating destination settings. |

### System picker and application folder

`MainActivity` launches `ACTION_OPEN_DOCUMENT_TREE` on the main thread with read, write, persistable and prefix grant flags. `FolderPicker.launch()` returns a failure signal for unavailable, disabled, restricted or otherwise failing picker launchers. The alternatives dialog offers the native browser, emulator-share shortcuts, the application folder or another system-picker attempt. A normal picker cancellation preserves the previous destination and does not force a fallback choice.

A successful activity result is validated before settings change. The URI must be a content tree backed by an existing readable, writable directory. The application requires a persisted read/write grant, acquiring it from the returned flags when necessary, and checks actual access by creating a one-byte temporary document, writing it and reading it back. The probe is then deleted on a best-effort basis. If validation fails after acquiring a new grant, that new grant is released; an older existing grant is preserved. Missing or invalid successful results lead to the fallback choice without replacing the saved destination.

The application-folder mode first tries `getExternalFilesDir(null)/Music`, then `getFilesDir()/Music` if the external location is unavailable or unusable. Creation and a write/read probe must succeed before the destination is saved. The stored file URI is an internal representation; arbitrary local paths are not accepted. `ManagedMusicDirectory` canonicalizes the trusted application roots and every requested path. A configured destination must equal one of these fixed roots, and subsequent operations must stay within a root. Traversal, similarly named sibling directories and symbolic links escaping the approved roots are rejected, including a Music root that itself points elsewhere.

### Native browser and permission flow

`LocalFolderPicker` lists locations and directories without depending on DocumentsUI or an installed file manager. It supports parent navigation and creating a named subdirectory. It validates a prospective child before `mkdir`, omits protected or escaping entries, and runs listings and selection probes off the UI thread. Selection changes the active destination only after validation and native registration succeed. Canceling the browser leaves the previous destination settings intact.

The broader permission is requested only through an explicit storage-access or browser action. On API 30 and later, `MainActivity` opens the application's all-files-access settings, with the general all-files settings page as a fallback. On return it checks `Environment.isExternalStorageManager()` before continuing the requested browser operation. On API 26–29 it requests both `READ_EXTERNAL_STORAGE` and `WRITE_EXTERNAL_STORAGE`; these manifest declarations are capped at API 29, and `requestLegacyExternalStorage` enables the legacy direct-path mode where applicable. A denied or unavailable permission flow leaves SAF and the application-folder choice available. It does not silently enable access or replace the selected destination.

`SharedMusicDirectory.roots()` combines the primary shared volume and volumes reported by `StorageManager` where its public directory API is available. On ordinary Android environments, it also derives volume roots from application external-files directories and checks approved emulator-share shortcuts such as `/mnt/shared` and `/sdcard/windows/BstSharedFolder`. Discovery uses bounded location checks, not a recursive filesystem search. Generic Music, Pictures and Download folders are not labeled as Windows shares merely because they exist.

On Gesher, discovery uses platform-reported volumes only. Its primary shared volume may have a Windows-backed canonical location outside the usual Android `/storage` or `/mnt` prefixes; that exact reported root is accepted. `pcRoots()` returns only actual `/storage/PC-USER` or `/storage/PC-<DRIVE>` volumes reported with matching volume UUIDs. `sharedRoots()` uses those PC volumes instead of guessed emulator mounts. The implementation does not enumerate host drive aliases, and it avoids `getExternalFilesDirs()` on Gesher because the runtime rejects application-private directory creation on PC volumes.

An exact volume root cannot be selected as the save destination; the user chooses or creates a subdirectory. An approved conventional-emulator share shortcut itself can be selected. `select()` requires current permission, a readable/writable directory and a successful temporary write/read probe. Only then does it persist the selected logical path, captured canonical target and exposed-volume identity in a native-only SharedPreferences registry. The registry retains up to 32 selected roots so changing destination does not immediately prevent playback from a previous location. A root evicted from this bounded registry must be selected again before shared-path access is accepted. Older canonical Android registry entries remain readable under the current path and exposure checks.

`SharedPathPolicy` requires a configured destination to equal a registered root. Subsequent files must remain within its logical path and the canonical target captured when selected. Parent traversal, similarly named siblings, symlinks escaping into another root, a selected root or volume whose resolved target changes, private/system paths, and `Android/data` or `Android/obb` descendants are rejected. `requireFile()` also rechecks current permission and that the same approved volume remains exposed. The OS-level all-files grant therefore does not itself authorize an arbitrary file URI as an application destination.

### Gesher and emulator storage

Gesher is a Windows compatibility runtime with its own Android framework integration. Its stable v0.3.0 source already maps implicit `ACTION_OPEN_DOCUMENT_TREE` to a native Windows folder dialog and returns a `content://com.gesher.documents` tree with read, write, persistable and prefix grants. The application's ordinary strict SAF flow can use that contract. The runtime opens the Windows dialog; no arbitrary host path is accepted from JavaScript or substituted for a grant. This route does not depend on the newer PC Storage feature.

The subsequently reviewed Gesher main revision also exposes optional PC Storage volumes after an explicit Control Center setting. Every I/O operation on such a selection keeps its `/storage/PC-*` name. Canonical targets are comparison values only: replacing the virtual path with `/mnt/<drive>` would discard Gesher's PC-volume policy and is deliberately rejected. Disabling or changing a volume invalidates the remembered access until an exposed destination is selected again. See [GESHER_COMPATIBILITY.md](GESHER_COMPATIBILITY.md) for the two pinned source revisions and contract review.

On conventional Android emulators, host folders still need to be exposed through the emulator's sharing mechanism before this application's directory browser can use them. A recognized shortcut is only a candidate; selection needs an actual write/read probe. Neither Android's all-files grant nor the app overrides host permissions, mount availability or runtime restrictions. Removable-volume discovery similarly depends on what the platform exposes and permits. Source review and path fixtures do not establish Windows-host or physical SD/USB testing.

`Storage` applies the applicable local path policy during root access, recursive indexing, hashing, output creation, availability checks, pending-file cleanup and playback. Monthly folders and collision-safe filenames use the same commit workflow across the local destination modes. Existing SAF destinations retain their persisted-grant behavior.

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

Local-file commits use `Files.move` without `REPLACE_EXISTING`, so a name collision is not resolved by replacing an existing file. Local cleanup revalidates the path; if permission is unavailable, pending state is retained for a later cleanup attempt.

Cleanup only removes incomplete documents recorded as created by this application and still using its temporary prefix. Instrumentation exposed an ExternalStorageProvider behavior in which rename moves the file but its subsequent metadata lookup reports failure. Recovery now accepts the final-name document only when the old document no longer exists and both length and full SHA-256 match the expected staged bytes. A genuinely failed rename still yields an actionable error. No range-resume implementation is claimed: a partial transfer is retried from the beginning.

## UI and security boundaries

The interface is packaged locally, with Hebrew RTL layout, and served through `https://music-updater.local` by the activity's asset interceptor. Only GET requests for the explicitly allowlisted `index.html`, `style.css`, `app.js` and `brand-logo.png` assets are served by that interceptor. All other requests reaching it are blocked. File/content access, universal file URL access and mixed content are disabled. The native command bridge has an explicit command switch and a payload-size limit.

The page's CSP permits connections only to its own origin (`connect-src 'self'`). This is required by Gesher's HTTPS JavaScript-interface transport, which performs a POST to an internal same-origin bridge endpoint. Gesher intercepts that reserved endpoint before the application's asset interceptor. The application does not add a general POST route or permit external origins. Native Android JavaScript interfaces continue to use the usual Android transport.

The display name is **מעדכן music**. Body text uses 15–16 CSS pixels according to viewport width, help text uses 14 pixels, and fields/buttons use 16 pixels. Touch targets remain 44–48 pixels. WebView text zoom follows Android's font-scale preference. Narrow layouts stack the time/date fields instead of truncating their values. The navigation background is opaque so older WebViews do not show page text through the navigation labels.

The validated `theme` setting is `dark` or `light`, with dark as the default for existing installations. Selecting a theme previews it immediately; saving settings persists the choice. The `previewTheme` command changes native system-bar colors, icon brightness and dialog appearance without recreating the activity or saving unrelated draft fields. Initial hydration and restoration synchronize native and web colors only when the applied theme changes.

Folder examples come from the native `folderExamples` snapshot map. Both the preview and file saving call `Storage.monthFolder` with the same device timezone and Android ICU calendar implementation. The UI does not use WebView's `Intl` calendar support to infer a year; it displays a placeholder until native values arrive. Existing numeric-year folder names stay unchanged.

Destination changes pass through native selection flows: the system picker grants a chosen SAF tree, the application-folder choice selects a fixed Music root, and the native directory browser validates and registers a selected shared directory. A JavaScript settings payload cannot replace `treeUri` or `treeName`. Browser and application-folder commands do not accept an arbitrary path. Download addresses and Drive resource keys are removed from song-list snapshots before display.

Local file URIs are never sent to external players. `Storage.playbackUri()` validates the requested file and converts an application-owned file to a content URI through `MusicFileProvider`. The provider is not exported, allows temporary URI grants and exposes only `Music/` under the application's external files and internal files directories. Playback uses a temporary read grant and `ClipData`; other application files are outside the provider's configured roots. SAF files retain their content URIs and are shared with the same temporary read permission.

Registered shared files use the separate, non-exported `SharedMusicProvider`. Its content URI contains an opaque token for one file, with no raw filesystem path or broad shared root. Up to 64 tokens are stored in private preferences and survive provider recreation; each expires after 24 hours. Every open rechecks token validity, the registered root and current permission. Only read mode is implemented; writing, inserting, updating and deleting are rejected. Metadata is limited to a display name, size and MIME type. Temporary Android URI grants remain required for another app to open the file.

Networking uses platform certificate validation; there is no trust-all TLS manager. HTTPS redirects are revalidated, and authorization, cookies, API keys and Drive resource-key headers are removed when the redirect origin changes. API keys are encrypted in app preferences with an Android Keystore key. Application backup is disabled; no application backend or analytics endpoint is introduced.

## Build and verification

The repository contains a pinned Gradle Wrapper, Android SDK target and GitHub Actions workflow. CI runs unit tests, `lintDebug` and `assembleDebug`, and publishes an installable development APK plus test/lint reports. The owner delivery uses an R8-optimized release APK signed with a dedicated private key. The key and its recovery bundle are retained outside the repository. Release signing uses the environment variables documented in README. Debug builds on unrelated environments do not guarantee the same signing certificate and cannot update the separately signed release installation.

The recorded **1.0.0** integration verification passed **60 JVM tests**: 14 CoreRules, 15 AudioHasher, 13 SourceRepository and 18 NetClient tests. It also passed **16 instrumented tests on Android 9 / API 28**: 13 SQLite tests and three real Storage Access Framework integration tests. Both `lintDebug` and `lintRelease` completed with zero errors, and `assembleDebug` and `assembleRelease` completed successfully for that version.

The SQLite suite uses isolated databases and covers an eight-thread byte-quota race, durable reservations, day-specific refunds, Drive revisions, active catalogs, stale file identities and date filtering. The storage suite exercises Android's real ExternalStorageProvider: monthly output, filename collision handling without overwrite, readback SHA-256, cancellation cleanup and Hebrew leap-month grouping. Source and network fixtures cover parser boundaries, unknown dates, public Drive escaped payloads, revision/resource-key preservation, body-byte accounting, truncated responses, redirects, credential stripping and bounded cancellation.

The 1.0.0 debug application was launched in the Android emulator, granted a persisted SAF destination, and reopened after force-stop with its settings retained. A WorkManager indexing request successfully processed two synthetic MP3 fixtures. The actual Chromium 66 WebView exposed a layout gutter issue, which was corrected. This verification does not establish physical-device coverage, exact background execution timing, or a full live music download from an external provider through to device storage. Live provider checks verified catalog structure/parsing on the host.

Version 1.0.1 passed 67 JVM tests and 18 targeted Android instrumented tests on API 28. Added coverage includes seven `ManagedMusicDirectoryTest` cases for canonical path boundaries, three `FolderPickerInstrumentedTest` cases for launch/result handling, four `ManagedStorageInstrumentedTest` cases for application-folder writes, indexing, collision handling, cancellation, restricted sharing and internal-storage fallback, and eight `CalendarInstrumentedTest` cases for native Hebrew month/year formatting, timezones and preview consistency. The three real SAF integration tests were also rerun. See [VERIFICATION.md](VERIFICATION.md) for version-specific execution records, signed-upgrade checks and the CI reference.

The final 1.0.2 verification passed 96 JVM tests and 27 Android API 30 tests. It also passed the Gesher 0.3.0 Windows storage/picker/restart gate. That Windows gate exercised storage directly; it did not establish that catalog discovery or scheduled/manual dispatch could download a song. The same-volume scope and observed cross-drive limitation are recorded separately in [GESHER_COMPATIBILITY.md](GESHER_COMPATIBILITY.md).

Version 1.0.3 adds a real HTTPS update fixture shared by Android instrumentation and the separate Gesher compatibility app. It routes exactly two known test hosts to a local TLS CONNECT proxy, trusts only its test CA for that scoped run and retains hostname verification. The production source adapter, service/worker, transport, quota, extractor, hashes, storage and final state all execute. Audio is generated PCM WAV data. The fixture code and a fresh build-generated TLS identity are included only in `androidTest` and `compatibility`, never the shipped debug/release application. No TLS private key is committed to the repository; disposable test credentials are generated under the ignored build directory. Global proxy/TLS defaults are restored in cleanup.

The gate covers successful manual dispatch with progress and duplicate prevention, all-source failure without a false success timestamp, stop during a stream followed by a successful new update, and actual WorkManager dispatch into the automatic session. Android 35 runs the four update cases separately to cover the target platform's foreground-service behavior. A deterministic Node suite executes the shipped UI script against a small DOM/native-bridge fixture to check save acknowledgements, search pagination boundaries and unavailable download actions; it does not replace visual WebView tests. Exact executed totals, artifacts and release identity are recorded per version in [VERIFICATION.md](VERIFICATION.md).

The final 1.0.3 [CI run 46369174488](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46369174488) passed all four jobs: build/verification, 51 applicable API 30 cases, four API 35 update cases, and the Gesher Windows update/picker/restart gate. Local totals are 114 JVM and seven UI state cases. Native test helpers follow the currently resumed Activity across system recreation and wait for an actual network route before a network-dependent test. These helpers do not alter production admission rules or introduce a fixed startup delay.

The source provider fixtures are deterministic and do not download copyrighted music. Live structural checks read public catalogs and report counts/schema/date availability, without copying song descriptions into tests.
