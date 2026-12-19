<p align="center">
  <img src="docs/icon.png" alt="TelVanishLog icon" width="120" />
</p>

<h1 align="center">TelVanishLog</h1>

<p align="center">
  A privacy-first Android utility built with <strong>Kotlin</strong>, <strong>Jetpack Compose</strong>, and <strong>TDLib</strong> (<code>tdlib-android</code>) for 1-on-1 Telegram typing alerts &amp; unseen deleted message preservation.
</p>

<p align="center">
  <a href="https://github.com/SobhanVahediAmiri/TelVanishLog/releases/latest"><strong>Download Latest APK (v2.0)</strong></a>
</p>

> **100% Local & Bring-Your-Own-Keys:** There is no backend server, no analytics, and no embedded API keys. Every user connects directly to Telegram using their own `api_id` and `api_hash` from [my.telegram.org](https://my.telegram.org).

---

## Screenshots

<p align="center">
  <img src="docs/screen-typing.png" alt="Typing alerts tab" width="260" />
  &nbsp;&nbsp;&nbsp;&nbsp;
  <img src="docs/screen-deleted.png" alt="Deleted messages tab" width="260" />
</p>

---

## Features

### 1. Unsent Typing Detection (`Typing` tab)
- Monitors private 1-on-1 cloud chats (`ChatTypePrivate`) via `TdApi.UpdateChatAction` inside a persistent Android Foreground Service.
- Debounced per-chat timer (**10s–60s** configurable slider, default `15s`) resets on continuous typing pulses and cancels immediately if an incoming message arrives (`UpdateNewMessage`).
- Fires a high-priority notification and records the event if typing stops without a message being sent.
- Includes a live **Monitoring** pause/resume toggle and clearable alert history.

### 2. Unseen Deleted Message Preservation (`Deleted` tab)
- Temporarily caches unread incoming private messages in app-private storage and captures permanent deletions (`UpdateDeleteMessages` with `isPermanent && !fromCache`).
- Preserves full text, captions, **photos**, **voice notes / audio** (with built-in `MediaPlayer` playback), stickers, video notes, videos, GIFs, and documents up to **30 MB** per file (falling back to thumbnails and metadata labels for larger files).
- **Read-state aware:** Optional **"Ignore already-opened messages"** toggle (enabled by default) synced with `UpdateChatReadInbox` / `lastReadInboxMessageId`.
- **Self-destructing / view-once media is explicitly skipped** (`selfDestructType != null`).
- **Outgoing ID tracking:** Persists a bounded LRU set of outgoing message IDs (`UpdateNewMessage` + `UpdateMessageSendSucceeded`) to prevent self-deletions from triggering false alerts.

### 3. Authentication & Session Lifecycle
- Full in-app TDLib auth flow: runtime **API ID / API Hash** setup, phone number, verification code, and 2FA password.
- Clean handling of `AuthorizationStateClosed`, **Change API credentials** (preserves local logs if fixing a typo), and confirmed **Log out** / account-switch wipes.

---

## Architecture & Engineering Highlights

```mermaid
flowchart LR
    TG[Telegram Servers] <--> TD[TDLib / TdClient]
    TD --> SVC[TypingDetectorService<br/>Foreground Service]
    SVC --> MGR[TelegramClientManager<br/>StateFlows & Coroutines]
    MGR -->|UpdateChatAction| TMR[Per-Chat Debounce Timer<br/>10s–60s]
    MGR -->|UpdateNewMessage / Delete| CACHE[Unread Cache + vanish_media/<br/>30 MB cap · Read Tombstones]
    TMR --> NOTIF[Private Notifications<br/>VISIBILITY_PRIVATE]
    CACHE --> NOTIF
    MGR --> UI[Jetpack Compose UI<br/>Typing & Deleted Tabs]
```

- **Stack:** Kotlin, Jetpack Compose (Material 3), Coroutines & `StateFlow`, TDLib (`io.github.tdlib-android:core` & `ktx`), Foreground Service (`specialUse`), `FileProvider`, `MediaPlayer`, `BitmapFactory`.
- **Concurrency & Race Safety:**
  - Message-version tokens prevent stale typing coroutines from firing after a message arrives.
  - Synchronous metadata pre-insertion with in-flight download tracking (`inFlightCaches`) and deletion/read tombstones (`deletedWhileDownloading`) ensures fast deletions mid-download still attach preserved media without orphaning files.
  - Bounded download concurrency (`Semaphore(2)`), `60s` download timeouts (`withTimeoutOrNull`), and atomic `MutableStateFlow.update` transitions.
- **Storage & Memory Management:**
  - Copies media out of TDLib's directory into `files/vanish_media/` and deletes TDLib's duplicate (`TdApi.DeleteFile`).
  - Enforces bounded caps (200 entries / 150 MB temporary unread cache; 250 MB deleted archive media cap) plus a startup orphan-file sweep.
  - Decodes image previews off the main thread (`produceState` on `Dispatchers.IO`) inside a `LazyColumn` with sample-size downscaling and a single shared lifecycle-aware `MediaPlayer` (pausing on `ON_STOP`).
- **Privacy & Android Hardening:**
  - `android:allowBackup="false"` plus explicit `backup_rules.xml` and `data_extraction_rules.xml` exclusions (`cloud-backup` and `device-transfer`) for `tdlib/`, `vanish_media/`, and `typing_alert_settings.xml`.
  - Minimal permissions (`INTERNET`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`), `exported="false"` on both `TypingDetectorService` and `FileProvider`, `FLAG_IMMUTABLE` `PendingIntent`s, and an executable extension blocklist (`.apk`, `.exe`, `.dex`, `.jar`, `.bat`, `.sh`) on external file viewing.
  - Lock-screen notification redaction (`VISIBILITY_PRIVATE` with generic `setPublicVersion`).

---

## Tech Requirements & Building

- **Android:** Min SDK 26 (Android 8.0) · Target / Compile SDK 35 (Android 15) · Java 11 · Gradle Kotlin DSL

### Debug Build
No `local.properties` API keys are required to build—just clone and run:
```bash
./gradlew assembleDebug
```
*(On Windows PowerShell, use `.\gradlew.bat assembleDebug` with `JAVA_HOME` pointed to Android Studio's JDK/JBR if not already set.)*

### Signed Release Build (Optional)
Configure your local keystore properties in `~/.gradle/gradle.properties` (outside the repository):
```properties
TVL_STORE_FILE=/path/to/your-release-keystore.jks
TVL_STORE_PASSWORD=your_store_password
TVL_KEY_ALIAS=your_key_alias
TVL_KEY_PASSWORD=your_key_password
```
Then run:
```bash
./gradlew assembleRelease
```

---

## Setup Notes for Users
1. Obtain a personal `api_id` and `api_hash` from [my.telegram.org](https://my.telegram.org) (**API development tools**).
2. Grant notification permission when prompted and set **Settings → Apps → TelVanishLog → Battery → Unrestricted** so Android does not throttle the foreground socket when the screen is off.
3. Typing indicators only appear for 1-on-1 private cloud chats where your account is permitted to see the contact's **Last Seen & Online** status.
4. **Troubleshooting:** If **Deleted** alerts keep working after a long time while **Typing** alerts stop, Telegram may have stopped pushing ephemeral typing updates to the older session. Tap **Log out** and sign back in to refresh the session *(note that logging out clears local logs and saved media)*.

---

## Disclaimer
TelVanishLog is an independent personal and educational Android project built using the official TDLib library and is not affiliated with Telegram. Self-destructing/view-once media is intentionally never preserved. Users are responsible for complying with Telegram's Terms of Service and applicable privacy laws in their jurisdiction, and should note that Telegram monitors third-party client logins.
