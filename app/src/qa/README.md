# Local update fixture

This source set supplies test code only to `androidTest` and the separately
identified `compatibility` APK. It is excluded from the production application.

The TLS server binds localhost and accepts only its two exact fixture hosts. It
uses ordinary certificate and hostname validation, generated WAV bytes and a
process-scoped proxy that is restored after each scenario.

No TLS certificate or private key is kept in source control. Before either QA
variant merges assets, `generateQaTlsAssets` runs
`scripts/generate-qa-tls.py` with Python 3 and OpenSSL. Every invocation creates
fresh RSA keys and certificates valid for two days, verifies both hostnames,
and writes only ignored `app/build/generated/qa-assets/update-fixture` output.
The temporary CA private key is deleted. Production `debug` and `release`
variants do not depend on that task and do not include its assets.

Rebuild a QA APK before running it if its generated certificate has expired.
