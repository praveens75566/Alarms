# Alarms

Stealth, native-grade **Automatic SMS Forwarder** and remote multi-device bridge for Android. Built purely in Kotlin with Android Framework Views and ViewBinding—zero Compose, zero AppCompat, zero Google Play Services, zero analytics, and zero cloud accounts.

---

## Highlights

- **Ultra-lean runtime** — Only one runtime dependency: `com.squareup.okhttp3:okhttp:4.12.0` (plus Kotlin stdlib & AGP ViewBinding).
- **4 native forwarding channels** — Webhook / REST API (with HMAC-SHA256 signing & presets), Telegram Bot API (HTML + OTP copy buttons + remote commands), SMS-to-SMS Bridge (Dual-SIM quota protection), and Universal SMTP (TLS 465 / STARTTLS 587).
- **Direct-Boot & OEM survival** — Device-Encrypted (DE) spooling for pre-unlock messages, persistent silent foreground anchor service, JobScheduler resurrection watchdog, AlarmManager fallback, and Android 11+ `<queries>` deep-links for Xiaomi/MIUI, Vivo/iQOO, Oppo/Realme, OnePlus, Huawei/Honor, and Samsung.
- **Routing engine & safety** — Sender/keyword/regex rules with ReDoS guardrails, SIM-slot filtering, quiet hours with OTP bypass, redaction regex, dry-run sandbox simulator, and optional `ROLE_SMS` auto-delete support.
- **Remote Telegram control** — Authorized remote commands with interactive menus, capability gating, location lookup, battery/SIM status, diagnostics, and searchable in-app Command Manual.
- **Local-first security** — Offline 4–8 digit PIN gate (PBKDF2) with reboot-safe monotonic lockout, optional Biometric unlock, Keystore AES-256-GCM secret encryption, screenshot protection (`FLAG_SECURE`), `allowBackup="false"`, and encrypted backup/restore via Storage Access Framework.
- **Built-in diagnostics** — 10-phase self-cleaning E2E test runner, Trust & Play Policy checklist, live health banner, and exportable audit/flight logs.
- **Three crafted themes** — Deep Obsidian (default), AMOLED Black, and Light Architectural Slate with instant tab switching, haptic ticks, adaptive insets, and 48dp accessible touch targets.

---

## Tech Stack & Configuration

| Setting | Value |
| :--- | :--- |
| Package / Application ID | `com.alarms.sync` |
| Language | Kotlin (JVM 17) |
| UI | Android Framework Views + ViewBinding |
| `minSdk` / `targetSdk` / `compileSdk` | `28` / `35` / `37` |
| AGP / Gradle | `9.1.1` / `9.3.1` |
| Runtime Dependencies | `okhttp:4.12.0` |
| Test Dependencies | `junit:4.13.2` |

---

## Architecture

```
app/src/main/java/com/alarms/sync/
├── AlarmsApplication.kt          # DE-safe startup, crash quarantine, memory trim hooks
├── channels/                     # Webhook, Telegram, SMS-to-SMS, SMTP, ROLE_SMS receivers
├── core/
│   ├── model/                    # ConfigModel, Contracts, ServiceLocator, ThreadRegistry, WakeLockManager
│   ├── net/                      # OkHttp NetEngine, NetworkMonitor, StaleDns, TelegramRateLimiter
│   ├── security/                 # KeystoreHelper, PinManager, BiometricHelper, SecretCache, SecureActivity
│   └── storage/                  # WAL SQLite AlarmsDatabase, DeStateStore, BackupManager
├── diagnostics/                  # 10-phase E2E runner, HealthMonitor, LifecycleNotifier, FullShutdownManager
├── engine/
│   ├── capture/                  # SmsReceiver, PduParser, AlarmsSyncService, SurvivalScheduler, OemSurvivalHelper
│   └── routing/                  # RoutingEngine, OutboxDispatcher, PayloadFormatter, AutoDeleteManager
├── remote/telegram/              # TelegramPollerController, CommandRegistry, CmdExecutor, MenuRenderer
└── ui/                           # MainActivity (4 tabs), PinGateController, SetupWizardController, Modals, Adapters
```

---

## Local Development

### Prerequisites
- **JDK 17**
- **Android SDK** with Platform `android-37.0` (API 37) and Build-Tools `37.0.0`

### Common Commands

```bash
# Ensure gradlew is executable (Linux/macOS)
chmod +x ./gradlew

# Run JVM unit tests
./gradlew :app:testDebugUnitTest

# Build debug APK
./gradlew :app:assembleDebug

# Verify R8 release shrinking
./gradlew :app:minifyReleaseWithR8

# Build signed release APK & AAB (requires keystore env vars below)
./gradlew :app:assembleRelease :app:bundleRelease
```

> **Note on `debug.keystore`:** Debug builds use `debug.keystore` (`alias=androiddebugkey`, `storepass=android`). On a fresh clone without `debug.keystore`, decode `debug.keystore.base64` or generate one with `keytool`.

---

## Release Signing

`app/build.gradle.kts` reads release signing credentials from environment variables and expects key alias **`upload`**:

| Variable | Description |
| :--- | :--- |
| `KEYSTORE_PATH` | Path to your `.jks` upload keystore (defaults to `./my-upload-key.jks`) |
| `STORE_PASSWORD` | Keystore password |
| `KEY_PASSWORD` | Key password for alias `upload` |

Generate a production upload keystore once (keep it offline and **never commit it**):

```bash
keytool -genkeypair -v \
  -keystore my-upload-key.jks \
  -storetype JKS \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias upload
```

Encode it for GitHub Actions:

```bash
base64 -w 0 my-upload-key.jks
```

---

## GitHub Actions CI/CD

Two workflows are included under `.github/workflows/`:

### 1. Android CI (`ci.yml`)
Runs automatically on pushes and pull requests to `main` / `master` (and manually via *Run workflow*):
- Sets up JDK 17, Android SDK (`platforms;android-37.0`), Gradle caching, and a valid `debug.keystore`.
- Runs `:app:testDebugUnitTest`, `:app:assembleDebug`, and `:app:minifyReleaseWithR8`.
- Runs `:app:lintDebug` as a non-blocking report and uploads the debug APK plus test and lint reports as workflow artifacts.

### 2. Android Release (`release.yml`)
Runs automatically when pushing a version tag matching `v*` (e.g. `v1.0.0`), or manually via *Run workflow* (with optional `tag` and `prerelease` inputs):
- Runs unit tests before building.
- Builds and signs both **Release APK** (`Alarms-<version>.apk`) and **Android App Bundle** (`Alarms-<version>.aab`), plus `SHA256SUMS.txt` and the R8 `mapping.txt`.
- Uploads artifacts to the workflow run and publishes a GitHub Release with auto-generated notes.
- **Repository Secrets (recommended for production releases):**
  - `KEYSTORE_BASE64` — base64-encoded `.jks` keystore containing alias `upload`
  - `STORE_PASSWORD` — keystore password
  - `KEY_PASSWORD` — key password for alias `upload`
- If those secrets are not yet configured, the workflow still succeeds using a temporary CI keystore and attaches a clear signing warning to the release notes so you can test the pipeline right away.

---

## Installing & Google Play Protect

Modern Android devices in many regions enforce **Google Play Protect Enhanced Fraud Protection**, which automatically blocks sideloaded APKs installed from browsers, messaging apps, or file managers whenever they request `RECEIVE_SMS` or `READ_SMS`—even without an "Install anyway" button. This app already targets **Android 15 (`targetSdk = 35`)**, enforces **HTTPS by default** (`network_security_config.xml`), avoids aggressive class repackaging in R8, and declares all API 33/34+ notification and foreground-service permissions cleanly.

Because Play Protect's internet-sideload block is enforced by Google Play Services on high-risk SMS permissions, use one of these supported install methods to run the full app without losing any features:

1. **ADB over USB (recommended for personal devices):**
   ```bash
   adb install -r Alarms-1.0.0.apk
   ```
   Enable *Developer Options → USB Debugging* on the phone, connect over USB, and run the command above. Standard developer installs are not blocked by Play Protect's browser/file-manager fraud filter.
2. **Android Studio:** Open the project and click **Run** directly onto your connected device.
3. **Google Play Console (Internal Testing):** Upload the signed `Alarms-<version>.aab` to an Internal Testing track with your persistent upload keystore and submit the SMS permissions declaration form.

---

## Permissions & Privacy

- All data stays on your device in local SQLite (`WAL`) with Keystore AES-256-GCM encryption for secrets.
- HTTPS is enforced globally via `network_security_config.xml` (cleartext HTTP is permitted only for `localhost`, `127.0.0.1`, `10.0.2.2`, and `.local` mDNS hosts).
- `allowBackup="false"` and explicit exclusion rules prevent cloud backups or device-to-device extraction.
- Zero broad storage permissions (`READ_EXTERNAL_STORAGE`, `READ_MEDIA_*`) — backup import/export uses Android's Storage Access Framework picker.
- Zero dynamic code loading, zero ad SDKs, and zero telemetry.
- SMS, phone state, and optional location permissions are used solely for user-configured forwarding and remote commands.

---

## First-Launch Checklist

1. Set a 4–8 digit offline PIN (and optionally enable biometric unlock).
2. Grant SMS & Dual-SIM phone state permissions.
3. Disable battery optimization, allow exact alarms (Android 12+), and confirm the silent anchor notification channel is active.
4. Configure and verify at least one forwarding channel (Webhook, Telegram, SMS, or SMTP).
5. Run the built-in **10-Phase E2E Diagnostics** from Settings to verify end-to-end readiness.

---

## License

Private / All rights reserved unless otherwise specified by the repository owner.
