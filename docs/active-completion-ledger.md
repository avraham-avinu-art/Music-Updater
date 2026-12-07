# Active completion ledger - 2026-12-07

This is a durable engineering checklist, not a claim of completion. Do not close an item without its actual result and evidence. Update this file as work progresses. Do not rely on ChatGPT scheduled tasks for execution; GitHub workflows are independent, and the current conversation checks their results directly.

## Latest verified baseline
- v1.0.98-native-preview: signed release, full native QA success 47765694255 and main 47778774578. Native main e201a533bbf5ca73451b6d648328918a347488ca.
- v1.0.99: build, memory, pipeline and archive/store/storage tests passed; eight responsive jobs failed on empty-state note raster comparison (47778789386). v1.0.100 compares like-density vector renders and uses ImageView's native resource/tint path. Verify all jobs, do not waive failures.
- Catalog-data f8031d51b416a746dab740593212c08a397ee3ce: 25,850 identities, +15 Shmil, verified by SQLite. Bot no new IDs in refresh; News retained due redirect to unexpected origin; Nigun provider cooldown. Current refresh not complete across all four.
- Scan checkpoint 8302e547dc9f46cac227331e1363631c34b394b6: 2,629 of 10,466 Drive identities attempted, 2,408 sizes verified in pass, zero verified dates, zero audio requests. Actual metadata denial after restart (not simply download quota). Respect metadataRetryAt; never bypass rate limits or access controls.

## Open, prioritized
1. All-source recent catalog refresh: complete News and Nigun, validate newest dates and per-source new counts; preserve historical rows and provenance. Investigate published source URLs for 404s, not repeated blind retries. Independent daily refresh and metadata scan must consume the newest validated snapshot.
2. Complete exact sizes and creation/upload days for every Drive record, including existing audio measurements. Solve public details pane using the normal publicly exposed controls; previous HTML attempts yielded no date, browser preview did not load. No Google account, API key, private RPC or guessing timestamps. Distinguish provider metadata and media cooldown; separate date-size and duration; no full audio download to obtain duration. Report source-by-source actual coverage. Preserve existing values when new evidence absent.
3. Review Bot upload date vs publication day: unassigned-to-month historical 7,511 and month-only 2,726; analyze clusters, matches to month and independent exact source identities. Do not set unverified publication date; one canonical user-facing date only after review.
4. Fill all missing verified durations and sizes across sources after provider restrictions. Keep old measurements, verify file/revision, no invented values; smaller sources first for missing measurement phase; full date/size pass must not stall behind dead links.
5. Catalog distribution to device without APK: implement a separately validated snapshot download, signed manifest or equivalent trusted provenance, exact schema/integrity/hash check, no rollback, atomic merge/replacement, preserve local observations/queue/history, no mandatory first-launch import, respect schedule/network/user settings, test offline and interrupted updates on API30/35. Not implemented yet.
6. Finish exact v1.0.38 native visual parity (all screens/themes/widths, spacing, colors, switch/back, subtle card gradient, no WebView). Use actual comparison screenshots, not just capture success. Centralize remaining user-facing text (334 candidates need review, not all are UI strings). Preserve Hebrew RTL, date order, MB adjacency, action state/empty-state artwork and home folder choice only before selection.
7. Verify functional behavior on all supported paths: selected download does not rescan; direct target where supported and safe temp/rename fallback; correct online/offline labels; local-first search on Home and Search; new file metadata; no duplicate cross-source results before download; correct quotas and Hebrew months; avoid repeated network/size checks; no activity when paused/offline/outside window; notification/cancel. Existing tests are evidence for tested cases only; don't claim complete manual parity.
8. Performance: strict idle/search-return PSS <=50 MiB, Swap=0, no renderer, idle CPU near zero. Preserve measured improvements; test large retained history, transfer timings, cache/SQLite compaction. Android11/15 and upgrade preserving history/settings; Gesher unavailable, report as unverified.
9. Release: full native test gate, signed artifact, immutable tag, validated latest catalog, verify checksums and provenance, update release manifest, merge exact tested code to main without losing scan/data branches.
10. Historical branch audit docs/development-branch-audit-20261207.md; check new commits against integrated code before releasing. Do not restore obsolete WebView or overwrite independent scan checkpoints.

## Acceptance
Each item must identify exact code revision, run/report, observed result, remaining blocker or next independent task. A green workflow with a partial or blocked provider result is not complete coverage. Do not report completion just because a workflow is queued.


### Real desktop feedback — 2026-12-07

User screenshots at 1366x728 show remaining issues in the settings, Home, library, journal and sources screens, with navigation icons separated from labels. 1.0.105 restores the 1.0.38 journal two-column breakpoint (1000dp), equalizes paired library/journal cards including incomplete last rows, and uses a 2:1 desktop source grouping with a 2x2 site grid at 1200dp. Home uses reduced spacing when the desktop window is short; the normal scrolling paths remain. The three-column source layout and 1168dp content cap are intentional desktop adaptations, not claims of pixel-identical reference parity. The 1366px Android test remains a surrogate for Gesher on Windows. Catalog entries shown without duration/size remain unresolved metadata and are not repaired by visual changes. Do not close these issues until build, QA, and actual Gesher behavior are verified.


### Manual date search and desktop layout feedback (1.0.106)

The user supplied a 1366x728 desktop screenshot and a modal asking to include month-only Bot records for Dec 4–7, 2026. The archive cannot certify daily publication dates for all records. Manual searches now default to excluding uncertain month-only partial-range entries, with an inline explicit opt-in only when the local archive reports such an overlapping month. Verified dated rows and complete months remain included; automatic-update choices are isolated. The historical automatic-update tolerance is unchanged, but manual date ranges no longer silently expand by up to five days. Wide search forms use less vertical padding; sort/reset share one row. Actual Windows/Gesher remains to be verified. Separate candidate branch preserves the running 1.0.105 QA rather than cancelling it again.


### Desktop modal and search-toolbar feedback (1.0.107)

Screenshots reveal fixed 280dp empty alternate-source list height and always-visible disabled pagination, a full-width choice popup, edge-to-edge API-key entry, a wide clock dialog and search result heading hidden after automatic scrolling. Alternative rows now measure to content within a viewport cap, paging appears only when available, generic wheel events are supported in the alternative list, wide dialogs and dropdowns have width caps, input has inset margins, API keys are LTR, and wide search no longer automatically scrolls past the result toolbar. The 1.0.104+ separate hour/minute controls remain in wide layouts. Width caps are intentional desktop adaptations; verify real Windows/Gesher and small-screen regressions before closing.


### User's 41-item feedback — first implementation batch (1.0.108)

Implemented in code (pending QA): #3–5, #10–14, #15 source-count duplicate suppression where matching==eligible, #16–17, #18, #19–25, #26, #29–30, #32–35, #36 (compact field and explicit tap for IME; verify resume), #37 (new defaults only; preserve existing settings), #38–41. #40 uses the actual existing verified 420x141 WebP (Git blob 75f64c19275b31448e644cd8c0cd26109d539a9d), shown once without the old dual drawing and outer background. Actual packaged asset and Gesher rendering still require QA. #2 compact dialog is already in 1.0.107; selecting alternatives is pending. #1, #6–9, #27–28, #31 require separate functional/visual work. Do not mark any item fully verified until tests and real desktop verification. The exact border and card dimensions are chosen desktop adaptations, not literal pixel parity.

### Functional second batch (1.0.109)

#2, #6, #7, #27–28 and #31 implemented pending QA: compact scrollable alternative selection with one chosen file per group; persistent folder scan inventory including legacy roots, contextual actions and scoped cancellation; offline/online preview affordance; bulk download resolves eligible IDs from the entire retained search instead of visible 40 rows and processes IDs in bounded chunks; storage grouped by destination, permissions, organization and album behavior. Additional centering and keyboard resume correction. No full build or device verification yet. #1, #8 and #9 remain separate tasks. Existing 5000 manual selection limit preserved; full search operation accepts the existing search-source capacity and must not enqueue unrelated catalog rows. All candidate revisions remain subject to exact QA and release gate.
