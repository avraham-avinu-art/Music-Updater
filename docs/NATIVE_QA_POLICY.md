# Routine native QA policy

Routine builds use all 14 existing Android/viewport profiles in dark mode. The fixed 1.0.38 build, full scroll screenshot captures and alternate-theme comparison are no longer automatic publication requirements. The optional visual workflow is manual only and takes one requested display case plus an existing candidate run ID and source SHA. The old reference can be rebuilt only when that comparison is explicitly requested.

Each routine run still verifies the current catalog, unit tests, lint, APKs, native runtime/resource budgets, storage, database/search, upgrades, online transfers and permanent signing. The routine QA gate requires exactly 29 successful jobs (before publication), or the original full legacy matrix for historical releases. No failed or missing job is treated as a pass.

Responsive QA may reuse evidence only when the complete source/harness/toolchain, exact catalog inputs and normalized APK payloads are identical to an independently executed successful dark matrix. Only the disposable QA fixture certificate/signatures and generated archive build timestamp are normalized; fresh online and upgrade tests remain compulsory. The date is also part of the fingerprint. Missing evidence triggers the actual responsive jobs. No general source-change heuristic is used to suppress tests.

Obsolete runs of the same native workflow on the same branch are cancelled automatically. Catalog refresh jobs remain independent.
