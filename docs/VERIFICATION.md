# Verification record — מעדכן MUSIC

This record distinguishes executed automated/emulator checks from external-provider and physical-device coverage. Test fixtures contain synthetic metadata and synthetic audio bytes.

## Version 1.0.0 — recorded execution

The following results belong to version 1.0.0. Later changes have a separate section below.

### Automated results

| Suite or build step | Executed result | Coverage |
| --- | --- | --- |
| `CoreRulesTest` | 14 passed | Time windows, dates, canonical identities and safe filenames. |
| `AudioHasherTest` | 15 passed | Exact file identity, MP3 identity across supported tag changes, format detection and malformed input. |
| `SourceRepositoryTest` | 13 passed | Scoped HTML parsing, multi-track posts, unknown dates, Drive revisions/resource keys and public listing decoding. |
| `NetClientTest` | 18 passed | Response-byte reservations/refunds, EOF and failed reads, hard quotas, truncation/size bounds, redirects, credential removal and cancellation. |
| **JVM total** | **60 passed** | Real production methods with deterministic fixtures; HTTPS transport tests use in-memory connections without network access. |
| `StoreInstrumentedTest` | 13 passed on Android 9 / API 28 | Real SQLite transactions, concurrent quota reservation, persistence, refunds, Drive revisions, active catalogs, stale identities and filtering. |
| `StorageIntegrationTest` | 3 passed on Android 9 / API 28 | Real SAF writes, collision handling, SHA-256 readback, cancellation cleanup and Hebrew leap-month folders. |
| **Android instrumentation total** | **16 passed** | Android emulator with the platform document provider; these are not mocked storage APIs. |
| `lintDebug` / `assembleDebug` | Passed; zero lint errors | Development build. |
| `lintRelease` / `assembleRelease` | Passed; zero lint errors | Release build. |

The SQLite concurrency case uses eight threads competing for a shared quota. Network tests verify that cancellation can disconnect a request waiting for headers, using bounded latches rather than real network timeouts.

### Native application checks

The debug APK was installed and launched in an Android 9 / API 28 emulator. The following interactions were exercised:

- The packaged Hebrew interface rendered in the device WebView.
- Android's system picker selected a destination and granted persisted read/write access.
- Saved settings survived force-stop and reopening.
- A WorkManager indexing operation processed two synthetic MP3 files in the selected directory.
- The actual Chromium 66 WebView revealed a layout gutter problem; the stylesheet was corrected for that environment.

The final signed 1.0.0 release APK was also installed cleanly on the same emulator and launched successfully without a recorded application crash. A physical tap on the main update action opened Android's native folder picker, confirming that the R8-optimized JavaScript/native command bridge remained functional. That APK requires Android 8.0 / API 26 or later and targets API 35. APK Signature Scheme v2 verification passed with a dedicated RSA-3072 signing key. Its SHA-256 is `4ca32e66b32f4ab45b951ae8e9254bc64c673a5f92ba12b57934bd3f70385d7a`.

The SAF suite writes to the real ExternalStorageProvider and reads saved bytes back for a SHA-256 comparison. It also confirms that different contents requesting the same filename do not overwrite the first file, that a canceled copy cleans up its temporary document, and that Hebrew leap-month grouping distinguishes the two Adar months.

#### Storage issue found and fixed

On the tested provider, `renameTo()` could move a document successfully and then report failure while looking up its old document ID. The application now looks for the expected final-name document only if the original document no longer exists. Recovery requires both the expected length and the exact full-file SHA-256. This avoids accepting a different pre-existing file as a completed download.

### Source integration evidence and limits

Host-side live structural probes successfully parsed the built-in HTML/JSON catalogs and publicly accessible Drive folder data. They checked item/schema/date availability without importing live song text into fixtures. These probes verify discovery/parsing, not the complete Android download pipeline.

The current implementation retains these explicit boundaries:

- Nigun historical coverage can be partial when the source exposes only its latest page. Blog archives are traversed with a page bound.
- Bot items generally lack publication dates and remain excluded from bulk downloads unless the user enables undated items.
- Drive date filtering uses modification time, with creation time as fallback; these are not music release dates.
- Public Drive HTML can provide an incomplete listing. The optional API-key path supports official pagination for public content. Private Google-account OAuth access is not implemented.
- Duplicate prevention compares exact file/audio content. MP3 metadata changes are handled where supported; reencoding, trimming or audio edits are not perceptually matched.
- The byte budget includes catalog and audio response bodies and excludes HTTP/TLS/network-stack overhead.
- WorkManager scheduling is deferrable and constrained by Android. Emulator checks do not establish exact execution minutes or continuous background operation across every manufacturer.

No physical-device test or full end-to-end live music transfer from an external provider to Android storage is claimed here. Source accessibility, provider download quotas, removable-card behavior on other devices and manufacturer battery restrictions remain environment-dependent.

### CI reference

An earlier GitHub Actions run was verified successful for commit `9069306`: [Android build run 46332618105](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46332618105). That run is an identified historical result; it does not by itself certify later commits containing the final regression and interface changes. The test/build results above record the 1.0.0 local integration checks. The repository's Actions page exposes the status for each subsequently pushed commit.

## Version 1.0.1 — readability, appearance, calendar and storage updates

The system-picker flow now handles launch failures and validates returned tree access before changing the destination. Normal cancellation preserves the previous choice. A native dialog offers retry or the application's Music folder when selection fails; the application folder is also an explicit settings choice. Its uninstall behavior is explained before selection.

The application folder uses a fixed external application-files Music directory, with an internal Music fallback when necessary. Local operations enforce canonical path boundaries, and external playback uses a restricted FileProvider with temporary read grants. Arbitrary application files and arbitrary local paths are not exposed through this mode.

The interface now uses the display name **מעדכן MUSIC**, a music-note/down-arrow logo, plain Hebrew copy, larger text and a selectable light appearance. Android font scaling is respected. Narrow time controls stack vertically, and the fixed navigation surface is opaque.

The Hebrew folder preview is computed by the same Android ICU formatter that names saved folders. The preview no longer asks WebView to infer a Hebrew calendar/year, and existing folder names are preserved.

### Executed regression coverage

| Suite | Executed result | Coverage |
| --- | --- | --- |
| JVM suite | **67 passed** | The previous 60 cases plus seven canonical-path cases in `ManagedMusicDirectoryTest`, including traversal, sibling-prefix collisions and file/directory/root symlink escapes. |
| `FolderPickerInstrumentedTest` | **3 passed** | Tree-picker intent/grant flags; missing, restricted or nonconforming launchers; rejection of invalid/read-only results while preserving existing persisted permissions. |
| `ManagedStorageInstrumentedTest` | **4 passed** | Application-folder writes, indexing, filename collisions, FileProvider SHA-256 readback, canceled-copy cleanup, private-path rejection and internal Music fallback when external storage is unavailable. |
| `StorageIntegrationTest` | **3 passed** | Actual SAF provider writes and readback, filename collision handling, cancellation and calendar folders. A real selected SAF grant was present. |
| `CalendarInstrumentedTest` | **8 passed** | August/November 2026, exact year transition, leap/common-year month names, device/fixed-offset timezone behavior, locale independence, preview/save equality and unknown dates. |
| Android instrumentation total | **18 passed on Android 9 / API 28** | The ten picker/storage checks completed in 4.84 seconds; the eight ICU checks completed in 0.924 seconds. |
| Debug and release build/lint | **Passed, zero lint errors** | Both installable variants and the test APK were assembled. Release uses the original signing certificate. |

The final code commit `f91d603abac3a1c5c7b30c43e7f91f383637d33c` passed [GitHub Actions run 46337675662](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46337675662), including JVM tests, debug lint and APK assembly. The native checks below were performed separately on the emulator.

The delivered release is version `1.0.1` (version code `2`), application ID `com.musicupdater.app`, with Android 8.0 / API 26 as its minimum. APK Signature Scheme v2 verification passed, using the same signing certificate as 1.0.0. The 419,830-byte APK has SHA-256 `b4fbdf77f01527f0e84b3b8de78182638129ac11fd4b535aeff97621d52b399e`.

### Executed native compatibility checks

- The original missing-picker failure was reproduced by disabling DocumentsUI in the emulator. The old release showed an error with no alternative destination.
- A signed upgrade from 1.0.0 to 1.0.1 succeeded, with the settings file byte-for-byte unchanged immediately after installation.
- With DocumentsUI disabled, the new native dialog offered application-folder selection, retry and cancel. Cancel preserved every setting. Acceptance created the managed Music folder, preserved unrelated settings and survived force-stop/relaunch.
- After DocumentsUI was restored, the regular picker opened again. Cancel preserved the prior destination; selection saved a persisted SAF tree grant. The SAF integration tests then ran against that grant.
- The exact Android app label and new launcher icon were checked. At 360dp and font scale 1.3, readable text and real scrolling were verified. The initial home action was moved above the fold by removing a redundant subtitle; time fields were stacked after an actual AM/PM clipping issue was found.
- Light appearance was selected through the real settings UI on the final signed release. The native status/navigation icons, settings controls and application-folder confirmation dialog used the matching light colors. Both full time values remained visible at 360dp and font scale 1.3.
- Saving light appearance together with Hebrew monthly folders succeeded. After force-stop/relaunch, the settings file was byte-for-byte identical and the home screen reopened in light appearance.
- The final release's Hebrew folder preview visibly showed `5787-03 כסלו` for November 30, 2026, matching the native formatter used when saving files.

These checks were performed on an Android 9 / API 28 emulator. No physical-device test or complete external live-music transfer was performed for this update; the external-provider limitations described above remain unchanged.

## Version 1.0.2 — native shared-directory browser

This version adds a native directory browser, explicit platform storage-permission handling, selection of Android-visible shared directories and recognized emulator-share shortcuts. Shared destinations are registered by native code and checked against canonical path boundaries. Playback uses a separate read-only provider with expiring per-file tokens; the existing application-folder FileProvider is not broadened.

### Executed automated results

These full-build results were recorded after the Gesher mapped-volume, network and Windows filename changes.

| Suite or build step | Verified result | Scope |
| --- | --- | --- |
| JVM suite | **96 passed, zero failures** | CoreRules 14, AudioHasher 15, SourceRepository 13, NetClient 18, ManagedMusicDirectory 7, SharedPathPolicy 22, NetworkRules 4 and WindowsFileName 3. |
| `SharedPathPolicyTest` | **22 passed**, included in the JVM total | Registered roots, descendants, traversal, sibling-prefix collisions, symlink escapes, protected Android directories, virtual PC-volume paths and changed mappings. |
| `lintDebug` | **Passed, zero errors** | Current debug source and manifest. |
| `assembleDebug` | **Passed** | Installable debug APK built. |
| `assembleDebugAndroidTest` | **Passed** | Android instrumentation APK built; assembly alone does not establish that its tests passed. |
| `assembleCompatibility` | **Passed** | Separate application ID and test-only activity for Windows execution; excluded from the production APK. |
| `lintRelease` / `assembleRelease` | **Passed** | Release APK built and signed using the existing application key. |

### Native execution pending

The following are planned targeted runs, not completed results:

| Environment | Planned scope | Execution status |
| --- | --- | --- |
| Android 9 / API 28 | 26 cases: FolderPicker 3, ManagedStorage 4, SAF StorageIntegration 3, Calendar 8 and SharedStorage 8. | **Pending** |
| Android 11 / API 30 | 25 applicable cases from the same suites; the single legacy-only permission-denial case is intentionally excluded by its SDK annotation. | **Pending; one expected legacy-only skip** |

The eight `SharedStorageInstrumentedTest` cases exercise shared-volume save and collision handling, indexing, token-based SHA-256 readback, cancellation cleanup, native registration persistence, rejection of unregistered/private/protected paths, legacy permission denial, token persistence across provider recreation, read-only/expiry/URI validation and playback from a previously selected destination. They use generated audio fixtures and dedicated temporary directories. The suite preserves and restores the pre-existing native registry keys and uses an isolated SQLite database.

Native permission dialogs, operation with DocumentsUI unavailable, signed-release installation and browser interaction require separate execution evidence. The earlier 1.0.0 and 1.0.1 records do not certify these new paths.

### Environment boundaries

No Windows host machine, real Windows folder mapping or physical removable SD/USB storage has been tested for this version at this point. On conventional emulators, a shared shortcut is useful only when the emulator exposes it to Android and the actual write/read probe succeeds. Gesher has a separate documented integration: its framework opens a native Windows folder dialog for the standard Android tree-picker intent and returns a persisted SAF capability. The app does not configure Gesher's PC Storage setting or override runtime/host permissions. The existing limits on live external-provider downloads and physical-device coverage remain unchanged.

### Gesher source review and follow-up

The source review compares stable v0.3.0 at `e2685dc71e01122b25283ae17f5a2828bfc3f1f1` with main at `c22882f00e86ac2f606df6d5f5e4888a2add8e8a`. Both implement the Windows-native SAF tree picker and durable read/write grants. The optional `/storage/PC-*` volumes appear in the reviewed main revision and are not assumed to exist in v0.3.0. The complete contract and source links are recorded in [GESHER_COMPATIBILITY.md](GESHER_COMPATIBILITY.md).

After that review, the shared-directory implementation was updated to preserve policy-qualified PC volume names for every I/O operation. It records the selected logical path, resolved target and platform-exposed volume identity, rejects changed mappings, and accepts Gesher's exact platform-reported primary shared location without assuming an Android-style filesystem prefix.

- **22 `SharedPathPolicyTest` cases passed** in a focused JVM run, including 11 new mapped-volume cases. These use local path/symlink fixtures and an explicit canonicalization fixture; they do not run Gesher or Windows.
- The updated storage helpers and provider **compiled against the Android 35 API** with the runtime-detection helper.
- The existing eight-case Android shared-storage suite now also checks that a changed persisted canonical target invalidates access. Its case count is unchanged.
- The complete JVM suite, debug/release lint and APK builds passed after this follow-up, as recorded above. Native and Windows execution remain pending in this record. Ordinary Android emulator results must not be represented as Gesher execution evidence.

### Windows verification harness

The Windows CI job uses the official Gesher v0.3.0 portable release, verifies its pinned SHA-256, and starts a fresh isolated profile. It launches the production UI, then a separate compatibility fixture using the production storage implementation. The fixture checks real Windows folder-picker cancellation and selection, durable read/write grants, generated-audio save/readback, collision handling, indexing, cancellation cleanup and retained access after a full runtime restart. The harness waits for the actual grant store to commit before restarting and automates only the dialog owned by its own runtime process. Its execution result will be recorded here after the CI run; adding the job alone does not establish compatibility.
