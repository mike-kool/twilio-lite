# SMS Relay — Design

**Status:** Approved 2026-05-07
**Project:** `SignalWire` (Android, Jetpack Compose, Kotlin)
**Package:** `com.example.signalwire`

## 1. Purpose

A personal-use Android app that receives a data-only push from the user's existing
server (the email-sending app) and uses the phone's own SIM to send an outbound SMS
to a recipient specified in the push payload. It is a stop-gap for the user's
existing app to send SMS without a paid SMS provider. Twilio/SendGrid will replace
this later.

The app is for private use only — the user's own phone, sideloaded build. It will
never be on Google Play, so the `SEND_SMS` runtime permission is not a distribution
constraint.

## 2. Architecture & Data Flow

```
┌──────────────────────┐      Firebase Admin SDK        ┌─────────────────┐
│   User's existing    │  messaging.send({              │                 │
│   server app         │    token: "<phone fcm token>", │      FCM        │
│   (email sender)     │    data: {to, body}            │                 │
│                      │  })                            └────────┬────────┘
└──────────────────────┘                                         │
                                                                 │ data-only push
                                                                 ▼
┌──────────────────────────────────────────────────────────────────────────────┐
│                          Android phone (this app)                            │
│                                                                              │
│   FcmService (extends FirebaseMessagingService)                              │
│        │                                                                     │
│        ├──► onMessageReceived: extract `to` + `body` from data payload       │
│        │       └──► SmsManager.sendMultipartTextMessage()                    │
│        │       └──► append SmsEvent(time, to, body, status) to DataStore     │
│        │                                                                     │
│        └──► onNewToken: store new FCM token to TokenStore                    │
│                                                                              │
│   MainActivity (Compose)                                                     │
│        ├──► shows current FCM token (with copy button)                       │
│        ├──► shows status: SMS perm? token present?                           │
│        ├──► history list (from DataStore Flow)                               │
│        └──► "Test send" button: simulate inbound, run send+log path          │
└──────────────────────────────────────────────────────────────────────────────┘
```

### Key decisions

- **No IFTTT, no Pusher.** The user's server uses the Firebase Admin SDK directly
  with a service account JSON. Removing all middlemen is the simplest architecture
  for one-server → one-phone.
- **Data-only push** (no `notification` field). The phone runs code silently
  rather than showing a banner; the app's history list is the user-facing surface.
- **Manual FCM token registration.** The phone displays its current FCM token in
  the UI; the user copies it once into the server's config. On rotation (rare), the
  new token surfaces in the UI and the user re-pastes. This avoids the need to
  expose a token-registration endpoint on the server.
- **Auth model.** The only thing that can push to the phone is whatever holds the
  Firebase service account JSON. The phone has only the *client* credentials
  (`google-services.json`), which are not sensitive in the same way. The service
  account JSON lives on the server and is treated as a password.

## 3. Files & Components

### New Kotlin files

Under `app/src/main/java/com/example/signalwire/`:

| File | Purpose |
|---|---|
| `FcmService.kt` | `FirebaseMessagingService` subclass. `onMessageReceived` extracts `to`/`body` from the data payload, hands off to `SmsSender`, appends to `EventLog`. `onNewToken` writes the new token to `TokenStore`. |
| `SmsSender.kt` | Wrapper around `SmsManager`. Handles multipart split for >160-char bodies. Registers an internal `BroadcastReceiver` for `sentIntent` callbacks and updates the corresponding log entry from `PENDING` to `SENT` or `FAILED`. |
| `EventLog.kt` | Defines `SmsEvent(timestamp, to, body, status, error?)` and `EventLogStore`. DataStore-backed, JSON-encoded list capped at 200 entries (oldest dropped on overflow). Exposes `events: Flow<List<SmsEvent>>` and `suspend fun append(event)` and `suspend fun update(id, status, error?)`. |
| `TokenStore.kt` | DataStore wrapper for the current FCM token. Exposes `token: Flow<String?>` and `suspend fun set(token: String)`. |
| `SmsApp.kt` | `Application` subclass. In `onCreate`, registers `SmsResultReceiver` via `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)` so the receiver is alive whenever the process is — including process starts triggered by FCM. |
| `MainActivity.kt` | Replaces the existing scaffold/Greeting placeholder. Compose UI: status row, FCM token row, history list, "Test send" FAB. |

### Modified files

| File | Change |
|---|---|
| `app/src/main/AndroidManifest.xml` | Add `SEND_SMS`, `INTERNET` permissions. Register `FcmService` with the `com.google.firebase.MESSAGING_EVENT` intent filter. Set `android:name=".SmsApp"` on the `<application>` element. |
| `app/build.gradle.kts` | Add Firebase BOM + `firebase-messaging`, `androidx.datastore:datastore-preferences`, `kotlinx-serialization-json`. Apply `com.google.gms.google-services` and `kotlinx.serialization` plugins. |
| `build.gradle.kts` (root) | Declare the Google Services Gradle plugin in the `plugins` block (apply false). |
| `gradle/libs.versions.toml` | Add aliases for the new dependencies and plugins. |
| `.gitignore` | Add `app/google-services.json`. |

### New non-code files

| File | Source |
|---|---|
| `app/google-services.json` | Downloaded from Firebase console → Project Settings → General → Your apps. Not committed. |

### One-time setup outside the app

1. Create a Firebase project in the console.
2. Add an Android app with package `com.example.signalwire`. Download
   `google-services.json` into `app/`.
3. From **Project Settings → Service Accounts**, click "Generate new private key".
   The downloaded JSON goes into the user's *server* app, never on the phone.

## 4. SMS Sending & Permissions

### Permissions

| Permission | Type | Why |
|---|---|---|
| `SEND_SMS` | Runtime ("dangerous") | Required by `SmsManager` |
| `INTERNET` | Normal — auto-granted | FCM (pulled in by the Firebase SDK) |

`POST_NOTIFICATIONS` is **not** requested. The app posts no system notifications;
all status/feedback is in the in-app history list.

### Permission flow

- On launch, `MainActivity` checks `SEND_SMS` permission state.
- If not granted, the status row shows red with a "Grant SMS permission" button.
- Tapping it triggers `rememberLauncherForActivityResult(RequestPermission)`. On
  grant, status flips green. On user denial, status stays red and remains tappable.
- Permission state is re-checked on `Lifecycle.Event.ON_RESUME` so toggling the
  permission in system settings is reflected when the user returns to the app.
- If a push arrives while permission is missing, `FcmService` logs the event with
  `status = PERMISSION_DENIED` and does not crash.

### `SmsSender` behavior

```
fun send(to: String, body: String): String  // returns the new event id

  1. Validate inputs — non-empty `to`, non-empty `body`. On failure, append a
     MALFORMED event and return its id.
  2. id = EventLog.append(SmsEvent(status=PENDING, to=to, body=body, ...))
  3. sm = context.getSystemService(SmsManager::class.java)   // modern, not getDefault()
  4. parts = sm.divideMessage(body)                          // works for any length
  5. sentIntents = parts.map { i ->
       PendingIntent.getBroadcast(
         context,
         requestCode = hash(id, i),
         Intent(ACTION_SMS_SENT).putExtra("eventId", id).putExtra("partIndex", i),
         FLAG_IMMUTABLE | FLAG_UPDATE_CURRENT,
       )
     }
  6. try sm.sendMultipartTextMessage(to, null, parts, sentIntents, null)
     catch IllegalArgumentException → EventLog.update(id, MALFORMED, e.message)
```

A separate `SmsResultReceiver`, registered programmatically in
`SmsApp.onCreate` with `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`
(so it is alive whenever the process is, including when FCM cold-starts the
process to deliver a message), listens for `ACTION_SMS_SENT` broadcasts and maps
the per-part result code to a status:

- `Activity.RESULT_OK` → if all parts OK, set `SENT`; otherwise leave `PENDING` until
  remaining parts report.
- `RESULT_ERROR_NO_SERVICE` → `FAILED("no_service")`
- `RESULT_ERROR_RADIO_OFF` → `FAILED("radio_off")`
- `RESULT_ERROR_NULL_PDU` → `FAILED("null_pdu")`
- `RESULT_ERROR_GENERIC_FAILURE` → `FAILED("generic_failure")`

This distinguishes *"Android accepted the request"* from *"the carrier accepted
it"* — necessary for a Twilio replacement.

### `SmsEvent` shape

```kotlin
@Serializable
data class SmsEvent(
    val id: String,                  // UUID
    val timestamp: Long,             // epoch millis
    val to: String,
    val body: String,
    val status: SmsStatus,           // PENDING, SENT, FAILED, PERMISSION_DENIED, MALFORMED
    val error: String? = null,
)
```

### Edge cases

| Case | Behavior |
|---|---|
| Push arrives with missing/empty `to` or `body` | Log as `MALFORMED` with the offending payload summary. No SMS attempted. |
| `SEND_SMS` not granted when push arrives | Log as `PERMISSION_DENIED`. No crash. |
| Phone in airplane mode / no signal | Carrier broadcast → `FAILED("no_service")` or `FAILED("radio_off")`. |
| Recipient number malformed | `SmsManager.sendMultipartTextMessage` throws `IllegalArgumentException` → log as `MALFORMED`. |
| FCM token rotated | `FcmService.onNewToken` overwrites `TokenStore`. UI re-renders the new token next time it's opened. The user must update the server's config on rotation. |
| Multipart message — some parts succeed, some fail | Status remains `PENDING` until all parts report. Final status is `FAILED` if any part failed, with `error` set to the first failing part's reason; otherwise `SENT`. |

## 5. UI (Compose)

Single screen. No navigation. `MainActivity` hosts everything.

### Layout

```
┌──────────────────────────────────────────────┐
│  SMS Relay                                   │   TopAppBar
├──────────────────────────────────────────────┤
│ ┌──────────────────────────────────────────┐ │
│ │ ● SMS permission granted          [✓]    │ │
│ │ ● FCM token  e3a8…f10c          [Copy]   │ │   StatusCard
│ └──────────────────────────────────────────┘ │
│                                              │
│ Recent activity                              │   section label
│ ┌──────────────────────────────────────────┐ │
│ │ ✓  14:23   +1 555-123-4567               │ │
│ │    Order #4821 shipped — tracking…       │ │
│ ├──────────────────────────────────────────┤ │
│ │ ⏳  14:21   +1 555-987-6543              │ │   LazyColumn,
│ │    Reminder: appointment tomorrow…       │ │   newest first
│ ├──────────────────────────────────────────┤ │
│ │ ✗  14:18   +1 555-000-1234               │ │
│ │    no_service                            │ │
│ └──────────────────────────────────────────┘ │
│                                              │
│                                  ┌─────────┐ │
│                                  │ + Test  │ │   ExtendedFAB
│                                  └─────────┘ │
└──────────────────────────────────────────────┘
```

### Composables (all in `MainActivity.kt`)

| Composable | Responsibility |
|---|---|
| `SmsRelayScreen()` | Top-level. `Scaffold` with `TopAppBar`, `FloatingActionButton`, and a `Column` body. Owns the permission launcher and the test-send dialog state. |
| `StatusCard(perm, token, onGrant, onCopyToken)` | Two rows: SMS permission row (green ✓ or red "Grant" button) and FCM token row (truncated token + Copy `IconButton` that uses `ClipboardManager`). |
| `HistoryList(events)` | `LazyColumn` of `EventRow`s, newest first. Empty-state composable when `events` is empty: *"No messages yet. Tap "Test" below to verify your phone can send SMS."* |
| `EventRow(event, expanded, onToggle)` | One row: status icon, time (`HH:mm`), recipient, body (one line, ellipsized). Tap → expands the row to show the full body and the error string if any. |
| `TestSendDialog(onSend, onDismiss)` | Modal dialog with `OutlinedTextField` for `to` and `body`, plus Send/Cancel buttons. On Send, calls the same `SmsSender` + `EventLog` path that `FcmService` uses. |

### State

`MainActivity` collects three flows as Compose state — no ViewModel:

- `events: Flow<List<SmsEvent>>` from `EventLogStore`
- `token: Flow<String?>` from `TokenStore`
- `smsPermissionState`: derived from `ContextCompat.checkSelfPermission`,
  re-checked on `Lifecycle.Event.ON_RESUME` via a `LifecycleEventObserver`

### Status icons / colors (Material 3 theme tokens)

| State | Icon | Color |
|---|---|---|
| Permission granted | ✓ filled circle | `colorScheme.primary` |
| Permission missing | ⚠ + Grant button | `colorScheme.error` |
| Token present | ● filled circle | `colorScheme.primary` |
| Token loading | ⏳ progress | `colorScheme.outline` |
| Event SENT | ✓ | `colorScheme.primary` |
| Event PENDING | ⏳ | `colorScheme.outline` |
| Event FAILED / MALFORMED / PERMISSION_DENIED | ✗ | `colorScheme.error` |

## 6. Testing & Verification

### Manual verification ladder (inside → out)

| Level | What you're testing | How |
|---|---|---|
| **1. Local SMS works** | Phone + SIM + `SmsSender` + `EventLog` | Open the app, grant `SEND_SMS`, tap **Test send** to your own number. SMS arrives, history row turns ✓ `SENT`. |
| **2. FCM delivery works** | `google-services.json` + `FcmService` + the data payload contract | In the Firebase console: **Cloud Messaging → New campaign → Notifications**, then under "Additional options", add custom data keys `to` and `body`. Send to your test FCM token. The app should record a row and send the SMS. |
| **3. End-to-end from your server** | Service account JSON + Firebase Admin SDK + production payload shape | Run a small script on your server (~15 lines, Firebase Admin SDK in your server's language) that sends a data-only message to the phone's token. SMS arrives. |

If level 1 fails, it's the phone side (permission, signal, the SMS code). If
level 2 fails, it's the Firebase setup (`google-services.json`, package name
mismatch, wrong token). If level 3 fails, it's the server-side credential or the
publish call. The ladder makes failures self-localizing.

### Reference snippet for Level 3 (server side)

A small example using Firebase Admin SDK (Node example shown — translatable to
Python/Ruby/Go). This is what gets wired into the user's existing email app once
verification passes.

```js
// runs on the user's server, not in the phone repo
const admin = require("firebase-admin");
admin.initializeApp({
  credential: admin.credential.cert(require("./service-account.json")),
});

await admin.messaging().send({
  token: "<phone fcm token from the app's UI>",
  data: { to: "+15551234567", body: "Hello from your email app!" },
  android: { priority: "high" },   // ensures wake-up for data-only message
});
```

`android.priority: "high"` is required for prompt delivery of data-only pushes;
without it, FCM may delay delivery on devices in Doze mode.

### Automated tests (minimal)

One test file, `EventLogTest.kt`, covering:

- `SmsEvent` serializes / deserializes round-trip
- `EventLogStore.append()` caps the stored list at 200 entries (oldest dropped)

`SmsManager` and `FirebaseMessagingService` are Android framework — testing them
requires instrumented tests with too much scaffolding for the value. The manual
ladder above is the primary verification.

## 7. Out of Scope

- **Delivery receipts** (knowing the recipient *received* the SMS, not just that
  the carrier accepted it). The `sentIntent` covers carrier-accepted; full
  delivery requires `deliveryIntent` plus per-carrier behavior, which is
  unreliable.
- **Retry on failure.** A failed send shows in the history; the server can
  re-trigger. On-device retry adds hidden complexity (de-duplication, ordering,
  pending-send persistence).
- **Inbound SMS / replies.** This is a one-way relay.
- **Multiple recipient devices / fan-out.** Pusher Beams' "interests" model
  exists for that; with direct FCM and one phone, it's unnecessary.
- **Automatic FCM token registration with the server.** Manual paste-in is
  good enough for the personal-use lifetime of this app, which will be replaced
  by Twilio/SendGrid before token rotation becomes annoying.
