#!/usr/bin/env python3
"""Generate disposable TLS credentials for QA APKs, never for production or git.

Requires Python 3 and OpenSSL, both available on the pinned Ubuntu CI runner.
Each invocation creates new RSA keys and a two-day CA/server certificate. Only
the server key and public certificates enter ignored app/build output; the CA
private key and CSR are deleted with the temporary generation directory.
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    options = parser.parse_args()
    project = Path(__file__).resolve().parent.parent
    build = (project / "app" / "build").resolve()
    output = options.output.resolve()
    expected = build / "generated" / "qa-assets"
    if output != expected:
        parser.error("QA credentials may only be generated under app/build/generated/qa-assets")
    openssl = shutil.which("openssl")
    if openssl is None:
        raise SystemExit("OpenSSL is required to generate fresh QA-only TLS credentials.")
    os.umask(0o077)
    temporary = build / "tmp"
    temporary.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="ephemeral-qa-tls-", dir=temporary) as directory:
        scratch = Path(directory)

        def run(*arguments):
            result = subprocess.run([openssl, *arguments], cwd=scratch, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            if result.returncode:
                # The commands never emit private material: all key output goes
                # straight to temporary files. Do not print command arguments.
                raise SystemExit("OpenSSL QA generation failed in " + arguments[0] + ": "
                                 + result.stderr[-2000:])

        run("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", "ca-key.pem")
        run("req", "-new", "-x509", "-key", "ca-key.pem", "-sha256", "-days", "2",
            "-subj", "/CN=Music Updater ephemeral QA CA - never production", "-out", "ca.pem",
            "-addext", "basicConstraints=critical,CA:TRUE,pathlen:0",
            "-addext", "keyUsage=critical,keyCertSign,cRLSign")
        run("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", "server-key.pem")
        run("req", "-new", "-key", "server-key.pem", "-subj", "/CN=music-updater-fixture.test", "-out", "server.csr")
        (scratch / "extensions.cnf").write_text(
            "basicConstraints=critical,CA:FALSE\n"
            "keyUsage=critical,digitalSignature,keyEncipherment\n"
            "extendedKeyUsage=serverAuth\n"
            "subjectAltName=DNS:nigun.pages.dev,DNS:music-updater-fixture.test\n",
            encoding="ascii")
        run("x509", "-req", "-in", "server.csr", "-CA", "ca.pem", "-CAkey", "ca-key.pem",
            "-CAcreateserial", "-days", "2", "-sha256", "-extfile", "extensions.cnf", "-out", "server.pem")
        for host in ("nigun.pages.dev", "music-updater-fixture.test"):
            run("verify", "-CAfile", "ca.pem", "-purpose", "sslserver", "-verify_hostname", host, "server.pem")
        destination = output / "update-fixture"
        destination.mkdir(parents=True, exist_ok=True)
        for name in ("ca.pem", "server.pem", "server-key.pem"):
            os.replace(scratch / name, destination / name)
        (destination / "README.txt").write_text(
            "Generated for this QA build only; expires after two days. Not an app signing identity. "
            "Only androidTest and compatibility consume this ignored build output. The local test "
            "server retains standard TLS/hostname checks and only accepts its two exact fixture hosts. "
            "The ephemeral CA private key has been discarded.\n", encoding="utf-8")
    print("Generated fresh ephemeral QA TLS credentials in ignored build output.")


if __name__ == "__main__":
    main()
