# Native runtime CI — December 5, 2026

1.0.39 native preview, commit a8663001f2a6cdc1732503fcc3be9c9b78b687f8:
- Android 11 clean release: all four instrumentation tests and six memory gates passed.
- Android 11 upgrade: large history, retained schedule, metadata and saved bytes passed; all eight PSS gates passed.
- Android 15 clean release: all four instrumentation tests passed; after enabling airplane mode the release UI assertion failed. The prior harness did not preserve a fresh hierarchy and Android route snapshot at that point. Do not conclude either emulator-only failure or app-only failure from this evidence.
- Android 15 upgrade: online memory and library gates passed; disconnect assertion failed before independent upgrade checks.
- The earlier Android 11 run had 275 search results in its UI hierarchy, but the detailed source status consumed visible list space. The following preview compressed the summary and passed.

This commit adds event-only network reconciliation, robust actual-route and fresh UI checks, failure screenshots, CPU gates on both paths, and independent upgrade integrity checks. The same CI build produces both clean-test and upgrade candidates. No threshold is relaxed and no failed gate is suppressed.
