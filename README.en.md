# PocketServer

[Español](README.md) · **Status: source published on GitHub
(adrian0417/PocketServer), Apache-2.0 licensed (see `LICENSE`,
`NOTICE` and `docs/publicacion.md`).**

**PocketServer** is the generic platform: it turns a repurposed
old phone (or any Linux box) into a configurable home server, with
no root, no router port forwarding and no third-party accounts.
**NestStore is installed by default** as the resident files/photos
service (automatic uploads, gallery, albums and optionally
encrypted incremental backups). The rest of the catalog —Notes,
Voice, Assistant, Sensors and your own manifest-based services— can
be installed, enabled, disabled and configured as needed. Music,
Documents and Backups are NestStore features, not separate
services. It includes a complementary LAN web UI (not a full app
equivalent: complete management lives in the Android client) and
Spanish/English on the main surfaces.

| Component | Version | What it is |
|---|---|---|
| `app/` | 1.64.0 (versionCode 86) | Android Kotlin client, minSdk 29 |
| `server/` | 1.36.2 (schema v19) | Python stdlib-only server (optional Pillow), Termux/Linux |
| `services/` | — | Lightweight services guide and custom manifests |
| `shared/` | API v1 | Contract and versions |
| `docs/` | — | Install, publishing, architecture (Spanish) |
| `scripts/` | — | Build, packaging, tests, scanning |

Legacy internal identifiers (`es.redmidrive.app`, the Python
`redmi_drive` package, mDNS/QR aliases) are kept on purpose:
renaming them would break existing pairings, data and updates.

## Quick start

Server (Termux on the old phone, or Linux):

```sh
cd server
./install.sh --data-dir ~/neststore-data --check   # diagnostics, changes nothing
./install.sh --data-dir ~/neststore-data --dry-run # alias of --check
./install.sh --data-dir ~/neststore-data           # idempotent
./install.sh --data-dir ~/neststore-data --start   # listens on the LAN :8080
```

Client: install the APK on the new phone, open the app on the
same Wi-Fi (it discovers the server over the LAN, or via the
`/setup` QR) and enter the master passphrase once —it lives in
`<data-dir>/token.txt` on the server and is never printed—; a
revocable per-device token remains and the passphrase is not
stored on the client.

Full guide: [docs/instalacion.md](docs/instalacion.md) (Spanish).

## Development

```sh
scripts/test.sh            # server tests + versions + secret scan
scripts/test.sh --app      # + Android unit tests (Gradle)
scripts/build-app.sh --debug
scripts/build-app.sh --release   # APK; signed only with an external keystore
scripts/build-app.sh --aab       # store AAB; same
scripts/build-server.sh          # reproducible tarball + SHA-256
scripts/package-release.sh       # release in dist/ + SHA256SUMS
scripts/package-release.sh --with-app
```

## Security, privacy and honest limits

- Plain HTTP on the LAN: a trusted-home-network model. Do not
  expose the port to the internet without a VPN/TLS in front.
- Revocable device tokens, hashed on the server; the pairing QR
  contains no secrets. See `SECURITY.md`.
- Without root there is no real container isolation for services:
  each gets its own directory/loopback port/token but shares the
  OS user.
- A backup on the server is not an external backup until you
  download it elsewhere and confirm it.
- No telemetry, no cloud: data lives on your server and phone.
  See `PRIVACY.md`.
- License: **Apache-2.0** (see `LICENSE` and `NOTICE`);
  third-party components in `THIRD_PARTY_NOTICES.md`.
