# Verification record — מעדכן music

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

## Version 1.0.2 — shared storage, responsive layout and Gesher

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

### Signed release identity

The release package is `com.musicupdater.app`, version `1.0.2`, version code `3`, minimum API 26 and target API 35. Its application label is `מעדכן MUSIC`. `apksigner verify --verbose --print-certs` passed with the same signing certificate as version 1.0.1. The native CI jobs install the debug build of the production application source; the signed, optimized release APK is built and verified separately. The compatibility fixture is a different application and is not included in that release.

- APK size: **699,525 bytes**.
- APK SHA-256: `7d3484f423842fd14f6683a1fe65faa8629bfc2efbcb167c98530e86aedc20a4`.
- Signing-certificate SHA-256: `bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4`.

### Responsive layout checks

The four application screens were measured in a real Android API 28 WebView 66 with CDP viewport overrides. The final 16-case matrix used widths 320, 360, 800 and 1280 CSS pixels with equivalent 130% CSS font scaling; the 360 and 1280 cases used the light theme. Preliminary 320 and 360 cases also passed at normal size. This matrix did not change the device's system font scale and does not by itself certify native Android font-scaling behavior.

All measured document widths matched the viewport with no horizontally overflowing visible elements. The home action remained above the navigation bar. At 800 pixels, the wide layout used two 360-pixel columns and stacked the time/date fields within each card. At 1280 pixels, settings used two 568-pixel columns. These measurements establish responsive geometry; the actual Android font-scale and native interaction checks are recorded below.

### Android native execution

The API 28 software-emulator checks exercised the actual legacy permission denial and approval, the missing-DocumentsUI fallback and opening the native shared-directory browser. That emulator later encountered a system-server WindowManager/InputMethodManager watchdog deadlock; a local API 30 software emulator also became unstable. Neither interrupted environment is counted as a completed instrumentation suite.

The [Android native job in run 46346674102](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46346674102/job/141610994067) completed on a fresh Android 11 / API 30 emulator with KVM:

| Native check | Executed result | Scope |
| --- | --- | --- |
| Real permission, native folder and SAF UI flow | **1 passed** | Starts without all-files access; returning from Settings without approval keeps access denied; the real Settings switch grants access; the native browser creates/selects a generated directory; activity restart preserves settings; a synthetic WAV is saved and read back; DocumentsUI grants the exact selected tree; system font scale 1.3 reaches Activity resources. |
| Fresh-process revocation | **1 passed** | After the real Settings switch revokes all-files access and Android kills the app UID, a new process rejects raw shared-file access while the separately persisted SAF tree remains writable. |
| `FolderPickerInstrumentedTest` | **3 passed** | Intent contract, unavailable launchers and rejection of invalid grants. |
| `ManagedStorageInstrumentedTest` | **4 passed** | App-folder save, indexing, provider readback, cleanup and containment. |
| `StorageIntegrationTest` | **3 passed** | Actual SAF save/readback, collision/cancellation handling and calendar directories. |
| `CalendarInstrumentedTest` | **8 passed** | Native Hebrew-calendar/year, timezone and folder-preview rules. |
| `SharedStorageInstrumentedTest` | **7 passed on API 30** | Selected shared-directory and read-only playback-provider behavior. One legacy-only permission case is filtered by its maximum-SDK annotation, not counted as passed. |
| **Native total** | **27 passed, zero failures** | Two UI cases and 25 applicable existing native cases. |

The host re-enabled all-files access through the real Android Settings switch before the final 25-case suite. Both revocation and regrant reports show the actual before/after transition. No app-op injection or shell-granted document capability substitutes for approval. The `Android-Native-Verification` artifact contains the raw runner results, exact counts, permission-transition evidence and native screenshots. The font-scale report records `1.2999999523162842`; this is an actual Android setting, separate from the CSS-only responsive matrix above. The 720×1440 native screenshot at 360dp width was visually checked: branding, title, complete main button and navigation labels fit without horizontal clipping.

The shared-storage cases cover selected-volume save and collision handling, indexing, token-based SHA-256 readback, canceled-copy cleanup, registration persistence, changed mapping rejection, private/protected path rejection, read-only and expired token rejection, and playback from a previous destination. All data is generated in dedicated temporary directories; test preferences and database state are isolated or restored.

### Environment boundaries

Windows execution uses the official Gesher 0.3.0 portable runtime on a Windows 2022 CI host. The production interface, real Windows dialog, same-volume selected-tree writes and complete runtime-restart persistence passed, as recorded below. Newer optional PC Storage volume behavior is source-reviewed and covered by JVM path-policy fixtures, not claimed as executed against a newer runtime. No physical removable SD/USB storage test or full external-provider music download is claimed for this update.

On conventional emulators, a shared shortcut is usable only when the emulator exposes it to Android and the actual write/read probe succeeds. The app does not configure host sharing, change Gesher's PC Storage setting or override runtime/host permissions. The earlier external-provider and manufacturer-background-execution boundaries still apply.

### Gesher source review and follow-up

The source review compares stable v0.3.0 at `e2685dc71e01122b25283ae17f5a2828bfc3f1f1` with main at `c22882f00e86ac2f606df6d5f5e4888a2add8e8a`. Both implement the Windows-native SAF tree picker and durable read/write grants. The optional `/storage/PC-*` volumes appear in the reviewed main revision and are not assumed to exist in v0.3.0. The complete contract and source links are recorded in [GESHER_COMPATIBILITY.md](GESHER_COMPATIBILITY.md).

After that review, the shared-directory implementation was updated to preserve policy-qualified PC volume names for every I/O operation. It records the selected logical path, resolved target and platform-exposed volume identity, rejects changed mappings, and accepts Gesher's exact platform-reported primary shared location without assuming an Android-style filesystem prefix.

- **22 `SharedPathPolicyTest` cases passed** in a focused JVM run, including 11 new mapped-volume cases. These use local path/symlink fixtures and an explicit canonicalization fixture; they do not run Gesher or Windows.
- The updated storage helpers and provider **compiled against the Android 35 API** with the runtime-detection helper.
- The existing eight-case Android shared-storage suite now also checks that a changed persisted canonical target invalidates access. Its case count is unchanged.
- The complete JVM suite, debug/release lint and APK builds passed after this follow-up, as recorded above. Android and Windows execution have separate records above and below. Ordinary Android emulator results do not establish Gesher behavior.

### Windows verification

The Windows CI job downloads the official Gesher v0.3.0 portable release, verifies its pinned SHA-256, and starts a fresh isolated profile. The production application renders its Hebrew UI in a real 800×600 Windows window. Settings navigation, the Gesher-specific storage label and invocation of the actual Windows folder button are verified separately from the storage fixture.

The initial Windows runs uncovered a production compatibility issue: Gesher's same-origin XHR JavaScript bridge was blocked by the page's previous `connect-src 'none'` policy. With the policy narrowed to `connect-src 'self'`, run [46345920078](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46345920078) observed the real `Select folder` Windows dialog in the exact portable-runtime process, with its owner chain reaching the production application window. That diagnostic run did not complete storage verification because its UI Automation lookup omitted the dialog's native bottom buttons. The source contract and restricted local-asset behavior are detailed in [GESHER_COMPATIBILITY.md](GESHER_COMPATIBILITY.md).

The separate compatibility fixture uses the production storage implementation under application ID `com.musicupdater.app.compat`; its activity is excluded from the delivered APK. The [Windows job in run 46347722475](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46347722475/job/141614334755) **passed** on code commit `1eb319b1992f992e5b9d410b6329752271f02512`. Its generated folder and the official runtime were both on D:, with the folder outside the runtime and its profile. The `Gesher-Windows-Verification` artifact records these executed checks:

| Windows check | Result |
| --- | --- |
| Production Hebrew UI, Settings navigation and Gesher platform snapshot | **Passed**, actual 800×600 Windows window. |
| Actual production folder button opens the native Windows dialog and cancellation closes it | **Passed**. |
| Fixture picker cancellation preserves every setting and the existing destination | **Passed**. |
| Native Windows folder choice returns a real `com.gesher.documents` tree with persisted read/write access | **Passed**. |
| App-folder content-provider write/readback | **Passed**. |
| Selected-tree WAV writes, SHA-256 readback, same-name collision handling and monthly subdirectory creation | **Passed**. |
| Production index reads the generated audio; canceled copy leaves no pending or completed file | **Passed**. |
| Runtime commits the exact retained read/write tree grant | **Passed**, observed before shutdown. |
| Full runtime shutdown/restart preserves selected tree, settings, three file hashes and saved database rows | **Passed**. |
| Generated fixture files and empty generated month directory are removed after verification | **Passed**. |

The evidence ZIP has SHA-256 `5a2e3afff0c55ef1ae02a5f840deb0ebe7e12c2c020862bac8ff48f2716ff740`. Both `stage1_pass` and `stage2_pass` reports and the overall summary report `PASS`. These are synthetic local-storage operations; no external song download or arbitrary cross-drive capability is inferred.

The harness validates the exact native dialog class/title and runtime image or complete owner chain, operates only on its own generated `MusicUpdaterSmoke-*` directory, and observes the grant store's committed state before restarting. It does not inject permissions or modify unrelated host files. Runtime binaries are not redistributed in the repository or evidence artifacts.

#### Observed cross-drive boundary

Run [46347083564](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46347083564) passed actual production-dialog opening/cancellation and fixture cancellation with destination preservation. Selecting the generated C: child folder while Gesher was installed on D: was then rejected by the runtime as a storage-volume root; no tree URI reached the application. The screenshot confirms the intended child folder was selected. The source-supported `/mnt` ancestor explanation, explicitly distinguished from the logged evidence, is recorded in [GESHER_COMPATIBILITY.md](GESHER_COMPATIBILITY.md#observed-gesher-030-cross-drive-limitation). The subsequent storage fixture is on the runtime's volume and must not be used to claim arbitrary cross-drive storage support. The app's Gesher-specific help now states the same-drive requirement for version 0.3.0.


## Version 1.0.3 — update dispatch, recovery and comprehensive regression review

The release name is **מעדכן music**, version `1.0.3`, version code `4`. This revision replaces manual WorkManager admission with an immediate foreground service sharing the same update pipeline as the scheduled worker. It adds bounded startup feedback, exact unmet-condition messages, cancellation ownership guards and separate last-attempt/completed-update timestamps. A completed update can still contain partial results or quota-deferred downloads; the result message reports that outcome.

The review also fixes late save acknowledgements discarding newer edits, appearance/no-op saves canceling transfers, an old Drive response reactivating the previous folder, eligible historical songs hidden behind a 1,500-row display limit, full-catalog search, unavailable retry actions, hidden date-input validation and orphaned private staging files. Hebrew years use letters in both previews and new monthly folders. Existing folders are not renamed.

### Local verification

| Check | Result | Scope |
| --- | --- | --- |
| JVM tests | **114 passed**, zero failures/errors/skips | Previous 96 plus 9 live-condition policy cases, 7 Hebrew-year cases and 2 operational-settings cases. |
| UI state tests | **7 passed** | Actual shipped app.js with a deterministic DOM/native-bridge fixture; save races, hidden date input, retry availability, full-search bridge, stale publications and query limits. |
| Debug lint/build | **Passed**, zero lint errors | Debug, Android instrumentation and separate compatibility APKs assembled. |
| QA transport smoke | **Passed** | Actual NetClient over local TLS CONNECT, strict CA/hostname checks, exact 160,044-byte generated WAV. |
| QA packaging boundary | **Passed** | No fixture CA/key/assets or compatibility/test classes in production debug/release; test assets occur only in androidTest and compatibility. Disposable TLS credentials are generated only in the ignored build directory. |

The final late-canceled-session regression is part of the device gate: a task captured before Stop is delivered only after the next real update completes and must preserve its state and lastAttempt. This final admission guard is verified by the device jobs, not inferred from the earlier JVM total.

### Device and Windows execution

All four jobs in [final run 46369174488](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46369174488) **passed** on source commit [`38f00074da7f24614d0657afd04f87007a6044ad`](https://github.com/avraham-avinu-art/Music-Updater/commit/38f00074da7f24614d0657afd04f87007a6044ad). The compact [execution record](verification-1.0.3/ci-results.json) retains exact job IDs, counts and artifact hashes.

| Executed gate | Result | Evidence |
| --- | --- | --- |
| JVM, UI state, lint and APK assembly | **Passed** | [Build job 141681792116](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46369174488/job/141681792116) |
| Android 11 / API 30 | **51 passed**, zero runner-reported ignored cases | [Native job 141682387781](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46369174488/job/141682387781) |
| Android 15 / API 35 | **4 passed**, zero ignored cases | [Modern update job 141682387795](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46369174488/job/141682387795) |
| Gesher 0.3.0 on Windows | **Passed**, including an actual update and full runtime restart | [Windows job 141682387750](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46369174488/job/141682387750) |

One legacy permission-denial case is explicitly restricted to API 29 and earlier and is not applicable to the API 30 gate; it is not included in the 51. The final native evidence includes real Settings revoke/regrant reports, a persisted SAF destination, synthetic write/readback, saved settings, and a readable screenshot at font scale 1.3. All eight update reports across API 30/35 passed. Their network-readiness waits took 0–9 milliseconds; no fixed delay was added to the application. The inspected native logcats contain no application fatal exception or ANR marker during these runs.

API 30 includes two real permission/UI cases, 26 storage/calendar cases, 19 real SQLite cases and four real update scenarios. API 35 repeats the four update scenarios to exercise modern foreground-service requirements. The four scenarios cover manual start/progress/save/repeated dedup, all-source 503 failure, cancellation with recovery and theme/no-op setting preservation, and actual one-time WorkManager dispatch using automatic mode and production constraints. They also verify orphan cleanup, exact audio bytes/hash and completed-update timestamp semantics. The calendar/storage case writes a real file under a Hebrew-letter year and verifies that the pre-existing numeric-year folder is left untouched.

The Windows fixture now invokes production Scheduler.enqueue, service, source parser, transport, extraction, hashes and SAF save with a generated WAV. It checks progress, repeat-without-another-audio-request, durable lastSync and file contents after full runtime restart, in addition to the existing real Windows picker/storage checks. The fixture is a separate application and does not modify production transport code.

The Windows evidence confirms two catalog requests, one 160,044-byte audio response, nonzero transfer progress, exact readback, no repeat audio transfer, orphan staging cleanup without touching an unrelated cache file, and no pending output at completion. The [detailed Windows record](verification-1.0.3/gesher-results.json) keeps the first inspected fixture values separate from two later passing confirmations, including the final source commit. The Windows source and destination were on the same volume.

Repeated execution exposed two test-fixture readiness defects. In [run 46367259981](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46367259981), API 30 passed all 51 cases, but API 35 started its first update before an active network existed. The fixture now waits for an actual INTERNET-capable route, records the observed network and fails explicitly if it is not ready. In [run 46368103479](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46368103479), all four API 35 cases passed, but the API 30 permission test retained a destroyed Activity after Android recreated the screen. Logcat recorded the old instance being destroyed and its replacement resuming. The test now resolves and acts on the current resumed Activity in one main-thread turn, and accepts a native dialog owning focus after the permission return. Production already saves/restores the pending folder action. Neither fix skips a test, weakens TLS, nor bypasses production network/permission rules.

### Signed release identity

The delivered APK is the optimized release build of the same source commit, not the separate compatibility fixture. `lintRelease` completed with zero errors, release assembly succeeded, and APK Signature Scheme v2 verification passed with the original signing certificate. Package `com.musicupdater.app`, label **מעדכן music**, version `1.0.3`, version code `4`, minimum API 26 and target API 35 were verified. QA classes, test credentials and fixture assets are absent. Its embedded version-control record names the tested source commit. Later documentation-only commits do not alter the APK.

- File: `Music-Updater-1.0.3.apk`, 705,877 bytes.
- APK SHA-256: `0afc504e885593de872c640a6b2ddc256542c0f236f8c67ea5b6f8a6ee9e0050`.
- Signing certificate SHA-256: `bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4`.
- Machine-readable record: [release identity](verification-1.0.3/release-identity.json).

### Live metadata observations

On 2026-11-30, actual production static parsers read the public provider catalogs on the build host. Nigun returned 26 dated records (November 26–29), the News November archive returned 30 dated records (November 4–26), and Bot returned 2,712 undated records. The two dated pages therefore contained 56 records in the November 1–30 range before duplicate checks. Undated Bot entries remain excluded unless the user enables them. Endpoint URLs, measured byte counts and scope are retained in [the metadata evidence](verification-1.0.3/live-catalog-metadata.json).

A bounded HEAD-only check of one dated audio link selected by each production parser also returned HTTP 200 and `audio/mpeg`: Nigun on `nigun.pages.dev` (12,316,256 bytes), and News on `ia801400.us.archive.org` after one validated HTTPS redirect (9,092,487 bytes). No audio GET or audio body read occurred. See [route metadata evidence](verification-1.0.3/live-audio-head-metadata.json).

This is not a claim of full historical coverage or successful live third-party audio downloads. The complete transfer tests use generated audio over real local HTTPS. Physical removable-card hardware, arbitrary Windows cross-drive trees and precise background trigger times remain outside the executed scope. Existing Gesher 0.3.0 same-volume guidance still applies.


## Version 1.0.4 — range consistency, duplicate prevention, Drive albums and signed distribution

This version uses a permanent-signed, non-debuggable release APK for the Windows production gate. Previous CI artifacts named `Music-Updater-APK` contained a debug build even though the separately delivered owner APK was permanently signed. Those ambiguous artifact names are removed: `Music-Updater-QA-Debug` is explicitly for Android instrumentation; `Music-Updater-APK` is emitted only after the exact release passes its source fingerprint, size/hash, package/version and signer checks.

The user's reported installation failure after downloading an APK was not reproduced by local verification of the original 1.0.3 owner-delivery bytes. That APK passed official apksigner verification and the unmodified Gesher 0.3.0 verifier using its pinned apksig 8.13.0. It has the permanent certificate, not Android Debug. Re-signing succeeding on the user's computer is consistent with a different distribution artifact, but the user's actual downloaded bytes were not available for comparison. The new gate verifies and installs the exact distributed release bytes on Windows instead of relying on that inference.

### Implemented regression scope

- Real catalog date/source/chip filtering happens before the 1,500-row UI cap. Update counts, per-source and per-Drive-folder summaries, catalog filtering and the automatic queue follow the current range. A fixture reproduces 2,676 undated entries plus dated entries and changes from 30 days to one without re-fetching. The separate Search screen has independent title/artist and date-range requests; its results cannot activate ordinary update candidates.
- Schema 1→2 migration retains catalog, identities, usage, pending files and state while adding local metadata/acoustic cache, duplicate decision reasons and library visibility. Resetting the library hides its rows/counter while preserving files, hashes, identities and quota; only an explicit scan restores present old entries, while ordinary update indexing keeps the cleared list. Switching to content-only reconsiders metadata-only duplicates.
- Native metadata and decoded-audio fingerprint checks use synthetic WAV and AAC fixtures, not third-party music. Tests cover persisted/reopened signatures, cross-encoding comparison, distinct recordings, unreliable/short audio, cancellation and invalidating a changed local file. A real Native.command→foreground-service case must suppress a metadata duplicate before any audio request or charged byte.
- Durable successful-download snapshots are independent of the current file index and the visible Library. They retain source identity, hashes, metadata and available acoustic analysis when a file is moved, deleted or replaced. A current replacement must not inherit stale tags, while the original successful delivery remains recognizable through history. Journal and manual comparison distinguish historical evidence and its original download date; one explicitly approved retry still permits downloading again. Migration can preserve only previously available evidence, and local scans or skipped duplicates do not manufacture successful-download history.
- Drive supports 20 independent public roots with shared request/folder/item limits and failure isolation. Real storage cases require album separation, artist–album naming, persistent placement of later tracks across months and ordinary single-file behavior when grouping is disabled.
- The default network restriction is off for a new install; a previously saved true preference remains true. Invalid legacy Drive settings are repaired without losing unrelated settings or making the Settings screen unusable.
- The local vector brand has no remote image dependency. Select menus are in-page themed controls retaining the actual form values, with keyboard/focus/ARIA and viewport behavior covered by the UI state suite. The appearance card is separate from download controls; dark, light and dim are independent persisted choices. Native screenshots remain separate visual evidence.
- Monthly previews and saves use `כסלו תשפ״ז` and `11-2026`. Existing folders remain unchanged.
- Explicit selection validates and freezes up to 5,000 unique opaque IDs, chunks SQLite queries, and never falls back to downloading the whole catalog. Search selections additionally require membership in the current search request. A real bridge/TLS case checks two selected files out of three and zero catalog refreshes; a second checks historical search, a separate search destination, and unchanged automatic date settings.
- The five-screen interface keeps manual selection in Search and bulk updates on Home. Name/artist search saves under `שירים מחיפוש` with a separate album-location mapping; explicit date search uses the ordinary per-song monthly path and reuses the existing update/album directories. Library rows are compact while action targets remain usable.
- Source order is persisted and applied to discovery and the ordinary queue. New-first mode polls recent source data between files, retains the older backlog, retires outdated Drive revisions, and reapplies the original date/quota policy. Explicit selected downloads never admit these arrivals. Pure queue and native SQLite regressions cover ordering, fresh arrivals and backlog/date isolation.
- Manual Search has an explicit, token-bound duplicate comparison. Skip, force, and cancellation are separate outcomes; approval applies to one file only. Journal retries remain singleton actions, and only an explicitly confirmed duplicate retry bypasses duplicate detection. Existing files are not overwritten.
- The activity journal has distinct duplicate, repeated technical-failure, and title-filter categories. It preserves incoming-song snapshots, original reasons, resolved outcomes and, for duplicates, the matched existing file. Each category retains 5,000 events and searches before its 500-row response cap. Repeated filtered checks do not recreate the same unresolved decision.
- Technical file/site failures are counted durably and bounded at three before advancing. Transport failures, cancellation, quota and condition/window control do not increment that counter. Explicit retry resets only that song. Native fixtures exercise the real HTTPS/bridge path and later automatic deduplication.
- User title exclusions are normalized whole words/phrases with no implicit defaults. Automatic queue and catalog counts filter before the UI cap; explicit Search and journal choices may override a title rule for one song. `wordFilteredCount` is separate from date exclusions.
- Known video alternatives are excluded by source adapters and response MIME checks. The native media validator inspects every track and rejects video even when an audio track is also present, while accepting audio-only M4A. Codec fixtures are generated synthetic media.

### Local checks and native execution

The final local pass includes all journal, manual review, bounded retry, audio-only, title-filter and durable download-history changes. Earlier 217/224/257-case builds were intermediate and are superseded by this complete pass.

| Final local check | Result | Scope |
| --- | --- | --- |
| JVM tests | **283 passed**, 24 classes; zero failures, errors or skips | Source parsers, audio alternatives, dates, identity matching, queue ordering, title words, review ownership, quotas and typed retry policy. |
| UI state tests | **55 passed**; zero failures or skips | Shipped JavaScript, five screens, selected-search membership/routing, three journals, explicit duplicate decisions, historical comparison, settings races, themes, menus and title words. |
| Debug lint and assembly | **Passed**, zero errors; 18 warnings | Debug, Android instrumentation and separate compatibility APKs assembled. Warnings include dependency-update notices and existing platform/storage/bridge/resource advisories. |
| Release lint and assembly | **Passed**, zero errors; 19 warnings | Optimized release signed with the original permanent certificate. The extra release advisory concerns configured user certificate support. |
| QA packaging boundary | **Passed** | Disposable local TLS credentials and fixture classes occur only in instrumentation/compatibility packages, not production debug or release assets. |
| Signed artifact verification | **Passed** | Official apksigner verification, non-debuggable package/version, original certificate, exact APK hash/size and production-source fingerprint. |

The final native execution passed **83 applicable checks on API30** and **18 on API35**, plus the Windows Gesher job using the exact permanent-signed release APK. They include generated audio over real local TLS, Android media codecs, SQLite, system permission/picker interaction, historical duplicate prevention after deletion, and an explicitly approved re-download. The exact executed scope and final run are recorded below; compilation and the local JVM suite do not substitute for device execution.

### Version 1.0.4 signed artifact

The first complete CI execution, [run 46412242666](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46412242666), passed the build and both Android gates. Windows verified, installed and launched the exact permanent-signed bytes, then exposed a responsive lifecycle gap: shrinking from 800×600 to 360×640 emitted configuration changes `0x180`, while the manifest handled `0x40001ca3` and omitted `screenLayout`. Gesher relaunched the Activity; the visual fixture tried to navigate after a fixed 600 ms and failed during page recreation. The manifest now handles `screenLayout` alongside its existing resize configurations, and the fixture waits for the actual process-owned visible window, exact size and five accessible navigation controls on two successive observations. No assertion is bypassed.

The next run, [46413308126](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46413308126), again passed 83 API30 and 18 API35 checks. Its actual 360×640 Home, Settings and open dark-menu captures verify the resize correction. A strict Windows accessibility assertion then found the CSS selection checkmark appended to the selected option's accessible name (`כהה ✓`). Each menu option now has an explicit text-only `aria-label`; the visible checkmark, `aria-selected` and strict UI assertion remain. The existing Node menu case verifies this label contract.

Inspection also found that the first Android populated-view screenshots captured a previously drawn Home frame even though their DOM and functional assertions had passed. The QA-only capture helper now waits for actual target text, viewport bounds and ancestor opacity, then WebView visual readiness, hardware frame commit and successful PixelCopy. Sidecars retain before/after DOM observations. Those earlier four images are not evidence of the populated modal/journal appearance. This corrects the evidence capture without changing production state or fabricating screen contents.

Run [46414425297](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46414425297) again passed 83 API30 and 18 API35 checks. The corrected Android captures now show the real populated duplicate comparison and journal at font scale 1.3, with wrapped long titles and no horizontal clipping. A second capture now scrolls the actual comparison to its decision buttons, and the journal capture closes the deliberately triggered stale-token notice through its real close control. On Windows, all three narrow theme menus passed their accessibility, geometry, selected-state, keyboard and palette checks. The subsequent Search action exposed a test-helper mismatch: Chromium advertises `TogglePattern`, rather than `InvokePattern`, for real `aria-pressed` buttons. The helper now invokes the advertised pattern only on an actual focusable button; no production role or assertion was weakened.

Inspection of the actual Android 15 Home frame found a separate production issue: WebView padding did not reliably keep the HTML viewport below the status bar. A native `FrameLayout` now owns the system-bar and display-cutout padding and measures the WebView within that safe area. The final native gate measured actual screen coordinates against platform insets before and after capturing Home. The signed artifact below includes this correction; its executed inset and Windows results are recorded in the final section.

- Package `com.musicupdater.app`, version `1.0.4`, version code `5`, non-debuggable; APK Signature Scheme v2 verified.
- File: `releases/1.0.4/Music-Updater-1.0.4.apk`, **526,218 bytes**.
- APK SHA-256: `db30e80360bfa9f2f5bf2eecd10534eeb360555aeb894a78aa063d5d56ba6ed5`.
- Permanent signing certificate SHA-256: `bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4`.
- Production source fingerprint: `14c480011a9945ed25f16fb28fc226f592f41156bea0720c25d0319c1bb413a8`, 70 files, `sha256-path-nul-sha256-v1`.
- Machine-readable checks: [manifest](../releases/manifest.json) and [verification](../releases/1.0.4/verification.json). Later documentation-only edits do not alter the artifact or its production source fingerprint.

### Final executed verification

All four jobs in [run 46415983256](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46415983256) **passed** on source commit [`e7778f591773e411a47c60c6a4934e0b55b64927`](https://github.com/avraham-avinu-art/Music-Updater/commit/e7778f591773e411a47c60c6a4934e0b55b64927). The [machine-readable execution record](verification-1.0.4/ci-results.json) retains the exact jobs, counts, artifact digests, signed-release identity and measured native bounds.

| Final executed gate | Result | Evidence |
| --- | --- | --- |
| Build, logic, UI state and release selection | **283 JVM and 55 UI tests passed**; zero failures or ignored cases | [Build job 141838673367](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46415983256/job/141838673367). CI debug lint reported zero errors and 21 warnings; the local counts above belong to the local toolchain. |
| Android 11 / API30 | **83 passed**, zero runner-reported ignored cases | [Native job 141839443568](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46415983256/job/141839443568). Two permission/UI cases, 29 storage/calendar, 25 SQLite, nine policy/migration, eight acoustic/duplicate/audio-only, and ten actual update cases. |
| Android 15 / API35 | **18 passed**, zero ignored cases | [Modern job 141839443575](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46415983256/job/141839443575). Ten actual update cases and eight acoustic/duplicate/audio-only cases. |
| Gesher 0.3.0 on Windows | **Passed**, including exact signed-production installation/UI and same-core compatibility transfer/restart | [Windows job 141839443527](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46415983256/job/141839443527). |

The API30 gate excludes one explicitly API29-or-earlier permission case; that case is not counted as passed. The latest history scenario completed a download and an explicitly confirmed copy, reset the Library display, deleted every generated copy, then rediscovered the song through another provider identity. The automatic update made **zero audio requests** and recorded historical evidence with its original download date and no current path. A later native-confirmed journal retry saved another copy. Local-only indexing and skipped duplicates did not create successful history. Separate SQLite and native audio cases cover reopen, conservative migration, changed physical files and stored acoustic evidence after deletion.

The new native safe-area check passed on both platforms using a real 720×1440 window. API30 measured WebView `y=60`, height `1284`, with top/bottom insets `60/96`; API35 measured `y=48`, height `1344`, with insets `48/48`. Actual Home, populated duplicate comparison, its scrolled decision buttons and populated journal were captured after a hardware frame commit and successful PixelCopy at Android font scale 1.3. Visual review confirmed safe branding/navigation, wrapped long titles and paths, all three decision actions visible after scrolling, and no toast covering the journal. Long comparison content uses ordinary vertical scrolling.

Windows installed the **exact 526,218-byte production APK** named above: downloaded, copied and installed SHA-256 values all matched `db30e80360bfa9f2f5bf2eecd10534eeb360555aeb894a78aa063d5d56ba6ed5`. The unmodified runtime admitted its permanent signature. The production interface passed actual 360- and 800-pixel resize/navigation, all three themed menus, roles/selected state/bounds/palette, keyboard selection and Escape, name/date Search forms, the three journal categories, and opening/cancelling the real Windows chooser. Actual screenshots were reviewed; Windows journal captures are fresh empty views, while populated comparisons are demonstrated by Android captures.

The separate Windows compatibility application uses the same production core and performs the real Scheduler → HTTPS → audio validation → SAF write path with generated audio. It transferred one **160,044-byte WAV**, verified its bytes, avoided a repeat audio transfer and retained files, settings, grants and database state after a complete runtime restart. Storage collisions and cancelled-copy cleanup also passed. This fixture does not claim to run Android instrumentation inside Gesher or to be the installed production package. Windows storage coverage is limited to a folder on the same drive as Gesher.

The official `Music-Updater-APK` artifact was downloaded again from this final run. Its ZIP digest was checked against GitHub's recorded digest, and the extracted APK was byte-for-byte identical to the delivered file. Its verification report confirmed v2 signature validity, the permanent certificate, non-debuggable configuration, package/version and current production-source fingerprint. Later documentation-only commits preserve those bytes.

These tests use original synthetic audio over real local HTTPS. Physical removable cards, arbitrary cross-drive Windows trees, every manufacturer background policy and full live third-party music transfers remain outside this executed scope. Historical audio evidence that was never recorded before an old file was deleted cannot be reconstructed. Uninstalling or clearing app data removes the private download-history database; clearing only the Library display preserves it.

## Version 1.0.5 — original logo and permanent-signature upgrade verification

The original bitmap artwork is restored in the launcher, app header and settings footer. Both source PNGs were copied byte-for-byte from commit `3a8a9ab8c34e0e5dec0cb217545b7e72cf749c26`; no replacement artwork was generated. The Android 13 monochrome override was removed so it cannot replace the requested full-color image. The existing local WebView image route is restored.

### Signed release identity

| Field | Verified result |
| --- | --- |
| Package | `com.musicupdater.app` |
| Version | `1.0.5`, code `6` |
| APK size | `798238` bytes |
| APK SHA-256 | `bae03e9756a3e99ca3a1c99bc03753631c03421214b8084b6d231993dd21edf7` |
| Signer certificate SHA-256 | `bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4` |
| Signer subject | `CN=Music Updater, O=Music Updater` |
| Debuggable | `false` |
| Signature schemes | Verified v1, v2 and v3 |

The original private release key was reused. No signing-key rotation occurred. The certificate matches the verified 1.0.4 predecessor. API 26–36 verification covers v2/v3; an additional API 23 verifier pass validates the JAR/v1 signature and confirms its signer matches. This extra verification does not change the application's minimum supported Android API 26.

The inspected 1.0.4 production APK already had a valid permanent v2 signature. The user's local installation error was not reproduced or attributed to a confirmed cause. Adding v1/v3 support and testing an actual same-signer upgrade strengthens compatibility and evidence; it does not establish what caused the original local failure.

### Executed local checks

- Release assembly and its release lint gate completed successfully.
- All 55 existing UI contract tests passed, including exact original bitmap hashes and asset routing.
- All 12 new release-publication guard tests passed: missing/stale manifest, debug identity, wrong signer, altered predecessor and invalid version progression are rejected before publication.
- An actual `preReleaseBuild` invocation without signing credentials failed with the required permanent-key error.
- The delivered APK passed ZIP integrity checks; its packaged `assets/brand-logo.png` exactly matches the restored source PNG, and its UI version is 1.0.5.
- `verify-release.py --require-release` verified the current APK, matching source fingerprint, and actual 1.0.4 predecessor. The report is committed beside the release.

The CI distribution path now requires a permanent-signed release and cannot use a development fallback. Development APKs remain explicitly marked as QA artifacts for the existing Android instrumentation gates.

### Completed CI for 1.0.5

[Run 46424754272](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46424754272) passed build, Android API 30, Android API 35 and Gesher 0.3.5 on Windows. The first API-30 attempt hit the unchanged AAC analysis time budget in two tests; rerunning only that failed job passed all eight audio tests without changing code or relaxing assertions.

The Windows gate installed the exact permanent-signed `bae03e97…21edf7` APK, then used a separate disposable profile to install 1.0.4, save an actual light-theme preference, and update to 1.0.5 without uninstalling. Settings and database hashes were preserved; the updated application launched and restored the selected theme. This is observed runtime evidence for 1.0.5, not a substitute for the 1.0.6 gates below.

## Version 1.0.6 — requested catalog, appearance and ShirBot corrections

The Home/Library split is restored to the actual 1.0.3 source after the user corrected the intermediate location clarification: Home contains the catalog with all/new/downloaded chips, and Library retains saved files. Home contains no remote song-search input or date-search fields. Journal is a separate bottom tab; existing Search, saved-file actions and journal decisions remain. The dim setting keeps its stored value while its label becomes **אפור כהה**. The quota unit and filter input receive explicit directionality. The original bitmap logo stays unchanged; licensed local Varela Round/Yellowtail fonts implement the requested wordmark.

ShirBot updates and date searches use advertised overlapping Hebrew-month archive pages. Unknown legacy Bot rows cannot enter an automatic queue through undated inclusion. Monthly membership and stable first-observed identities are accepted atomically with the catalog; baseline observation, later additions, pending backlog and successful-download history remain distinct.

### Public archive evidence

[The isolated read-only HTTP check](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46427780396) returned HTTP 200 for the archive index and an advertised month. It confirmed 23 server-rendered month links and 54 server-rendered rows with stable Drive IDs in the current month. The actual production Jsoup parser/provider read those captured responses successfully, including repeated ordinary scans and an independent date search with no snapshots. No live audio was requested. Full metadata and precise scope are in [shirbot-archive.json](verification-1.0.6/shirbot-archive.json).

### Local verification before release

Targeted source/parser tests passed (58 JVM cases). Date/queue regressions passed (24 JVM cases), and all instrumentation sources compiled, including real SQLite schema migration/snapshot cases and six new production-ICU calendar tests. The full local JVM suite passed all 301 tests with no failures or skips; `lintDebug` and all Android instrumentation sources compiled. The signed artifact and runtime results are recorded after release verification.

### Signed 1.0.6 artifact

The local release assembly and release lint gate passed. The APK is non-debuggable, retains the permanent certificate, and verifies with v1/v2/v3. Its bytes, package/version, exact source fingerprint, predecessor certificate/version and packaged original PNG plus both fonts were checked.

| Field | Verified value |
| --- | --- |
| Version | `1.0.6, code 7` |
| APK SHA-256 | `88c09f9863174ccadd70954b6cbe3b2152da2971b884c39c0961ff76aa1097b9` |
| APK bytes | `904621` |
| Certificate SHA-256 | `bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4` |
| Source fingerprint | `5f285d6bbf8f4d1507a2d5c5eb2b569a06ce9cfe4dd264e8255c3afe311094e8` |

All 60 UI state regressions and 12 release verification guards pass. Final copy removes the obsolete ShirBot undated opt-in wording; monthly archive records display their month, and the generic undated control explicitly applies to other providers.

### Runtime verification follow-up

The first 1.0.6 candidate, source commit `80533af9f78b4969af414a61b80497b87949655d`, ran in [run 46435151106](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46435151106). Build verification passed 301 JVM and 60 UI checks, and API 35 passed all 18 native update/audio cases. The actual WebView loaded both packaged fonts and showed the pending Home catalog before transfer and two saved Library files afterward.

API 30 completed permission, 35 storage/calendar, 25 SQLite and 14 of 15 policy/migration checks before a stale assertion failed: it still expected two legacy undated Bot records to become eligible after enabling generic undated inclusion. The corrected policy test requires those records to remain excluded and verifies the exact catalog/queue contents before and after completing the dated item. Existing positive controls for undated entries from Nigun and Drive remain; no test was skipped or removed.

Windows installed and launched the exact permanently signed candidate, and passed all three 360-pixel theme-menu checks. The new appearance helper then performed one immediate accessibility lookup after returning to Settings and failed before waiting for that screen's control tree. The test helper now re-acquires the control within its existing eight-second budget before focus/visibility checks; subsequent bounds, RTL, fonts and value assertions remain unchanged. Failure diagnostics also include edit/spinner controls. The initial run did not reach its upgrade check and is not cited as upgrade proof.

Visual review of the API-35 images also found that the selected Library and Settings labels wrapped their last letter at Android font scale 1.3. Only the selected navigation label's added bold weight was removed: the labels now retain the same width as the unselected labels that fit. All six complete labels, their font size/scaling, touch targets and active color/icon indicator remain. The production APK was rebuilt and permanently signed after this one-declaration CSS change; the final artifact identity above supersedes the first candidate.

### Final executed 1.0.6 verification

All four gates in [run 46437260472](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46437260472) **passed** on source commit [`126d0ba288c3fc7ff131af75d6dabab342e5388e`](https://github.com/avraham-avinu-art/Music-Updater/commit/126d0ba288c3fc7ff131af75d6dabab342e5388e). The [machine-readable record](verification-1.0.6/ci-results.json) retains exact jobs, attempts, artifact hashes, native counts, production appearance measurements, upgrade proof and release identity.

| Executed gate | Final result | Evidence |
| --- | --- | --- |
| Build, UI state and release guards | **301 JVM, 60 UI and 12 release-guard checks passed** | [Build job 141912460228](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46437260472/job/141912460228). Debug lint and development/test assembly also passed; the permanently signed artifact was independently verified. |
| Android 11 / API 30 | **95 passed**, zero runner-reported ignored cases | [Native job 141916350032](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46437260472/job/141916350032). Two permission/UI, 35 storage/calendar, 25 SQLite, 15 policy/migration/snapshot, eight audio and ten actual update checks. |
| Android 15 / API 35 | **18 passed**, zero ignored cases | [Modern job 141916350145](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46437260472/job/141916350145). Ten actual update cases and eight audio checks. |
| Gesher 0.3.5 on Windows | **33 checks passed** | [Windows job 141913583070](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46437260472/job/141913583070). Actual signed-production install, UI, upgrade and native chooser, plus same-core synthetic transfer/restart. |

The final Android captures were visually inspected on both API levels at font scale 1.3. The selected Library and Settings names now remain on one line, with all six complete navigation labels visible. Home shows the populated read-only catalog before transfer; Library shows the two selected files after they are saved. Both actual WebViews report loaded Varela Round and Yellowtail font faces in the header and footer. Native safe-area checks, existing duplicate decisions and the standalone Journal still pass.

Windows installed the exact **904,621-byte**, permanently signed release recorded above. Its installed hash and upgrade hash both match the delivered APK. Actual 360- and 800-pixel observations verify the loaded fonts, final Home/Library split, all three theme menus, input/menu RTL, six navigation targets, Search forms and Journal categories. The quota box measures **208 pixels**, retains value `500`, and reports the exact text `MB ליום` with the measured RTL unit order. The exclusion field is right aligned. Header/footer, quota and exclusion screenshots were reviewed.

The upgrade fixture installed 1.0.5 in a separate disposable profile, selected the light theme through the actual UI, stopped the runtime and recorded settings/database hashes. It then installed 1.0.6 **without uninstalling** and verified all four retained files before launching the new version. After launch, the application restored the previous light theme. This distinguishes installation-time file preservation from the legitimate schema migration performed after launch. The separate compatibility application also completed its synthetic HTTPS transfer, duplicate prevention and full-runtime-restart checks.

The first API-35 attempt failed while downloading the Android SDK system image (`Error on ZipFile unknown archive`), before an emulator or app test started. The first API-30 attempt passed every date/storage/SQLite/policy check, then hit the existing `analysis budget exceeded` condition in two audio cases. The relevant decoder, fingerprint, duplicate-detection and test files are byte-for-byte identical to the earlier passing revision. Only those two failed jobs were rerun; both then passed. No production code, fixture assertion or analysis budget was changed for the retry. Build and Windows success were retained across attempts.

The final official `Music-Updater-APK` artifact was downloaded from this run. Its GitHub ZIP digest and CRC checks passed, and its APK matched both the repository release and the directly delivered file byte-for-byte. The ZIP contains only the APK and its verification report; the direct APK download requires no extraction. Later documentation-only commits preserve the verified source fingerprint and APK bytes.

These are actual emulator/Windows tests using original synthetic audio. The live ShirBot archive and metadata probes validate discovery, month parsing and available fields without downloading live third-party music. Physical devices, removable hardware, arbitrary cross-drive Windows folders and every manufacturer's background scheduling remain outside this executed scope.

## Version 1.0.7 — Music Shmil source and release verification

The new **מיוזיק שמיל** provider reads the public server-embedded catalog from `https://music.newsupdates.click/`, preserves the displayed upload day, and imports supported audio links only. Its independent source switch, priority, Search integration, saved-range counts and ordinary queue are covered by the same native policies as the other sources. The exact former four-source priority migrates by appending the new provider; existing relative priority and other preferences are preserved.

### Executed build-host checks

- **313 JVM tests passed** with zero failures, errors or skips, including 11 new Music Shmil parser/source cases and a source-priority migration case.
- **61 UI-state checks and 12 release-verification checks passed**.
- Debug and release lint passed, and the production release, Android instrumentation and separate Gesher compatibility packages assembled successfully.
- The production parser read the verified live HTTP response: 998 records, 909 supported audio rows and **900 unique audio files**. It excluded 82 video rows, one PDF, one blank title and five missing or unsupported audio links. The November 29, 2026 date request returned only the six corresponding uploads. All accepted rows had usable upload days; no audio body was downloaded. See [metadata observations](verification-1.0.7/live-musicshmil-metadata.json) and [production parser results](verification-1.0.7/live-musicshmil-parser.json).
- One direct MP3 route returned HTTP 200 and `audio/mpeg` to a HEAD-only probe. One older advertised Drive route returned 404 after its official redirect; that single unavailable link is retained in the evidence and is not generalized to other files.

### Release identity and official verifier

The signed artifact is `releases/1.0.7/Music-Updater-1.0.7.apk`, **906,311 bytes**, SHA-256 `dab531a181162d26fa23c1da1d4dcdcffb27832b4e2f106ec6f41084baecb4d4`, version code **8**. The production-source fingerprint is `c27f7d238942464b237350afd8a09b393a2f55ef1b326b379ddd7a8e773affb5` over 77 files. Its permanent certificate remains `bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4`; v1, v2 and v3 verify, and the APK is not debuggable. The verified upgrade predecessor is the final 1.0.6 release.

The [signature audit](verification-1.0.7/signature-audit.json) records the published release identities, unchanged official Gesher verifier and pinned apksig library, and public installer error branches. The exact official verifier accepted the new APK with one signer and no errors or warnings.

[Run 46459386786](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46459386786), source `07093cf1471284dcbbff6b8abb2913f535d301ea`, passed its build and Windows gates. All 33 Windows assertions passed on Gesher 0.3.5, including installation of the exact release and upgrade from the final 1.0.6 without uninstalling, preserving settings and database bytes. The downloaded distribution ZIP passed CRC and digest checks, and its APK matched the committed 906,311-byte release exactly.

That run **did not pass the complete Android gates**. API 30 completed all 16 policy/migration cases, including the new Music Shmil case, then stopped because the harness still expected 15. API 35 passed six of ten update tests but failed three focused-WebView capture assertions and one native-dialog accessibility observation. The log recorded creation of that dialog. The next revision corrects the strict policy count and connects the accessibility observer before launch, with bounded focus readiness and failure diagnostics; those changes do not retroactively make this run pass. See the [recorded results](verification-1.0.7/ci-results.json).

The permanent signing identity and verification policy are unchanged. A successful artifact-verification result describes the tested bytes and verifier; it is not a diagnosis of an arbitrary device installation.

## Version 1.0.8 — Hebrew date ranges, branding and compact journal

Hebrew calendar controls now use strict Android ICU conversion in both update settings and Search. ISO dates remain the canonical filter bounds. The default new date search runs from the current Hebrew month's first day through local today; native snapshots refresh untouched defaults and preserve edited or submitted criteria. Focused UI checks cover the Hebrew default, month rollover, blank-date recovery, calendar round trips, leap/common Adar, short-month adjustment, incomplete draft blocking and independent settings. Six new real-ICU instrumentation cases cover canonical dates, actual month lengths, invalid input, locale/timezone behavior, year bounds and adjacent month/year boundaries. All 20 calendar cases passed in the API-30 storage/calendar stage described below.

The Hebrew brand word now shares its color and visual treatment with the existing music word. The approved original bitmap files remain byte-identical. New Android launcher exports retain the complete tile within the adaptive safe circle; [icon geometry](verification-1.0.8/icon-export-report.json) is analytical evidence, not a runtime launcher screenshot. Journal rows start compact and expose full details/actions through their summary. State tests verify expansion preservation, category isolation and keyboard-focus restoration. The native duplicate-journal journey now captures both collapsed and expanded rows and verifies that expansion starts no download.

### Executed build-host checks and artifact

- **316 JVM tests**, **70 UI-state checks** and **12 release guards** passed with zero failures; debug/release lint and release, instrumentation and compatibility assembly succeeded.
- The final APK is **1.0.8**, version code **9**, **880,299 bytes**, SHA-256 `b37339e83ab7469e98da95d27649dd1d06ac213fde2f8dcd7fea8431a22ba6f5`.
- Its production fingerprint is `8822c7b9623212e71025d6ce70552c8389786de12fcc378c9bb5b3b12961b9fe` over 83 files. Production inputs remained unchanged during the build.
- It is non-debuggable and retains the permanent certificate `bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4`, with verified v1/v2/v3 signatures and the final 1.0.7 predecessor. The exact official Gesher verifier accepted it with one signer and no errors/warnings.
- The native WebView asset allowlist explicitly includes the new packaged calendar stylesheet. No broader asset or network permission was added.

See [build-host results](verification-1.0.8/build-host-results.json) and [release verification](../releases/1.0.8/verification.json) for the build and signing evidence. Runtime results are recorded separately below and in [CI results](verification-1.0.8/ci-results.json).

### CI results and recorded Android-30 retry

[Run 46464258447](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46464258447) tests source commit `fc9c3c600f0bde1646dcce98a825b70e52f1e6f4`. **All required gates passed after an unchanged retry of the API-30 job.** Successful build, Windows and API-35 results were retained; the first API-30 failure remains recorded below.

| Gate | Observed result | Executed scope |
|---|---|---|
| Build and release guards | **316 JVM, 70 UI-state and 12 release-verification checks passed** | [Build job 142008483802](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46464258447/job/142008483802); lint, test-package assembly and verification of the committed signed release. |
| Android 15 / API 35 | **18 passed**, zero runner-reported ignored cases | [Modern job 142009736240](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46464258447/job/142009736240); ten actual update cases, four acoustic fingerprint cases, three duplicate-integration cases and one audio-container case. |
| Gesher 0.3.5 on Windows | **35 checks passed** | [Windows job 142009736190](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46464258447/job/142009736190); exact signed-release clean installation, production UI, native chooser and upgrade, plus the separate same-core compatibility application's synthetic transfer/storage/restart checks. |
| Android 11 / API 30, successful retry | **102 passed**, zero runner-reported ignored cases | [Native job 142014039277](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46464258447/job/142014039277); two UI/permission cases, 41 storage/calendar cases, 25 SQLite cases, 16 policy/migration/snapshot cases, eight audio cases and ten actual update cases. |
| Android 11 / API 30, first attempt | **90 passed, two failed; ten update cases not reached** | [Native job 142009736306](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46464258447/job/142009736306); the UI/permission, storage/calendar, SQLite and policy stages passed, as did six of eight audio cases, before the gate stopped. |

The two first-attempt API-30 failures were `AcousticFingerprintInstrumentedTest.sameRecordingMatchesAcrossWavAndTwoAacBitratesAndContentDescriptor` and `DuplicateDetectorInstrumentedTest.wavAndAacSignaturesSurviveDatabaseReopenAndChangedFilesInvalidateCandidates`. Both reported `analysis budget exceeded` during AAC analysis after approximately 12.006 and 12.004 seconds, respectively, reaching the existing **12,000 ms production wall-time budget**. Only the failed API-30 job was rerun, with the same source, build artifacts, fixtures, assertions and analysis budget. The retry passed every applicable case, including both previously failing audio cases and all ten actual update cases. The initial failures remain part of the result; the retry does not establish their underlying runtime cause.

The successful API-30 artifact (**15401605648**, SHA-256 `528d4fca685c2823ef3caa79b5ef6fb2fa4de00ec67a552d0439fdeb4ebfe78a`) passed ZIP integrity validation. Its `counts.json` reports **102 passed and zero runner-reported ignored**, and the raw storage output independently confirms all **20 calendar cases**. One existing permission-denial case is declared for API 29 or earlier and is therefore outside this API-30 run; that platform exclusion and its bound were unchanged.

### Signed production installation, calendar UI and upgrade

Windows installed the exact **880,299-byte** release with the SHA-256 recorded above. The pinned official Gesher 0.3.5 runtime accepted its signature under the normal verification policy. In addition to that real installation, the build-host check ran the exact official Gesher verifier with its pinned apksig library: one signer, no errors and no warnings. That verifier selected v3; independent Android `apksigner` checks establish v1/v2/v3 validity. See the [public verifier audit](verification-1.0.7/signature-audit.json) for the source and library identities.

The upgrade fixture installed the permanent-signed **1.0.7** release, selected and saved the light theme through the actual UI, stopped the runtime and recorded the settings/database hashes. It then installed **1.0.8 without uninstalling** and verified identical bytes for `settings.xml`, the SQLite database and its WAL/SHM files before relaunch. The new application then restored the saved light theme. This demonstrates installation-time file preservation and a successful relaunch using the existing settings.

At both **360 and 800 CSS pixels**, actual production UI interactions selected **2 Adar II 5784**, observed canonical ISO **2024-03-12**, switched to Gregorian display and back, and retained the same date. Search initially used **2026-11-11 through 2026-11-30**, the Hebrew-month start and local current day of this run. The current-month preset restored that range. Settings edits were restored without saving, and the persisted date range, calendar preference and recent/range mode remained unchanged. Native conversion and DOM geometry observations supplement the eight inspected calendar viewport captures; the captures focus the first endpoint, while the recorded range checks cover both endpoints. No actionable clipping or overlap was observed at either width.

The same production checks verified loaded bundled Varela Round and Yellowtail fonts, six navigation targets, Home and Library contents, all three theme menus, the compact `MB ליום` control and right-to-left input/menu behavior. API 35 and the successful API-30 retry produced actual Activity-window captures of the populated compact journal and its expanded actions at font scale 1.3 and 360 CSS pixels. Across Windows and both Android API levels, 26 actual PNGs were visually reviewed with no actionable findings; the 800-pixel Windows journal captures contain empty categories, so populated journal layout is only claimed at the inspected 360-pixel width. The existing duplicate journey verified that expanding the row starts no download and that its action remains reachable above navigation. All ten update cases passed, including the focused-WebView captures and actual native confirmation-button checks. The in-app logo and wordmark were reviewed in runtime captures; Android launcher exports retain separate analytical geometry evidence, without claiming an executed launcher or Windows file-icon screenshot.

### Distribution integrity and limits of coverage

The run's official `Music-Updater-APK` artifact (**15398489713**) was downloaded independently. Its ZIP SHA-256 is `3870b07b70f01b150223307994a3f0fd0d6c918825596235bf78f88eb0c6f65a`, matching GitHub's digest, and every ZIP entry passed CRC validation. It contains only `Music-Updater-1.0.8.apk` and `Music-Updater-1.0.8-verification.json`. The extracted APK matches the committed release byte for byte, and its certificate was independently read from the APK. The direct APK link needs no extraction.

Android instrumentation uses the QA package built from the same production source with loopback services and original synthetic audio. Windows separately exercises the exact signed production package for installation, UI and upgrade, and the compatibility package for synthetic transfer and persistence. These results do not cover physical devices, every Android manufacturer's scheduling behavior, arbitrary cross-drive Windows folders or every Gesher version. Documentation-only updates preserve the verified production fingerprint and APK bytes.
