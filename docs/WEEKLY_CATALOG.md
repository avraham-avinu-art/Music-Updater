# Weekly public catalog — implementation stage 1

- Branch push builds and tests the package from saved inputs; it never contacts music sources.
- Manual `refresh=true` or a weekly Wednesday 02:30 UTC schedule runs independent fresh source observations. GitHub only schedules a workflow once it exists on the default branch.
- Bot and Shmil refresh public catalogs; Nigun enumerates the global catalog and verifies the latest two months; News verifies three adjacent recent months without claiming fresh full historical coverage.
- Successful observations preserve older rows, exact publication dates, and same-file metadata. A failed source keeps its prior rows and coverage timestamps. All sources failing prevents generation of a new snapshot.
- The package is a verified, indexed SQLite file compressed with gzip and a versioned JSON manifest (lengths, SHA-256 checksums, schema/identity versions, per-source freshness, exact-size and duration counts). Gzip is the initial interoperable transport because Android can stream-decode it without a native dependency.
- No publication or automatic device download is enabled yet. CI candidates are downloadable artifacts; a production publisher must persist and reuse the latest verified snapshot and file inventory, and publish immutable assets before exposing a new manifest. The client needs authenticated HTTPS distribution, quota-aware download, length and hash verification, schema verification, bounded streaming decompression, and an atomic merge that preserves newer local metadata and user data.
- The app must work offline before, during and after an attempted refresh: the installed archive remains usable, source failure does not destroy data, and automatic public checks remain separate from catalog maintenance.
