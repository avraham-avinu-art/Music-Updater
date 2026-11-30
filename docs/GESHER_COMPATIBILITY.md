# Gesher storage compatibility review

This review covers the runtime contracts used by the application and the corresponding regression work. Executed Windows and Android results, including their precise limits, are recorded in [VERIFICATION.md](VERIFICATION.md).

## Pinned runtime revisions

| Revision | Storage capability established by source |
| --- | --- |
| [Stable v0.3.0 — `e2685dc71e01122b25283ae17f5a2828bfc3f1f1`](https://github.com/gesher-runtime/gesher/tree/e2685dc71e01122b25283ae17f5a2828bfc3f1f1) | Native Windows open/save/folder dialogs behind Android document intents, the `com.gesher.documents` DocumentsProvider, durable URI grants, a primary shared volume and managed all-files access. |
| [Main — `c22882f00e86ac2f606df6d5f5e4888a2add8e8a`](https://github.com/gesher-runtime/gesher/tree/c22882f00e86ac2f606df6d5f5e4888a2add8e8a) | The same SAF tree/grant contract, further provider refinements and optional PC Storage volumes exposed through StorageManager. |

The PC Storage feature is not present in the reviewed v0.3.0 storage service. It must be detected from actual exposed volumes, not inferred from the Gesher name alone.

## WebView commands and the page policy

Stable Gesher implements JavaScript interfaces on HTTPS pages through synchronous POST requests to a reserved same-origin endpoint. Its bridge documentation explicitly states that the browser's content security policy applies to that transport. The application's former `connect-src 'none'` policy therefore blocked JavaScript-to-native commands, including the folder button. Native-to-JavaScript state publication could still render the Windows-specific label; that alone was not evidence that commands worked.

The page now uses `connect-src 'self'`, keeping every other CSP directive unchanged. Gesher handles the reserved bridge endpoint before the application resource interceptor. The latter still serves only three named local assets through GET and rejects all other requests; there is no general POST endpoint or permission to connect to external origins. The Windows CI gate invokes the actual production folder button before testing storage in the separate compatibility fixture.

Sources: [stable JsBridge transport and CSP contract](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/app/webview/JsBridge.java), [stable native WebView bridge interception](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/compat/webview/webview_host.cc).

## Native Windows folder picker

In both pinned revisions, `DocumentPicker.handles()` accepts an implicit `ACTION_OPEN_DOCUMENT_TREE` without an explicit component or package. The activity-task manager delegates it to the Windows document backend, which opens a native folder dialog. A successful choice becomes a `content://com.gesher.documents/tree/...` URI. Its encoded document ID is a canonical guest path; the application treats it as an opaque provider identifier.

The tree result offers read, write, persistable and prefix permission flags. `UriGrantsManagerService` implements taking, listing and releasing retained permissions through the durable grant store. The provider exposes document queries, creation, reads/writes, renaming and deletion through Android's DocumentsProvider contract. No all-files permission is required merely to consume a properly granted SAF tree.

The stable revision includes the single URI in both data and ClipData and assigns its MIME type. The reviewed main revision returns a single non-photo SAF URI directly in the result data. This app reads `Intent.getData()` and its permission flags, so neither shape requires a special parser or a weaker permission check.

Relevant source:

- [v0.3.0 DocumentPicker](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/server/DocumentPicker.java)
- [Main DocumentPicker](https://github.com/gesher-runtime/gesher/blob/c22882f00e86ac2f606df6d5f5e4888a2add8e8a/app/java/com/gesher/server/DocumentPicker.java)
- [Main DocumentsStorageProvider](https://github.com/gesher-runtime/gesher/blob/c22882f00e86ac2f606df6d5f5e4888a2add8e8a/app/java/com/gesher/server/DocumentsStorageProvider.java)
- [Stable durable-grant service](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/server/UriGrantsManagerService.java)
- [Native picker backend](https://github.com/gesher-runtime/gesher/blob/c22882f00e86ac2f606df6d5f5e4888a2add8e8a/compat/devsvc/devsvc_win32.cc)

The application keeps its strict SAF validation: a real tree, persisted read/write access, readable/writable directory metadata and a successful temporary write/read probe. It does not accept arbitrary `file://` results or reinterpret missing persistence as success. A failed backend may return cancellation without a URI; that is not distinguishable from normal cancellation solely from the activity result. The source review therefore does not diagnose the user's original failure without the installed runtime version and its actual result/log.

## Observed Gesher 0.3.0 cross-drive limitation

In [Windows run 46347083564](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46347083564), the native dialog selected the generated child folder `C:\Users\runneradmin\Music\MusicUpdaterSmoke-…` while the portable runtime and its profile were on `D:`. The screenshot shows that actual subfolder. Gesher then logged `A storage-volume root cannot be granted as a tree` and returned cancellation before delivering a URI to the application. Opening the dialog and canceling normally had already passed.

A source-supported explanation is the runtime's cross-drive ancestor validation. `Zygote.fromWindowsPath()` represents this C: path as `/mnt/c/...`. `DocumentPicker.blockedAndroidDirectory()` walks all lexical parents, including bare `/mnt`, and its `sameFile()` helper treats any `IOException` from `Files.isSameFile()` as a blocked match. Native path mapping recognizes `/mnt/<drive>` but not bare `/mnt`; the latter becomes an ordinary path on the runtime's own drive. If that synthetic parent is absent, the comparison against the existing primary `Android/data` directory throws. The managed-storage fixture had created that directory. The swallowed inner exception was not logged, so this particular missing-parent cause is an inference, while the cross-drive selection and provider rejection are directly observed.

Sources: [stable path conversion](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/server/Zygote.java), [stable tree and ancestor validation](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/server/DocumentPicker.java), [stable native drive mapping](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/compat/posix/src/path.cc).

The application now explains that users of Gesher 0.3.0 should choose a folder on the same drive as the runtime installation. The Windows storage/restart gate uses a dedicated real Windows folder on that drive, outside the portable runtime and profile, and reports this scope explicitly. This does not establish arbitrary cross-drive SAF support. The reviewed main revision retains the same ancestor-validation logic, so an upgrade to that revision is not documented as a verified fix. Optional PC Storage and the native browser are a separate access route, with their source/execution scope stated below.

## Primary storage and all-files access

Gesher's `StorageService` reports its primary shared directory under the runtime's data location as `media/0`. Its canonical spelling can be a Windows-backed guest path outside Android's usual `/storage` prefix. Native `/sdcard` and `/storage/emulated/0` aliases map to that shared directory. The application now accepts the exact primary root reported by the framework when Gesher is identified, while still requiring an explicitly selected subdirectory.

All-files access is implemented, not treated as a granted stub. `ExternalStorageAccess.isExternalStorageManager()` consults the real app-op/permission state and accounts for failed policy publication. The runtime's special-access settings include `MANAGE_EXTERNAL_STORAGE`. The app uses the ordinary settings intents and rechecks permission on return and during shared-file access.

Sources: [stable StorageService](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/server/Services.java), [stable external-storage access](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/server/ExternalStorageAccess.java), [special-access settings](https://github.com/gesher-runtime/gesher/blob/c22882f00e86ac2f606df6d5f5e4888a2add8e8a/app/java/com/gesher/server/SpecialAccess.java), [native path mapping](https://github.com/gesher-runtime/gesher/blob/c22882f00e86ac2f606df6d5f5e4888a2add8e8a/compat/posix/src/path.cc).

## Optional PC Storage volumes

The reviewed main revision adds an explicit Control Center setting, disabled by default. When enabled, StorageManager can expose `/storage/PC-USER` and selected `/storage/PC-<DRIVE>` volumes. The stable native Windows SAF dialog is a separate route and does not require this newer feature.

Gesher applies the PC-volume policy to operations made through those `/storage/PC-*` names. Its canonical path conversion can instead produce an ordinary host-drive guest alias such as `/mnt/d/...`. Opening that alias would not retain the PC-volume access path. The application therefore preserves the virtual volume spelling for all actual operations: browsing, creating, saving, moving, indexing, cleanup and token-based playback.

Canonical values are stored only for identity and containment checks. A registration records the selected logical path, its resolved target, the exposed volume path and the volume's resolved target. Each later access checks logical containment, canonical containment, unchanged mapping, current permission and continued platform exposure. Whole volume roots are not save destinations. Direct canonical aliases and guessed `/mnt/<drive>` browsing are not admitted.

Gesher itself enforces its protected Windows/runtime locations and current PC Storage configuration. The app does not edit that configuration or substitute a direct host alias when the runtime refuses access. It also skips application-private external-directory discovery on Gesher, since its PC volumes intentionally reject that directory-creation route.

Sources: [PC Storage contract](https://github.com/gesher-runtime/gesher/blob/c22882f00e86ac2f606df6d5f5e4888a2add8e8a/docs/pc-storage.md), [reported volume metadata](https://github.com/gesher-runtime/gesher/blob/c22882f00e86ac2f606df6d5f5e4888a2add8e8a/app/java/com/gesher/server/Services.java), [native storage policy](https://github.com/gesher-runtime/gesher/blob/c22882f00e86ac2f606df6d5f5e4888a2add8e8a/compat/posix/src/storage_policy.cc).

## Application verification scope

Version 1.0.3 extends the separate Windows fixture through `Scheduler.enqueue` and the actual foreground service/update session. A generated WAV travels over a real HTTPS connection to the production provider adapter, download engine, duplicate checks and selected Windows SAF destination. The fixture checks progress, exact SHA-256, the completed-update timestamp, byte accounting, a repeated update without another audio transfer, and persistence after a full runtime restart. Test TLS routing exists only in the compatibility/test variants. The [final Windows job 141682387750](https://github.com/avraham-avinu-art/Music-Updater/actions/runs/46369174488/job/141682387750) **passed** on source commit `38f00074da7f24614d0657afd04f87007a6044ad`. The source and selected destination were on the same Windows volume. Detailed values and later confirmation records are retained in [the Windows evidence](verification-1.0.3/gesher-results.json); broader results and boundaries are in [VERIFICATION.md](VERIFICATION.md).

Manual dispatch is independent of deferrable job admission. This does not mean Gesher lacks JobScheduler support; the change addresses the application's own manual scheduling and state handling. Automatic scheduling continues to use WorkManager and the shared update pipeline.

`SharedPathPolicyTest` includes mapped-root fixtures for virtual-name preservation, refusal of canonical aliases, traversal/sibling escapes, changed root targets, child-link escapes, protected Android paths and exact PC-volume names. A fixture also covers a mapped PC drive resolving to guest `/` while keeping that alias unavailable as an application I/O path. These are local JVM policy checks, not a Windows filesystem test.

The Android shared-storage suite is designed to cover registration persistence, rejecting a changed stored target, actual selected-directory writes and content-provider readback. Its version-specific execution status belongs in [VERIFICATION.md](VERIFICATION.md). No result from ordinary Android emulators establishes native Windows dialog behavior or a successful end-to-end Gesher transfer.


## Permanent release signing and artifact identity (1.0.4)

The official download is the non-debuggable APK in `releases/1.0.4/`, signed with the original permanent certificate (SHA-256 `bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4`, subject `CN=Music Updater, O=Music Updater`). The private key is not in the repository. The debug APK used for instrumented Android tests has a deliberately different artifact/filename and is not published as the official install.

`scripts/verify-release.py` validates the source fingerprint, APK hash and size, package/version, permanent signer, non-debuggable manifest and APK v2/v3 verification across API26–36. Windows checks the downloaded, local copied and runtime-installed `base.apk` hashes against that manifest, then requires actual runtime admission and a real app window. The separate `.compat` fixture remains a QA application, outside the shipped APK.

The reviewed stable verifier validates claimed signatures using apksig; no documented deny-debug-certificate setting was established in that runtime revision. This does not establish the behavior of a different user build or an external installation policy. The release meets the permanent-signature requirement independently; no runtime verification is disabled or patched. A user-re-signed installation carries a different key and cannot be updated in place with the original key.

Sources: [stable APK signing verifier](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/server/ApkSigningVerifier.java), [stable installer](https://github.com/gesher-runtime/gesher/blob/e2685dc71e01122b25283ae17f5a2828bfc3f1f1/app/java/com/gesher/server/Installer.java). Exact execution results belong to [VERIFICATION.md](VERIFICATION.md).
