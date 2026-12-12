# Google Play & App Store Listing Copy

## App Name
Bluecarrel — X4 Pro Companion

## Short Description (Google Play, max 80 chars)
Sync ebooks, reading progress & firmware with your Xteink X4 Pro over BLE.

## Full Description
Bluecarrel is the open-source companion app for the **Xteink X4 Pro** e-reader running Bluecarrel firmware.

### Key Features
* **Always-Ready Bluetooth LE Sync:** Automatically pairs with your X4 Pro using Security v2 (LE Secure Connections + HMAC-authenticated sessions), transfers EPUBs, and keeps reading progress in sync—even when the app is in the background.
* **Calibre-Web Automated (CWA) First-Class Integration:** Browse your CWA library, download books, sync KOSync progress (by ASIN, ISBN, Calibre UUID, or file hash), and upload books from other sources directly into CWA.
* **Multi-Source Book Support:** Connect OPDS 1.2 & OPDS 2.0 catalogs (with Authentication for OPDS 1.0 OAuth support for eBooks.com Bookshelf, Readino, Standard Ebooks, Project Gutenberg, and self-hosted servers), cloud folders (Dropbox, OneDrive, Google Drive, or local synced folders), Kobo libraries, or share `.epub` / `.lcpl` files from any app.
* **Readium LCP Support:** Open and transfer Readium LCP-protected publications securely (keys stored in device NVS, never in plaintext on the SD card).
* **Built-In Phone Reader & Device Controls:** Pick up reading on your phone where you left off on your X4 Pro, adjust reader settings remotely, and install cryptographically verified X4 Pro firmware updates over BLE (plus USB-C recovery flashing on Android).

## Privacy Policy URL
`https://github.com/jaymart1983/bluecarrel-app/blob/main/docs/privacy-policy.md`

## Google Play Data Safety Form Answers
* **Does your app collect or share any of the required user data types?** **No** (all server credentials, OAuth tokens, books, and reading positions stay on-device and talk directly to user-configured servers; no developer-hosted backend or analytics SDKs).
* **Is all user data encrypted in transit?** **Yes** (HTTPS enforced for all network endpoints; BLE LE Secure Connections + Security v2 HMAC).

## Google Play Permissions Declarations
* **Bluetooth (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_CONNECT`):** Required to discover, pair, and sync books/progress/firmware with the user's Xteink X4 Pro hardware e-reader.
* **Foreground Service (`FOREGROUND_SERVICE_CONNECTED_DEVICE`):** Maintains the active Bluetooth LE connection during book transfers and background reading-progress sync with the paired e-reader.
* **Battery Optimization Exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, optional user-initiated):** Allows background BLE reconnection when the paired X4 Pro wakes from sleep to sync reading progress.
* **`REQUEST_INSTALL_PACKAGES`:** Stripped completely from the `play` build flavor; app updates on Google Play are handled exclusively by Google Play.

## Apple App Store Review Notes
* Bluecarrel is a hardware companion & reader app for the **Xteink X4 Pro** e-ink reader (Bluetooth LE GATT service `6f9f0a00-9b1d-4d1f-9f53-5b6b8b3d0f10`).
* You can test library browsing and local EPUB import without hardware using the built-in Standard Ebooks OPDS preset or importing any DRM-free `.epub` from Files.
* A short hardware demo video showing BLE pairing, book transfer, and reading-progress sync with an Xteink X4 Pro is attached for App Review.
