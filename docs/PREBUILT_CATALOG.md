# Prebuilt historical archive

The APK contains only the finished `catalog-ready-20261203.db` for the public archive. The three raw snapshot inputs are build-host files under `catalog-seed/`. `generateHistoricalCatalog` parses them with the production source adapters, writes normalized search keys and date coverage, and validates the database and source counts before packaging. The application copies the ready database file verbatim into its writable app-private database directory when it is absent. It does not parse the source snapshots or build indices on the device. Earlier archive versions merge ready SQLite rows only on upgrade; the independent download database remains untouched.

Coverage is a statement of verified capture, not a claim that every upstream record has a precise date. Shir Bot retains Hebrew-month precision and undated feed records. Nigun's broad monthly data was captured but not marked fully covered by the input index; unverified date intervals still require live completion. User-configured Drive folders are not public snapshots and are not bundled. Newly observed records are saved to the local archive by the source adapters.

Build: `./gradlew :app:generateHistoricalCatalog :app:assembleDebug`. The first task fails if any of the four source counts falls below its documented minimum or the database integrity check fails.
