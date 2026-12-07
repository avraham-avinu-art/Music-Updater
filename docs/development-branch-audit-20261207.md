# Development branch audit, 2026-12-07

Compared all 36 then-existing branches against the integrated candidate
`fa9030250b7aed662bc1037aed2c46ececa6187e`. A diverged branch is not by itself
proof of missing behavior: inspect the production implementation and tests.

## Product code and data

- `feature/weekly-catalog-distribution`: ten unique commits. Daily discovery,
  publishing and restoration of validated latest catalog inputs were absent from
  native production; restored in the daily-catalog-refresh candidate. The
  old client-side catalog download was only a design stage, not implemented.
  Current SizePolicyTest, CompactArchiveItemTest, sampled process peaks,
  BotRangePolicy, incremental matching, callback audio decoder, Maven mirror
  and native search/pipeline checks already cover the other substantive changes.
- `catalog-data`: intentionally distinct data-only history. First verified
  refresh 47733637148 added 15 Shmil records; total 25,850; Bot verified,
  News stopped on unexpected Google redirect, Nigun deferred by provider.
- `scan/fresh-missing-20261206`: intentionally separate scanner code and
  checkpointed file evidence; native builds import its validated observations.
  Do not merge old app code or overwrite active scan checkpoints.
- `fix/bot-upload-date-review`: included in integrated candidate, retains
  unreviewed Bot dates as evidence, not publication dates.
- `feature/catalog-search-archive`, `feature/native-idle-runtime`,
  `fix/wide-reference-layout-1.0.69`, and all release branches:
  no unique commits relative to the integrated candidate.

## Historical QA and documentation only

- `audit/kislev-5787-counts`, `audit/news-transfer-speed`:
  date-specific source count, overlap and speed experiments. Keep historical
  evidence; do not schedule downloads or transplant obsolete network scripts.
- `audit/native-reference-1.0.38`: current native workflow already runs the
  six reference layouts and captures all required states using the newer script.
- `audit/search-1.0.28`, `audit/1.0.29-verification`: legacy WebView test
  routes replaced by native instrumented tests; don't restore WebView.
- `audit/1.0.26-text-review`: useful read-only centralized text inventory;
  ported to current candidate for native text review.
- `audit/visual-review-download`, `audit/android-1.0.26`,
  `audit/ui-1.0.26`, `package-transfer/1.0.26-b4a30c0`,
  `preview/restored-design`, `recovery/inventory-47226068498`,
  `source-archive-probe-106`: historical build, transfer, recovery,
  benchmark and source experiments; no additional production-code changes
  to merge from their unique commits.
- `docs/1.0.8-download`: stale release-specific README proposal, not a
  missing current functionality. Do not merge old download links.

## Outstanding verification

- First full Drive preview pass has not established creation-date extraction.
  Do not report complete dates; continue public details UI work.
- Latest runtime metadata probe still used Range for Drive; this candidate
  changes it to bounded identity-checked public HTML and leaves unavailable
  duration unknown. Actual download path stays unchanged.
- The new catalog publisher and the complete APK build must be verified
  separately. Do not infer live availability from retained archive coverage.
- Old branches are preserved; no destructive branch cleanup.
