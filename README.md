# NOVA VPN (Android)

NOVA VPN is an Android `VpnService` app that routes device IPv4/IPv6 traffic into a local TUN device and relays TCP/DNS through user-selectable SOCKS5 or HTTP CONNECT proxies (live public relays plus custom proxies).

- **Application ID:** `com.chaudaryglobal.novavpn` (internal Kotlin package namespace remains `com.example`)
- **Version:** 2.7.0 (versionCode 10)
- **SDK:** minSdk 24, targetSdk / compileSdk 37
- **Release owner:** Ahmad Abdullah Chaudary, Chaudary Global, PK

## Features

- One-tap connect with auto-location (fastest verified relay) or country/server selection.
- Live public relay discovery + handshake verification, plus custom SOCKS5/HTTP CONNECT proxy and `tg://socks` import.
- Kill switch (blackholes IPv4 + IPv6 while blocked), split tunneling, always-on VPN compatible.
- IPv4 + IPv6 captured inside the TUN (IPv6 is dropped, preventing IPv6 leaks outside the tunnel).
- Reconnects automatically on Wi-Fi ↔ mobile network switches, and fails over to a fresh node after repeated upstream failures.
- Real public IP / exit IP verification and per-session traffic stats.
- Monetag-only ad placements (interstitial before connect, opt-in 2h rewarded Ad-Free Boost, sponsored cards in Locations, post-disconnect interstitial).
- In-app "Update App" card in Settings with real APK download progress, SHA-256 verification, package identity check and system installer hand-off.

## Proxy lifecycle: fetch → use → rotate

**Fetching.** On refresh and on connect, `LiveServerFetcher` fetches public proxy lists over HTTPS through `OkHttp` with UA `NovaVPN/2.6`. Each list is fetched with its own short timeout; failures from one source do not block the others. Global results are interleaved round-robin and capped (~240); country results are capped (~80). Lines are parsed by `parseProxyLine`: scheme-prefixed entries (`socks5://`, `socks5h://`, `socks://` → SOCKS5; `https://`/`http://` → HTTP CONNECT) and plain `host:port` entries are accepted; SOCKS4 and IPv6-only hosts are skipped. `ProxyConnector.parseProxyUri` handles custom `tg://socks`, `socks5://`, `http://`, `https://` and plain `host:port` imports.

**Verified sources (current build):**
- ProxyScrape v4 API: `api.proxyscrape.com/v4/free-proxy-list/get` (`socks5` + `http`/`ssl=yes`, country `all` or per-country).
- Proxifly GitHub text lists: `proxies/protocols/socks5/data.txt`, `proxies/protocols/https/data.txt`, `proxies/countries/<CC>/data.txt` (the older `proxies/socks5/data.json` / `.../https/data.json` paths 404 and were replaced).
- IPLocate: `protocols/socks5.txt`, `protocols/https.txt`, `protocols/http.txt`, and `countries/<CC>/proxies.txt`.
- GeoNode API: `proxylist.geonode.com/api/proxy-list` (SOCKS5+HTTPS).
- Fallback lists: Hookzof, Roosterkid SOCKS5/HTTPS, Monosans, SpeedX.

All GitHub lists are requested from jsDelivr (`cdn.jsdelivr.net/gh/...@main/...`); sources that return empty or fail are skipped and the summary logged in Settings → Diagnostics.

**Using.** A connection selects one verified relay and `TunForwarder` builds a TUN (IPv4 + captured IPv6 that is dropped). Each TCP flow opens its own upstream socket through a relay candidate via `ProxyConnector` (SOCKS5 RFC 1928/1929 or HTTP CONNECT). If a relay is mislabeled (SOCKS5 speaks HTTP or HTTP speaks SOCKS5), the flow auto-flips protocol once. If a relay cannot be reached, `TunForwarder` tries up to 3 candidates from the pool before resetting that flow only — other flows and the TUN stay up.

**Rotation.** Each connected session keeps a `RelayPool`: one active relay plus up to 6 same-country public standbys.
- `RelayPool.recordFlowFailure` counts per-relay failures in a 60s window: 2 fatal failures or 4 target-level failures invalidate a relay and promote a healthy standby without tearing down the tunnel.
- A health patrol runs every 25s: `PublicIpService.probeProxyExitIp` checks the active relay's real exit IP with a 2800ms timeout. Two consecutive failures mark the active relay unhealthy for 5 minutes and rotate to a standby; one slow success triggers `rotateForPerformance` when a standby is ≥25% faster or already within the slow limit.
- If standbys fall below 2, `requestStandbyReplenish` sweeps the local DB then discovers/verifies fresh same-country relays (20s budget, 10 workers, `ProxyConnector` through the protected socket). Custom proxies get no public standbys.
- On Wi-Fi ↔ mobile switch, the connection reconnects immediately and re-verifies instead of reusing a stale 90s verification.

## Build

Prerequisites: Android Studio or JDK 17+ with Android SDK Platform 37 and Build-Tools 36.1.0.

```powershell
# Windows PowerShell (cmd / bash equivalents work too)
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
.\gradlew.bat :app:bundleRelease
.\gradlew.bat :app:testDebugUnitTest
```

Outputs:

- Debug APK: `app/build/outputs/apk/debug/app-debug.apk`
- Release APK (signed, R8 minified + resources shrunk): `app/build/outputs/apk/release/app-release.apk`
- Release AAB (signed): `app/build/outputs/bundle/release/app-release.aab`

### Unit tests (Robolectric)

Robolectric tests run against SDK 36 (`@Config(sdk = [36])`). Robolectric's own runtime downloader breaks on user paths containing spaces (common on Windows), so the Gradle build resolves `org.robolectric:android-all-instrumented:16-robolectric-13921718-i7` itself and stages it under a URL-safe directory: `app/build/robolectric-deps` when that path is safe, otherwise `%PUBLIC%\nova-vpn-robolectric-deps` on Windows or `/tmp/nova-vpn-robolectric-deps-<user>` on Unix. Tests then run with Robolectric's offline local dependency resolver. Keep the staged artifact version in sync with the Robolectric version and test SDK; override the directory with `-Probolectric.dependency.dir=<url-safe path>` if needed.

### Build-time configuration

Values are read from environment variables, the AI Studio Secrets panel, or a `.env` file in the project root (see `.env.example`). They are baked into `BuildConfig` at build time — **rebuild after changing them**. Blank values disable the feature.

| Variable | Purpose |
| --- | --- |
| `MONETAG_ZONE_ID` | Monetag zone ID (alphanumeric/underscore). Required to enable ads. |
| `MONETAG_SDK_URL` | HTTPS URL of the Monetag SDK script. Required to enable ads. |
| `UPDATE_MANIFEST_URL` | HTTPS URL of the update manifest JSON. Required to enable the updater. |

### Release signing

Release builds are signed with the upload keystore (`my-upload-key.jks` by default — RSA 4096, v2 signature scheme, DN `CN=Ahmad Abdullah Chaudary, O=Chaudary Global, C=PK`). Credentials are read with environment variables taking priority over the local (git-ignored) `keystore.properties`:

| `keystore.properties` | Environment variable |
| --- | --- |
| `storeFile` | `KEYSTORE_PATH` |
| `storePassword` | `STORE_PASSWORD` |
| `keyAlias` | `KEY_ALIAS` |
| `keyPassword` | `KEY_PASSWORD` |

> Back up `my-upload-key.jks` and its passwords offline. Never commit them. If distributing on Google Play, enroll in Play App Signing.

## In-app updater

`AppUpdateManager` fetches `UPDATE_MANIFEST_URL` (HTTPS only), compares `versionCode` with the installed build, downloads the APK to `filesDir/updates/`, and hands it to the system package installer via `FileProvider`.

Manifest format:

```json
{
  "versionCode": 9,
  "versionName": "2.7.0",
  "apkUrl": "https://cdn.example.com/nova-vpn-2.7.0.apk",
  "sizeBytes": 12345678,
  "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
  "notes": "Bug fixes and stability improvements."
}
```

Hardening rules:

- Manifest URL and APK URL must be `https://`; redirects to plain HTTP are refused and every hop in a redirect chain is checked.
- `sha256` is optional in schema but **strongly recommended**; when present the download is rejected on mismatch.
- The downloaded APK's package name and `versionCode` must match the manifest and the installed app's package.
- Raw network exceptions are never shown to users; only curated messages.
- Downloaded files live in app-private `filesDir/updates/` and are cleaned before each new download.

> **Distribution caveat:** `REQUEST_INSTALL_PACKAGES` + direct APK installation is intended for **sideload / website distribution**. Google Play generally rejects `REQUEST_INSTALL_PACKAGES` for VPN apps; a Play-distributed build should switch to Play In-App Updates and remove the direct installer.

## Monetag ads

Monetag has no native Android SDK, so `MonetagAdManager` hosts Monetag's JS SDK in a hardened full-screen `WebView` (`NovaBridge` `@JavascriptInterface`).

| Placement | `requestVar` | Trigger / guard |
| --- | --- | --- |
| Pre-connect interstitial | `connect` | Before VPN connect; 40s cooldown; fail-open so connecting is never blocked. |
| Rewarded 2h Ad-Free Boost | `reward` | Opt-in card on Home while disconnected; 45s timeout; grant requires a valued reward. |
| Sponsored cards | `sponsored` | Tappable cards in Locations lists; hidden while searching. |
| Post-disconnect interstitial | `disconnect` | After a session of ≥60s; 350ms after teardown; ≥60s since the last interstitial. |

All placements are hidden when Monetag is not configured (`MONETAG_ZONE_ID` / `MONETAG_SDK_URL` blank or invalid), and suppressed while an Ad-Free Boost is active or for legacy ad-free installs. Boost state is time-reactive in the UI, so cards hide/show the moment the boost expires.

## Network & security notes

- **Zero cleartext:** `network_security_config.xml` disables cleartext traffic globally; all public IP checks and the updater use HTTPS.
- **IPv6 leak protection:** the TUN claims an IPv6 address and `::/0` route so IPv6 enters the tunnel and is dropped rather than escaping outside the VPN. The kill-switch TUN does the same.
- **DNS:** non-DNS UDP receives an instant ICMP Port Unreachable so QUIC falls back to TCP; DNS is resolved over protected UDP to 1.1.1.1 / 8.8.8.8 with TCP/53 fallback and an in-memory cache. AAAA queries get an empty NOERROR on the IPv4-only forwarder.
- **Overload policy:** `TunForwarder` pool saturation drops newly submitted tasks (counted and logged) instead of evicting an existing flow's queued work.
- **R8:** release builds enable `isMinifyEnabled` and `isShrinkResources`; `proguard-rules.pro` keeps the JS bridge, Room, entity/enum reflection and OkHttp optional providers.

## Known limitations / production follow-ups

Items that cannot be finished purely in code:

1. **Distribution decision:** choose sideload/direct APK (keep `REQUEST_INSTALL_PACKAGES` + host the update manifest and APK) **or** Google Play (remove direct install permission, use Play In-App Updates, enroll in Play App Signing).
2. **Relay infrastructure:** the app discovers free public SOCKS5/HTTP proxies from third-party lists. For a production privacy VPN, replace them with your own controlled relays (WireGuard/OpenVPN or authenticated private proxies) or position the product honestly as a proxy client. Public exit nodes can observe plaintext/DNS traffic.
3. **Play / legal compliance:** privacy policy + terms URLs, Data Safety declaration, VPN declaration, foreground-service special-use declaration, content rating, ads declaration, and an ads consent flow (GDPR/EEA/UK and US state signals) before personalizing Monetag ads.
4. **Live validation:** test the Monetag zone/SDK response shape end-to-end with real credentials, and run a real-device QA matrix (Android 8 → 16, OEM battery savers, Wi-Fi ↔ cellular switch, airplane mode, kill switch, split tunneling, IPv6/DNS leak tests, each ad placement, update download/install).
5. **Tunnel limitations:** non-DNS UDP (games, WebRTC/voice/video) is rejected; IPv6-only destinations are unreachable; DNS cache has no negative caching.
6. **Database migrations:** Room is at schema version 1. Add explicit migrations before changing entities, since `fallbackToDestructiveMigration(true)` would wipe history on a schema bump.
7. **Localization:** many UI strings are still hardcoded English rather than in `strings.xml`.

## Project layout

- `app/src/main/java/com/example/vpn/` — `NovaVpnService`, `TunForwarder`, `ProxyConnector`, packet utilities, runtime state.
- `app/src/main/java/com/example/data/` — Room + DataStore repository, models, country catalog, public IP service.
- `app/src/main/java/com/example/monetization/` — Monetag WebView manager/overlay.
- `app/src/main/java/com/example/update/` — signed-manifest APK updater.
- `app/src/main/java/com/example/ui/` — Compose screens, components, theme, `MainViewModel`.
- `app/src/main/java/com/example/MainActivity.kt` — app shell, VPN/notification permissions, ad wiring.
