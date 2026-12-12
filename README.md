# Bluecarrel

Android companion app that pairs with e-ink readers over Bluetooth LE — from a
zero-server phone-only setup all the way to full self-hosted libraries.

```text
Simple (phone-only):  Kindle / Kobo / Libby / OPDS / Local EPUBs ──▶ Bluecarrel app ──▶ Xteink X4 Pro (BLE)
Advanced (self-host): CWA / Shelfback / CarrelCast (HTTPS)       ──▶ Bluecarrel app ──▶ Xteink X4 Pro (BLE)
```

Supports **multi-board e-ink readers** (ESP32-S3 and ESP32-C3 — including
**Xteink X4 Pro**, **Xteink X4 Classic**, **Xteink X4 / X3**, **Paper Mono**,
**Seeed Sticky**, **M5Stack PaperS3**, and **LilyGO T5 S3 Pro**) running
[Bluecarrel firmware](https://github.com/jaymart1983/bluecarrel-firmware),
automatically adapting Phone Cast, CarrelCast, and BLE updates to the paired
reader's board and screen dimensions. With built-in **multi-board USB-C flashing
directly from your Android phone**, you can flash a stock reader without a
computer and start reading right away — no cloud account and no self-hosted
server required.

## Test builds

- **[Latest app test release (`v1.0.34-test`)](https://github.com/jaymart1983/bluecarrel-app/releases/tag/v1.0.34-test)** (download the APK on your phone)
- **[Latest firmware test release (`x4pro-20261212.2134-test`)](https://github.com/jaymart1983/bluecarrel-firmware/releases/tag/x4pro-20261212.2134-test)** (adds `.bce` encrypted Page-Books & EPUBs)
- **[Latest stable firmware release](https://github.com/jaymart1983/bluecarrel-firmware/releases/latest)**
- [All app releases](https://github.com/jaymart1983/bluecarrel-app/releases)

Leave the update page blank in **More → Updates** to track stable GitHub
firmware releases, or enable **Include test firmware releases** under **More →
Updates** to automatically check GitHub pre-releases (`-test` builds) without
manually pasting a release URL.

The builds use encrypted BLE pairing and signed firmware, so flash the firmware
first, install the app, then pair from the reader's Settings page.

## What it does

### Everyday & Phone-Only Features (no server required)
- **Phone Cast for Kindle, Kobo & Libby.** Cast pages directly from the
  **Kindle**, **Kobo**, or **Libby** apps already installed on your Android
  phone to your paired reader at its exact screen resolution (e.g. `480×800` or
  `540×960`). Includes status/nav-bar cropping, aspect-fit sharp 1-bit e-ink
  rendering, optional Accessibility page-turns & auto-reopen when you switch
  back from other phone apps, a `#000000` **OLED Black Curtain** overlay to save
  phone battery (tapping wakes the screen immediately), and offline capture into
  device-encrypted `.bce` page-books for off-grid reading.
- **Readium LCP *(Coming Soon — Certification In Progress)*.** Built-in support
  for **Readium LCP**-protected bookstore and library EPUBs (including automatic
  key retrieval from OPDS catalogs) is under active development and awaiting
  official **EDRLab LCP certification** before full public rollout.
- **Multi-Source Book Library.** Connect **OPDS 1.2 & 2.0** catalogs (with
  OAuth PKCE / Basic / Bearer auth and starter presets like eBooks.com
  Bookshelf & Readino), **Kobo**, **Cloud Folders** (Dropbox, OneDrive, Google
  Drive), local device folders (SAF), or share/import local EPUBs directly.
- **In-App EPUB Reader & Standalone Progress.** Read on your phone with
  customizable text size and dark mode, with reading positions synced
  automatically between your phone and reader.
- **Universal Device-Bound Encryption (`.bce`).** Both Page-Books and (optionally)
  standard EPUBs can be encrypted end-to-end to your paired reader's hardware
  NVS public key (ECDH P-256 + AES-256-GCM) so neither the phone cache nor a
  removed microSD card holds readable book files.
- **Multi-Board USB-C Flashing & Signed BLE Updates.** Pick your reader model
  (ESP32-S3 or ESP32-C3) and flash directly from your Android phone over a USB-C
  data cable (auto-detecting the attached chip, warning on MCU mismatch, and
  verifying with MD5) with no computer required. After initial setup, signed
  per-board firmware updates arrive automatically over Bluetooth LE (with fast
  L2CAP CoC transfers) and the reader offers **Update now / Later / Cancel**.
- **Secure Bluetooth LE Link & Background Sync.** Pair once with the 6-digit
  passkey shown on the reader (LE Secure Connections + MITM + mutual HMAC auth).
  A background foreground service syncs books, positions, and firmware whenever
  the reader is awake nearby.

### Advanced Self-Hosted Setups (optional)
- **Calibre-Web Automated (CWA):** Connect your own HTTPS CWA server for OPDS
  browsing, reader-initiated Store browsing over BLE, metadata sync, and
  `kosync` (KOReader Sync) across all your devices. See
  [docs/cwa-setup.md](docs/cwa-setup.md).
- **[Shelfback](https://github.com/jaymart1983/shelfback):** Optional automated
  library ingest into CWA with e-ink cover preparation.
- **[CarrelCast](https://github.com/jaymart1983/carrelcast):** Optional
  self-hosted remote display & encrypted page-book server. Add it as a generic
  **CarrelCast server** in **Book Sources** to preview books, adjust text size
  and DPI live from your phone, and cache full encrypted `.bce` books in the
  background without keeping your phone screen awake.

## Requirements

- Android 10 (API 29) or later with Bluetooth LE (and USB Host/OTG if flashing
  firmware over a USB-C cable).
- An Xteink X4 Pro running
  [Bluecarrel firmware](https://github.com/jaymart1983/bluecarrel-firmware) (or
  a stock X4 Pro connected over USB-C for initial flashing).
- *Optional (for self-hosted CWA):* A
  [Calibre-Web Automated](https://github.com/crocodilestick/Calibre-Web-Automated)
  server reachable over **HTTPS** (see [docs/cwa-setup.md](docs/cwa-setup.md)).
- *Optional (for CarrelCast):* A running
  [CarrelCast](https://github.com/jaymart1983/carrelcast) instance reachable
  over HTTPS or private Tailscale/LAN.

## Setup

1. **Install the APK:** download the latest `.apk` from the
   [releases page](https://github.com/jaymart1983/bluecarrel-app/releases) on
   your phone (allow **Install unknown apps** when Android prompts) and open
   Bluecarrel. Grant Bluetooth and notification permissions, and allow
   unrestricted background battery use when asked so BLE sync works in the
   background. Future app updates install directly from **More → Updates**.
2. **Flash the X4 Pro** *(first-time install on a stock reader)*: wake the
   reader and connect it to your phone with a USB-C data cable. On an unpaired
   app, tap the **USB-C** pill in the top bar (or **More → Connect over
   USB-C**) to pick the X4 Pro and tap **Flash latest over USB-C**. On an
   already-paired device, a green USB icon appears directly on your reader's
   top-bar pill (**pill → Firmware**). *(Want a 16 MB stock backup first? See
   [First install over USB](https://github.com/jaymart1983/bluecarrel-firmware#first-install-over-usb).)*
3. **Pair over Bluetooth:** on the reader, tap Power → **Settings**. In the app,
   tap **More → Bluetooth → Pair** (or **Pair** on the top-bar pill) and enter
   the 6-digit passkey shown on the reader.
4. **Choose how you load books:**
   - **Phone Cast (Kindle / Kobo / Libby):** open the **Remote** tab → **Phone
     Cast (Local Apps)**, grant Screen Capture (and optionally Accessibility &
     Overlay for hands-free page turns + OLED Black Curtain), preview your book,
     and tap **Send to Reader** to cache an encrypted `.bce` book offline.
   - **Book Sources (OPDS / Kobo / Cloud / Local / CarrelCast):** open **More →
     Book Sources** (or **More → Calibre** for CWA) to add catalogs, cloud
     folders, or a [CarrelCast](https://github.com/jaymart1983/carrelcast)
     server.
   - **Sync books:** mark any catalog book **Offline** in the **Store** tab to
     mirror it automatically to the X4 Pro over Bluetooth.
5. *Optional:* enable **Encrypt books on reader SD card** under **More →
   Bluetooth** to also wrap standard EPUBs in `.bce` device-bound encryption.

To pair again: **Forget pairing** in the app, remove the reader in Android's
Bluetooth settings, then pair as above.

If the app stops connecting after an update of the app itself, turn the phone's
Bluetooth off and on.

## Hosting firmware updates

The update page is any static HTTPS server (GitHub release downloads work). Put
the firmware image, named `bluecarrel-x4pro-<version>.bin`, next to a
`firmware.json`:

```json
{
  "version": "20260914.0032",
  "file": "bluecarrel-x4pro-20260914.0032.bin",
  "size": 4661136,
  "sha256": "6f2647312e9b52fdfddd029b905472e5936b15f64742ae8a902497d1eeb764b3",
  "signature": "3045022100…"
}
```

`version` is the firmware's build stamp (`yyyyMMdd.HHmm`). The app compares it
with the version the reader reports and offers the update when the page is
newer. `size` and `sha256` must describe `file` exactly; the app refuses an image
that does not match or is over 8 MB. `signature` is the DER ECDSA P-256
signature, in lowercase hex, over `X4FW1|<version>|<sha256>`, made with the
firmware signing key (`scripts/make_firmware_json.sh` in the firmware repo
writes it). The app refuses a manifest without one, and the reader refuses an
image whose signature does not verify.

## Build

Needs JDK 17 and the Android SDK (platform 34, build-tools 34).

```bash
./gradlew assembleRelease
```

The APK lands in `app/build/outputs/apk/release/`. Without a signing key it is
signed with the debug key, which is fine for sideloading. To sign every build
with one key (so new builds install over old ones), copy
`keystore.properties.example` to `keystore.properties` and follow the comment in
it.

When publishing a build, bump both `versionCode` and `versionName` in
`app/build.gradle.kts`; Android only offers an APK as an update when
`versionCode` increases.

### Automatic releases (GitHub Actions)

`.github/workflows/release.yml` runs the unit tests on every push to
`security-v2` or `main` and automatically builds, signs, verifies and publishes
a GitHub Release (`v<versionName>-test`, `bluecarrel-<versionName>-test.apk`,
`SHA256SUMS` and `SHA-256: …` release notes) whenever `versionName` in
`app/build.gradle.kts` does not yet have a release. Pushing a `v<version>` tag
publishes a full release; **Actions → Release Bluecarrel Android app → Run
workflow** publishes the current `versionName` on demand.

The workflow refuses to publish an unsigned or debug-signed APK. Add these four
repository secrets under **Settings → Secrets and variables → Actions** using
the same keystore that signed the build already on your phone:

- `ANDROID_KEYSTORE_BASE64` — base64-encoded keystore file
  (`base64 -w 0 keystore/x4sync.jks` on Linux, or
  `base64 -i keystore/x4sync.jks | tr -d '\n'` on macOS)
- `ANDROID_KEYSTORE_PASSWORD` — keystore password (`storePassword`)
- `ANDROID_KEY_ALIAS` — signing key alias (`keyAlias`, e.g. `bluecarrel`)
- `ANDROID_KEY_PASSWORD` — key password (`keyPassword`)

With the GitHub CLI (`gh`) on the machine that holds your keystore:

```bash
base64 -w 0 keystore/x4sync.jks | gh secret set ANDROID_KEYSTORE_BASE64 -R jaymart1983/bluecarrel-app
gh secret set ANDROID_KEYSTORE_PASSWORD -R jaymart1983/bluecarrel-app
gh secret set ANDROID_KEY_ALIAS -R jaymart1983/bluecarrel-app
gh secret set ANDROID_KEY_PASSWORD -R jaymart1983/bluecarrel-app
```

## How position sync matches books

kosync keys progress on KOReader's partial-MD5 document hash of the file
contents. The app hashes the exact file it sends to the reader, so a book sent
through the app always matches across devices. A book sideloaded by other means
matches too, as long as it is the byte-identical file.

## Store Publishing & iOS

* **Google Play (`play` flavor) & Apple App Store / TestFlight (`ios/`):** See [docs/store-publishing.md](docs/store-publishing.md) for the exact GitHub Actions secrets and one-time GCP / Play Console / App Store Connect steps.
* **Privacy Policy:** [docs/privacy-policy.md](docs/privacy-policy.md)

## License

MIT. See [LICENSE](LICENSE).
