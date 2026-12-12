# Store Publishing Setup (Google Play & Apple App Store)

This guide covers every GitHub Actions secret and one-time console step required so CI can build, sign, and publish **Bluecarrel** automatically to **Google Play** (`.aab`) and **Apple TestFlight / App Store Connect** (`.ipa`).

> **Security rule:** Never paste keys, passwords, or `.json`/`.p8`/`.p12` files into chat or commit them to git. Add them only under **GitHub Repo → Settings → Secrets and variables → Actions**.

---

## 1. Google Play Store (Android)

### Flavors & Compliance Built In
* `direct` flavor (`assembleDirectRelease`): GitHub Releases APK with `REQUEST_INSTALL_PACKAGES` and in-app GitHub self-updater.
* `play` flavor (`bundlePlayRelease`): Google Play `.aab` targeting **Android 16 (API 36)** with `REQUEST_INSTALL_PACKAGES` stripped and self-updater hidden (`BuildConfig.ENABLE_SELF_UPDATE == false`).

### Required GitHub Actions Secrets
You already have the 4 Android keystore secrets configured; add **1 new secret** for Google Play:

| Secret Name | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | *(already set)* Upload keystore `.jks`/`.p12`, base64-encoded |
| `ANDROID_KEYSTORE_PASSWORD` | *(already set)* Keystore password |
| `ANDROID_KEY_ALIAS` | *(already set)* Key alias |
| `ANDROID_KEY_PASSWORD` | *(already set)* Key password |
| **`GOOGLE_PLAY_SERVICE_ACCOUNT_JSON`** | Raw JSON contents of your GCP Service Account key |

### One-Time GCP & Play Console Steps
1. **Create the GCP Service Account:**
   * Open [Google Cloud Console](https://console.cloud.google.com/) → select or create a project (e.g. `bluecarrel-play`).
   * Go to **APIs & Services → Library** → search **Google Play Android Developer API** → click **Enable**.
   * Go to **IAM & Admin → Service Accounts → Create Service Account** (e.g. `github-play-publisher`).
   * Open the new service account → **Keys → Add Key → Create new key → JSON** → download the `.json` file.
   * Paste the full JSON contents into GitHub secret `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON` (and delete the local copy or store in your password manager).
2. **Grant Play Console Permission:**
   * Open **Google Play Console → Users and permissions → Invite new users**.
   * Paste the service account email (`github-play-publisher@<project>.iam.gserviceaccount.com`).
   * Under **App permissions** (or Account permissions), grant **Release manager** (View app info, Manage testing tracks, Manage production releases). Click **Invite user**.
3. **Create the App Shell & First Manual `.aab` Upload (Play API requirement):**
   * In **Play Console → Create app**, create **Bluecarrel** with package ID `dev.bluecarrel.app`.
   * Complete the required Play Console setup tasks (Privacy Policy URL: `https://github.com/jaymart1983/bluecarrel-app/blob/main/docs/privacy-policy.md`, Data Safety form, App Access, Content Rating, Store Listing — copy ready in `store/play/store-listing.md`).
   * Download the signed `bluecarrel-play-aab-<version>` artifact from GitHub Actions (`Release Bluecarrel Android app`) and upload that first `.aab` manually to **Testing → Internal testing** (enrolling in **Play App Signing** so your existing keystore becomes the Upload Key).
4. **Automated Uploads Thereafter:**
   * Run **Actions → Publish to Google Play → Run workflow** (pick `internal`, `alpha`, `beta`, or `production`).
   * Any stable git tag `vX.Y.Z` (without `-test`) also automatically builds and uploads to the `internal` track.

---

## 2. Apple App Store / TestFlight (iPhone & iPad)

The native SwiftUI + CoreBluetooth companion project lives in [`ios/`](../ios/) (generated with XcodeGen from `ios/project.yml`) and is built by `.github/workflows/ios-release.yml` on GitHub's `macos-latest` runner (Xcode 26).

### Required GitHub Actions Secrets (6 secrets)

| Secret Name | Where to Get It |
| --- | --- |
| **`APPLE_TEAM_ID`** | 10-character Team ID from [Apple Developer → Membership details](https://developer.apple.com/account#MembershipDetailsCard) |
| **`ASC_KEY_ID`** | Key ID from **App Store Connect → Users and Access → Integrations → App Store Connect API** (create key with **App Manager** role) |
| **`ASC_ISSUER_ID`** | Issuer UUID displayed at the top of the same **App Store Connect API** page |
| **`ASC_PRIVATE_KEY_P8`** | Full contents of the downloaded `AuthKey_<KEY_ID>.p8` file (including `-----BEGIN PRIVATE KEY-----` / `-----END PRIVATE KEY-----`) |
| **`APPLE_DIST_CERT_P12_BASE64`** | Base64-encoded **Apple Distribution** certificate exported as `.p12` (`base64 -w0 dist.p12` on Linux or `base64 -i dist.p12 \| pbcopy` on macOS) |
| **`APPLE_DIST_CERT_PASSWORD`** | Export password you set when saving `dist.p12` |

### One-Time Apple Developer & App Store Connect Steps
1. **Register Bundle ID:**
   * Open [Apple Developer → Certificates, Identifiers & Profiles → Identifiers](https://developer.apple.com/account/resources/identifiers/list) → click **+** → **App IDs → App**.
   * Bundle ID (Explicit): `dev.bluecarrel.app`.
2. **Create Apple Distribution Certificate (`.p12`):**
   * Under **Certificates → + → Apple Distribution**, create a distribution certificate (you can generate a CSR on any Mac or via `openssl req -new -newkey rsa:2048 -nodes -keyout dist.key -out dist.csr`), download the `.cer`, export/bundle it with its private key as `dist.p12` (`openssl pkcs12 -export -inkey dist.key -in dist.pem -out dist.p12`), and save base64 + password in the two `APPLE_DIST_CERT_*` secrets.
3. **Create the App Store Connect Record:**
   * Open **App Store Connect → Apps → + → New App** → iOS, Bundle ID `dev.bluecarrel.app`, SKU `bluecarrel-ios`.
   * Fill in the Privacy Policy URL (`https://github.com/jaymart1983/bluecarrel-app/blob/main/docs/privacy-policy.md`), screenshots, and description (`store/play/store-listing.md`).
4. **Build & Upload to TestFlight:**
   * Run **Actions → Build & Publish Bluecarrel iOS (TestFlight) → Run workflow** with `upload_testflight: true` (or push an `ios-v1.0.0` tag).
   * Provisioning profiles are fetched automatically via the App Store Connect API key (`-allowProvisioningUpdates`), and the signed `.ipa` uploads directly to TestFlight.
