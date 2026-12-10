# Reference 1.0.38: functional parity inventory

Reference commit: 83349146436c04779ebde601cae9a8c5558e27d8.
Native candidate: 1.0.78 (includes the concurrent 1.0.77 title-index optimization).

This is a source-level inventory, not a claim of final visual or runtime parity.
The original HTML/JS, MainActivity command handlers, AppSettings serialization,
and the current NativeUi/Store/UpdateQueue were compared. All 47 legacy
`AppSettings.apply` JSON fields found by inspection remain represented in the
current settings model. A stored field or command handler is not proof that
its UI, semantics, or persistence work. The following is the operational
verification list.

| Area | Reference behavior / settings | Current implementation and verification |
| --- | --- | --- |
| Home | Refresh, immediate download, automatic pause/resume, selected folder, usage and library counters | Native controls; keep post-selection folder change only in Settings; test actual offline/online and prepared-list reuse |
| Search | Name/date modes, Hebrew/Gregorian date pickers, sorts, original search summary, source details, stop/search-size stop, selection, preview/download | Restored summary and inline source disclosure, stop label; 40-row pages, transparent paging links, original text; test actual rows and both calendars |
| Duplicates | One preferred copy, alternate sources, preserve different recordings; priority/order/size/defer settings | Global disk-backed strong identity/Drive/MD5 grouping, before pagination; same Home representative policy; new native tests include cross-page alternate spelling, different duration, exact alias, content-only policy; do not count a naming match as verified audio equality |
| Library | Counts, live text filtering, preview/open, rescan, reset | Restore event-driven live filter (250 ms debounce), clear, physical Enter; verify local-file open, saved counts, reset without deleting files |
| Journal | Three categories, current status/timestamp, matching file, filter word/size, technical failure and retry/override | Restore status/time/extra context, correct action labels and disabled reasons; no repeated information popup for ordinary song rows |
| Sources | Four websites, enable switches, ordering, per-source counts and health; multiple Drive folders, individual enable/edit/remove, URL/name, recursion, API key | Restore reference visual order, per-folder controls and health, limit 20, removal of last folder disables Drive; serial commands merge against latest saved list; validate edits, preserve other settings |
| Schedule | Auto switch; days; hours; interval; Wi-Fi/charging; new-only vs earlier start, Hebrew/Gregorian, lookback; battery settings | Controls present; verify persistence and boundary behavior, manual versus automatic, no idle polling. Single HH:mm values are retained per later user request |
| Quotas | Daily/monthly download, renewal day, presets, general monthly limit, period usage and categories | Controls present; retain single usage summary (later request); verify all modes, limits and usage calculation |
| Filter | Fresh update preference, search retention, search size enrichment, smaller file preference + conditional priority, defer/max size, reference folder, excluded words | Controls present; restore conditional priority; optional update metadata probe defaults off; preserve unrelated saved settings |
| Storage | Folder picker, browse, permissions, app folder, Windows shared folder, month-folder mode, album folders | Controls present; Windows only desktop; verify Android SAF/file storage, Gesher picker, direct write and safe fallback |
| Appearance | Dark/dim/light; text scale; interface scale; list density | Controls present; test all values and persistence, accessibility, RTL, wide/narrow, keyboard |
| Desktop input | Mouse/touchpad scroll and keyboard | Native wheel routes to deepest visible scroll pane; regression injects real ACTION_SCROLL axes above form and result rows; physical Gesher still requires real-environment confirmation |

Intentional differences requested after 1.0.38: no WebView; native controls;
two-line song titles/details without redundant song popup; text-only paging;
full-width settings fields; status cards side-by-side; subtle background
gradients (not borders); home folder control only until first selection;
one general usage summary; schedule values on one line each; desktop-specific
settings hidden on physical Android. The hidden legacy includeUndated field
remains hidden, as in the reference. No removed features are inferred merely
from that hidden field.

Remaining evidence: run full build/upgrade/storage/archive/store/runtime and
all 12 responsive profiles for the exact current SHA; compare actual rendered
screens and scrolled settings against the reference in every theme and size.
The previous visual run used an older candidate and is not proof of this
candidate. User-approved runtime ceilings as of 2026-12-10: 80 MiB PSS for regular windows and 120 MiB for wide windows (>=760dp), with actual wide-viewport runtime verification. Keep optimizing ordinary memory use without stripping functionality. Real Gesher 0.3.5,
physical Android and SAF direct-write evidence remain outstanding. Catalog
scanner coverage is independent; no guessed metadata or duplicate scan.
