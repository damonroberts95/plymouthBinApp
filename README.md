# Plymouth Bins

Android app for Plymouth City Council bin collection schedules. Scrapes the council's
AchieveForms-based bin day lookup, surfaces upcoming collections, schedules notifications,
and exposes a home-screen widget.

## Privacy

[**Privacy Policy**](docs/privacy.md) — no analytics, no tracking, no data sharing; all
data stays on-device.

## Features

- Direct API integration with `plymouth-self.achieveservice.com` (no scraping fragility past one-time WebView bootstrap for sid/csrf)
- Pull-to-refresh, "last updated" footer
- Per-bin-type notification toggles
- Notification actions: Snooze 30m + Mark out
- Home-screen widget (Glance)
- In-app updates from this repo's GitHub Releases (download, verify, install)

## Build

```powershell
.\gradlew.bat assembleRelease
```

Output: `app/build/outputs/apk/release/PlymouthBins-<version>-release.apk`

Version is sourced from `gradle.properties`:
```
APP_VERSION_CODE=8
APP_VERSION_NAME=1.6
```

### Signing

Release builds need a keystore. Credentials are read from env vars OR `local.properties`
(both gitignored). Example `local.properties`:

```
sdk.dir=C:\\Users\\<you>\\android-sdk
PLYMOUTH_KS_PASS=<password>
PLYMOUTH_KEY_ALIAS=<alias>
PLYMOUTH_KEY_PASS=<password>
```

Keystore file: `release.keystore` in the repo root (gitignored), or override via
`PLYMOUTH_KEYSTORE` env var pointing to an absolute path.

## Install

```powershell
adb uninstall com.plymouthbins.app
adb install app\build\outputs\apk\release\PlymouthBins-1.6-release.apk
```

## Architecture

```
app/src/main/java/com/plymouthbins/app/
  data/
    Constants.kt         endpoint URLs, lookup IDs, tunables
    BinModels.kt         BinCollection(date, waste, status, round); visibleToday()
    BinApi.kt            OkHttp POSTs, postLookup (shared request builder), premise resolve,
                         schedule fetch, parseRows
    BinBootstrap.kt      hidden WebView session capture (capture, captureFull),
                         single-flight bootstrapMutex
    Prefs.kt             DataStore: address, schedule settings, saved creds w/ TTL,
                         disabledCategories, lastRefreshAtMs
    LocationHelper.kt    last-known-location → reverse geocode → postcode
    Updater.kt           GitHub Releases check + semver compare
    AppLog.kt            ring buffer + StateFlow
    ScheduleCache.kt     disk cache of rows
    AlarmLedger.kt       record of scheduled notifications
    WasteType.kt         pretty(), category(), icon/color helpers
  ui/                    Compose screens: MainScreen, SettingsScreen,
                         AddressCaptureScreen, LogScreen, DebugScreen
  work/
    RefreshWorker.kt     layered fast→full refresh; per-bin-type filter; auto-flag
                         needsRecapture after 3 consecutive empty fetches
    NotificationScheduler.kt   AlarmManager scheduling + per-category filter
    NotificationReceiver.kt    fires + handles Snooze/Mark out actions
    BootReceiver.kt
  widget/
    BinsWidget.kt        Glance home-screen widget
```

## Lookup ID catalog

| ID | Purpose | Notes |
|---|---|---|
| `560d5266e930f` | Address search by postcode | Returns rows of `{uprn, display, flat, house, street, postcode, lat/lng, ward, usrn}` |
| `6936e38f6d376` | Get `collectiveKey` for UPRN | Returns `{collectiveKey: "..."}` for a given UPRN |
| `69f05bb2ad2d6` | Resolve `relatedUPRN` (communal premise) | Empty for private dwellings; non-empty for shared bins |
| `698b9c49a3c13` | Schedule lookup | Returns all waste types (Residual, Recycling, Garden, Food) |

Every `runLookup` request must carry the `lookupContextToken` the council page issues at
load (bound to session + form, 24h expiry). Without it the API returns HTTP 403
`missing_context_token`; lookups the form doesn't use return `integration_not_in_context`.

## CI / Releases

`.github/workflows/`:
- **`build.yml`** — on every push/PR to `main`: builds debug APK, uploads as workflow artifact (14d retention).
- **`release.yml`** — on tag push `v*` (e.g. `git tag v1.7 && git push --tags`): builds signed release APK, creates a GitHub Release, uploads the APK as a release asset, auto-generates release notes.

The in-app `Updater` polls `releases/latest`, compares semver, and (if newer) shows a
banner with an **Update** button. The APK is downloaded in-app, checked (size, SHA-256,
signing key) and installed through a `PackageInstaller` session.

### Required GitHub secrets (for `release.yml` to sign the APK)

| Secret | Value |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | `base64 -w0 release.keystore` output |
| `RELEASE_KS_PASS` | keystore password |
| `RELEASE_KEY_ALIAS` | key alias |
| `RELEASE_KEY_PASS` | key password |

Generate the keystore base64:
```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("release.keystore"))
```

Then add at: Settings → Secrets and variables → Actions → New repository secret.

If `RELEASE_KEYSTORE_BASE64` is missing the workflow will warn and build unsigned
(which won't install on most devices).

### Cutting a release

```powershell
# bump in gradle.properties
APP_VERSION_CODE=9
APP_VERSION_NAME=1.7

git commit -am "Bump to v1.7"
git tag v1.7
git push && git push --tags
```

Workflow builds + publishes; in-app updater finds it on next launch.

## License

Personal / private project. Not affiliated with Plymouth City Council.
