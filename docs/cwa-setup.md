# Configuring Calibre-Web Automated (CWA) for Bluecarrel

This guide documents the exact server contract Bluecarrel expects from a
[Calibre-Web Automated](https://github.com/crocodilestick/Calibre-Web-Automated)
instance. It is written so both humans and AI assistants can inspect and
configure a CWA deployment end-to-end without guessing.

---

## 1. How Bluecarrel talks to CWA

Bluecarrel takes **one server URL** (origin only, no path) and **one CWA user
account** under **More → Calibre**:

| App setting | Example | Notes |
|---|---|---|
| **Server URL** | `https://books.example.com` | **Must be `https://`**, no trailing `/opds` or `/kosync` |
| **Username** | `reader` (or your CWA username/email) | Regular CWA user account with **Download** permission |
| **Password** | *(raw CWA account password)* | Sent via HTTP Basic Auth to the configured origin only |

From that single base URL, the app derives both API roots automatically
([`Settings.kt`](../app/src/main/java/dev/bluecarrel/app/data/Settings.kt)):

- **OPDS catalogue:** `<base>/opds` (e.g. `GET <base>/opds/new`, `GET <base>/opds/search/<query>`, and book download/cover links returned inside the OPDS feed)
- **KOReader sync (`kosync`):** `<base>/kosync`
  - `GET <base>/kosync/users/auth` — validates credentials
  - `GET <base>/kosync/syncs/progress/<document>` — reads reading position
  - `PUT <base>/kosync/syncs/progress` — writes reading position

---

## 2. Hard Requirements (Non-Negotiable)

1. **HTTPS only with a trusted certificate.**
   `network_security_config.xml` sets `cleartextTrafficPermitted="false"` and
   [`HttpGuard.kt`](../app/src/main/java/dev/bluecarrel/app/data/HttpGuard.kt)
   rejects any `http://` URL — even on a private LAN or VPN. The TLS certificate
   must be trusted by Android's system CA store (for example Let's Encrypt,
   Cloudflare Tunnel, or Tailscale HTTPS via `tailscale serve`). Self-signed
   certificates will fail unless installed in Android's user/system trust store.

2. **Same-origin redirects only.**
   Credentials are sent **only** when the request scheme, host, and port match
   the configured Server URL (`HttpGuard.sameOrigin`). Do not redirect `/opds/*`
   or `/kosync/*` to a different hostname, different port, or `http://`.

3. **HTTP Basic Auth against CWA's own user database (NOT standalone `kosync`).**
   Bluecarrel talks to CWA's built-in kosync blueprint
   (`cps/progress_syncing/protocols/kosync.py`), which authenticates with
   `Authorization: Basic <base64(user:pass)>` using the **raw** CWA password.
   - Do **not** run or reverse-proxy a separate standalone `koreader/kosync`
     server at `/kosync` — standalone kosync expects `x-auth-user` / MD5
     `x-auth-key` headers and will reject Bluecarrel with `401`.
   - Ensure your reverse proxy forwards the `Authorization` header unmodified to
     CWA.

4. **No interactive SSO / login proxy in front of `/opds/*` or `/kosync/*`.**
   Bluecarrel is an API client and cannot complete a browser login page.
   Putting **Cloudflare Access**, **Authelia**, **Authentik**, or an OAuth proxy
   in front of `/opds/*` or `/kosync/*` redirects API calls to an HTML login
   page (Bluecarrel detects Cloudflare Access redirects explicitly and surfaces
   an error). Either:
   - Keep CWA behind a private VPN with HTTPS (e.g. **Tailscale Serve**), or
   - If using Cloudflare Tunnel + Cloudflare Access, add a **Bypass** policy for
     `/opds/*` and `/kosync/*` (leaving CWA's own HTTP Basic Auth protecting
     those endpoints).

5. **Response size caps.**
   OPDS feeds are capped at 5 MB, covers at 2 MB, kosync responses at 256 KB,
   and individual EPUB downloads at 300 MB (`HttpGuard.kt`).

---

## 3. Step-by-Step CWA Configuration

### Step 1: Enable KOReader Sync in CWA
1. Sign in to CWA as an **Admin**.
2. Open **Admin → Edit Basic Configuration → Feature Configuration** (or the
   **CWA Settings / KOReader Sync** section depending on your CWA build).
3. Enable **KOReader Sync (`kosync`)** and save.
4. OPDS (`/opds`) is enabled by default in CWA; leave **Enable Anonymous
   Browsing** off if you want `/opds` protected by CWA credentials.

### Step 2: Create or verify the CWA user account
1. Open **Admin → Users** and select (or create) the account Bluecarrel will
   use.
2. Make sure **Allow Downloads** is checked. Admin and Upload permissions are
   not required.
3. Make sure the user's library restrictions / denied tags do not hide the books
   you expect to browse.

### Step 3: Expose CWA over HTTPS

Choose **one** of these standard setups:

#### Option A: Tailscale Serve (private, easiest, no public port)
On the host running CWA (or using Unraid's native Tailscale container sidecar
with HTTPS Serve enabled on port `8083`):

```bash
tailscale serve --bg https / http://127.0.0.1:8083
```

Then enter `https://<node>.<tailnet>.ts.net` in Bluecarrel. Tailscale provides a
real Let's Encrypt certificate trusted by Android automatically.

#### Option B: Cloudflare Tunnel (`cloudflared`)
1. Point a public hostname (e.g. `books.example.com`) at CWA's internal HTTP
   address (e.g. `http://calibre-web-automated:8083`).
2. Do **not** require an interactive Cloudflare Access login on `/opds/*` or
   `/kosync/*` (CWA already enforces HTTP Basic Auth on both).
3. Enter `https://books.example.com` in Bluecarrel.

#### Option C: Reverse proxy (Caddy / Nginx)
Forward the root path `/` (including `/opds` and `/kosync`) to CWA over HTTPS
with `Host`, `X-Forwarded-Proto: https`, and `Authorization` preserved.

Example **Caddyfile**:

```caddy
books.example.com {
    reverse_proxy 127.0.0.1:8083
}
```

Example **Nginx** `location /`:

```nginx
location / {
    proxy_pass http://127.0.0.1:8083;
    proxy_set_header Host $http_host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header Authorization $http_authorization;
    proxy_pass_header Authorization;
    proxy_buffer_size 128k;
    proxy_buffers 4 256k;
}
```

> **Note:** Setting `X-Forwarded-Proto https` matters so CWA generates
> `https://` download and cover links inside the OPDS XML feed. If CWA emits
> `http://` links inside `/opds/new`, Bluecarrel will refuse to send credentials
> to them.

---

## 4. Verify with `curl` (Before Opening the App)

Run both checks from any machine that can reach the server (replace the URL and
credentials):

```bash
SERVER="https://books.example.com"
USER="your-cwa-username"
PASS="your-cwa-password"

# 1. Verify OPDS feed returns 200 and Atom XML (NOT an HTML login page)
curl -fsS -D - -u "$USER:$PASS" -H "Accept: application/atom+xml" \
  "$SERVER/opds/new" | head -n 30

# 2. Verify CWA kosync auth returns 200 JSON (NOT 401/403/404)
curl -fsS -D - -u "$USER:$PASS" -H "Accept: application/vnd.koreader.v1+json" \
  "$SERVER/kosync/users/auth"
```

### Expected results

1. **`/opds/new`**:
   - HTTP status `200 OK`
   - `Content-Type` contains `xml` / `atom+xml`
   - Body starts with `<?xml` / `<feed ...>` and contains `<entry>` items with
     book download links (`href="/opds/download/..."` or `https://...`).
2. **`/kosync/users/auth`**:
   - HTTP status `200 OK`
   - JSON response confirming authentication (e.g. `{"authorized":"OK"}`).

If both commands return `200 OK` with the expected bodies, Bluecarrel is ready
to connect.

---

## 5. Configure Bluecarrel

1. Open Bluecarrel → **More (⋮) → Calibre**.
2. Enter:
   - **Server URL:** `https://books.example.com` *(origin only — no `/opds`)*
   - **Username:** your CWA username
   - **Password:** your CWA password
3. Tap **Save**, then switch to the **Store** tab to confirm your catalogue
   loads.

---

## 6. Troubleshooting

| Symptom / Error in Bluecarrel | Cause | Fix |
|---|---|---|
| `Use an https:// address` | Server URL starts with `http://` or is malformed | Serve CWA over `https://` with a trusted certificate |
| `the server is behind Cloudflare Access…` | Proxy redirected `/opds` to an SSO/Access login page | Bypass Cloudflare Access (or Authelia/Authentik) for `/opds/*` and `/kosync/*`, or use Tailscale Serve |
| `OPDS 401` / `403` | Wrong credentials, reverse proxy stripped `Authorization`, or account lacks Download permission | Verify `curl -u user:pass "$SERVER/opds/new"`, pass `Authorization` in proxy, enable **Allow Downloads** on the CWA user |
| Books list loads, downloads fail with `401`/`403` or `cleartext` | CWA generated `http://` or wrong-host links inside OPDS XML | Ensure reverse proxy sends `Host` and `X-Forwarded-Proto: https` |
| Books list loads, reading position never syncs | KOReader Sync (`kosync`) is disabled in CWA or returns `404`/`403` | Enable KOReader Sync in CWA settings and verify `GET $SERVER/kosync/users/auth` returns `200` |
| `OPDS 404` on book download | Calibre's `metadata.db` lists a format whose `.epub` file is missing on disk | Check the book's folder in your Calibre library or run Calibre's library check |
