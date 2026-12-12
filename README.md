# Bluecarrel

Android companion app that links e-readers to your own ebook library over
Bluetooth. It keeps the reader's library, reading positions and firmware in sync
with your own server.

```text
Kindle (optional: shelfback) ──▶ Calibre-Web Automated (HTTPS) ──▶ Bluecarrel app (this repo) ──▶ Xteink X4 Pro (Bluecarrel firmware)
```

Currently supports the **Xteink X4 Pro** running
[Bluecarrel firmware](https://github.com/jaymart1983/bluecarrel-firmware), with a
[Calibre-Web Automated](https://github.com/crocodilestick/Calibre-Web-Automated)
server as the library. If you also want books from a Kindle pulled into CWA
automatically, see [shelfback](https://github.com/jaymart1983/shelfback).

No DRM handling, no Xteink cloud. The app talks to your server and your reader,
nothing else.

## Test builds

- **[Bluecarrel app test release](https://github.com/jaymart1983/bluecarrel-app/releases/tag/v1.0.21-test)** (download the APK on your phone)
- **[Latest firmware release](https://github.com/jaymart1983/bluecarrel-firmware/releases/latest)**
- [All app releases](https://github.com/jaymart1983/bluecarrel-app/releases)

Leave the update page blank in the app's settings to get the latest firmware release. Update page URL, if you set it by hand (tap and hold to copy):

```
https://github.com/jaymart1983/bluecarrel-firmware/releases/latest/download/
```

The test builds use encrypted pairing and signed firmware, so install the firmware first, then the app, then pair from the reader's Settings page.

## What it does

- **Bluetooth link.** Pair once with the passkey shown on the reader. The link is
  bonded and encrypted, and the app and reader prove a shared secret to each
  other on every connect. After pairing the app connects only to that reader.
  The reader shows the phone's name.
- **Library.** Browse and search your Calibre-Web Automated catalogue (OPDS).
  Books you mark offline are downloaded to the phone and mirrored to the reader.
  Removing one removes it from both. If the book is open on the reader, the app
  asks first, then closes it on the reader and removes it.
- **Reading now.** The book open on the reader is marked in the app.
- **Positions.** Reading progress is written to the kosync (KOReader sync)
  endpoint of your server while you read, so KOReader on other devices picks up
  where the X4 Pro left off, and the other way round.
- **Updated books.** When Calibre changes a book the reader holds, the new file is
  sent and the reader keeps its place.
- **Background sync.** A Bluetooth scan wakes the app when the reader is nearby,
  and a foreground service keeps the link while connected, so sync works with the
  app closed.
- **Store on the reader.** The reader can browse the catalogue itself; the phone
  answers its requests over Bluetooth.
- **Firmware updates (Bluetooth & USB-C).** Over Bluetooth, the app checks an
  update page for a newer reader build, downloads it, checks its SHA-256 and
  sends it with its signature. The reader installs only signed, newer builds and
  asks **Update now / Later / Cancel**; Later installs the next time it sleeps.
  Automatic download can be switched on in Reader settings. For first-time
  install on a stock X4 Pro or recovery without a computer, **Firmware → Install
  over USB-C** flashes the ESP32-S3 directly from your Android phone over a
  USB-C data cable and verifies the write with MD5.

## Requirements

- Android 10 (API 29) or later with Bluetooth LE (and USB Host/OTG if flashing
  firmware over a USB-C cable).
- An Xteink X4 Pro running
  [Bluecarrel firmware](https://github.com/jaymart1983/bluecarrel-firmware) (or
  a stock X4 Pro connected over USB-C for initial flashing).
- A [Calibre-Web Automated](https://github.com/crocodilestick/Calibre-Web-Automated)
  server with OPDS and kosync enabled, reachable from the phone over **HTTPS**.
  Plain `http://` is refused, including on a LAN or VPN. See the full
  **[Calibre-Web Automated setup guide](docs/cwa-setup.md)** for exact proxy,
  auth, and `curl` verification steps.

## Setup

1. **Install the APK:** download the latest `.apk` from the
   [releases page](https://github.com/jaymart1983/bluecarrel-app/releases) on
   your phone (allow **Install unknown apps** when Android prompts) and open
   Bluecarrel. Grant Bluetooth and notification permissions, and allow
   unrestricted background battery use when asked (needed so BLE sync works with
   the app closed). Future app updates can be installed directly from **More →
   Updates**.
2. **Flash the X4 Pro** *(first-time install on a stock reader)*: wake the
   reader and connect it to your phone with a USB-C data cable. On an unpaired
   app, tap the **USB-C** pill in the top bar (or **More → Connect over
   USB-C**) to pick the supported X4 Pro in the USB picker and open
   **Firmware**, then tap **Flash latest over USB-C**. On an already-paired
   device, a green USB icon appears directly on your reader's pill in the top
   bar (**pill → Firmware**). *(Want a 16 MB backup of stock firmware first, or
   prefer flashing from a PC? See
   [First install over USB](https://github.com/jaymart1983/bluecarrel-firmware#first-install-over-usb).)*
3. **Configure CWA:** follow [docs/cwa-setup.md](docs/cwa-setup.md), then open
   **More → Calibre** and enter your server URL (must start with `https://`,
   origin only, for example `https://books.example.com`) and your Calibre-Web
   account. The OPDS catalogue and kosync both use it. The account is sent only
   to that server.
4. **Pair over Bluetooth:** on the reader, tap the Power button to open the
   Control Centre and tap **Settings**. In the app, tap **More → Bluetooth →
   Pair** (or **Pair** from the top bar pill) and enter the 6-digit passkey the
   reader shows in Android's pairing dialog.
5. **Sync books:** browse your CWA catalogue in the **Store** tab and mark books
   **Offline** — they download to the phone and mirror to the reader
   automatically.
6. *Optional:* set a custom firmware **Update page** under **More → Updates**
   (see below). Leaving it blank uses
   `https://github.com/jaymart1983/bluecarrel-firmware/releases/latest/download/`.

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
