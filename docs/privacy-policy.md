# Bluecarrel Privacy Policy

*Effective date: December 2026*

Bluecarrel is an open-source companion app for the Xteink X4 Pro e-reader. We do not operate a central user database, display ads, or sell or share personal data.

## Data the App Accesses and How It Is Used

* **Bluetooth Low Energy (BLE):** Used solely to discover, pair with, and communicate directly with your Xteink X4 Pro e-reader (transferring ebooks, syncing reading progress, adjusting reader settings, and installing signed firmware updates). On Android 12+, Bluetooth scanning uses `neverForLocation`; no location data is collected.
* **USB Host (Android only, optional):** Used only when you connect an ESP32-S3 e-reader over USB-C to flash firmware or configure automatic BLE pairing.
* **Books, Metadata, and Reading Progress:** Stored locally on your device. When you choose to connect an external source—such as your own Calibre-Web Automated (CWA) server, an OPDS catalog (e.g., eBooks.com, Readino, Standard Ebooks), a cloud folder (Dropbox, OneDrive, Google Drive), or Kobo—Bluecarrel communicates directly from your device to that service over HTTPS.
* **Credentials & Tokens:** Server passwords, OAuth access/refresh tokens, BLE trusted-host secrets, and unlocked Readium LCP content keys are stored locally in your device's app-private storage (Android DataStore / app-private files; iOS Keychain / app sandbox) and are never transmitted to any Bluecarrel-operated server.
* **Public Book Metadata Lookups:** When CWA is not connected and a sideloaded book lacks metadata, Bluecarrel may query public book catalogs (Open Library and Google Books) using the book's title, author, or ISBN to populate local metadata.

## Analytics, Crash Reporting, and Third Parties

Bluecarrel includes **no third-party analytics SDKs, advertising trackers, or telemetry beacons**. Optional crash logs or power logs from your X4 Pro are retrieved only when you explicitly request them in Diagnostics and stay on your device unless you choose to share them.

## Data Deletion

Because all data is stored locally on your device, you can delete all Bluecarrel data at any time by clearing the app's storage or uninstalling the app (and removing any paired host on your X4 Pro).

## Contact

For privacy questions or support, open an issue at https://github.com/jaymart1983/bluecarrel-app/issues.
