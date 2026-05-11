# SMS Inbound — Design

**Status:** Approved 2026-05-11
**Project:** `SignalWire` (Android, Jetpack Compose, Kotlin)
**Package:** `com.example.signalwire`
**Builds on:** `docs/superpowers/specs/2026-05-07-sms-relay-design.md` (the outbound relay)

## 1. Purpose

Extend the SMS relay to also receive inbound SMS and log every received message in
the app's history. Inbound messages are visible alongside outbound history (in a
separate tab) but are not forwarded anywhere yet. A future iteration will add
webhook forwarding to the user's email server once the user knows what server-side
handler should consume them.

The app is for personal use only — the user's own phone, sideloaded build — so the
`RECEIVE_SMS` runtime permission is not a distribution constraint.

## 2. Architecture & Data Flow

```
┌────────────────────────────────────────────────────────────────────────┐
│                     Carrier / Android telephony                        │
└────────────────────────────────────┬───────────────────────────────────┘
                                     │ SMS arrives
                                     ▼
                ┌──────────────────────────────────────┐
                │ Android system broadcasts            │
                │ android.provider.Telephony.SMS_RECEIVED
                └────────────────┬─────────────────────┘
                                 │ delivered to manifest-registered receivers
                                 ▼
        ┌────────────────────────────────────────────────────────────┐
        │   InboundSmsReceiver (manifest-declared, RECEIVE_SMS perm) │
        │   ───────────────────────────────────────────────────────  │
        │   1. Telephony.Sms.Intents.getMessagesFromIntent(intent)   │
        │      → SmsMessage[]  (one entry per multipart part)        │
        │   2. Reassemble: concatenate `messageBody` of parts        │
        │      sharing the same `originatingAddress`                 │
        │   3. (applicationContext as SmsApp).eventLog.append(       │
        │        SmsEvent(direction = INBOUND, status = RECEIVED,    │
        │                 to = originatingAddress, body = concat))   │
        └────────────────────────────────────────────────────────────┘
                                 │
                                 ▼
                        EventLogStore (existing)
                                 │
                                 ▼
                    UI re-renders via existing Flow
                    (Received tab now shows the new row)
```

### Key decisions

- **Manifest-declared receiver**, not runtime-registered. Android delivers
  `SMS_RECEIVED` to manifest receivers even when the app is fully closed, which is
  what a relay needs. `SMS_RECEIVED` is on the implicit-broadcast exception list
  for telephony, so the Android 8+ implicit-broadcast restrictions don't apply.
- **Coexists with the system Messages app.** `SMS_RECEIVED` is broadcast to *all*
  apps with `RECEIVE_SMS` permission. We are a passive listener — the user's
  normal Messages app continues to receive SMS as before. We do not become the
  default SMS app and do not need `SMS_DELIVER_ACTION` (which requires being the
  default).
- **Multipart reassembly via `Telephony.Sms.Intents.getMessagesFromIntent`**, which
  returns parts in order. Parts share `originatingAddress`; we concatenate their
  `messageBody` strings to form one logical message.
- **No webhook forwarding in this iteration.** The `direction` field on
  `SmsEvent` is the seam where a future forwarding task will plug in — it can
  filter for `INBOUND` events and POST them somewhere.
- **Outbound flow is unchanged.** We only add `direction = OUTBOUND` as a default
  on `SmsEvent`. Existing persisted log entries deserialize cleanly via that
  default, so no migration step is required.

## 3. Files & Components

### New Kotlin files

| File | Purpose |
|---|---|
| `app/src/main/java/com/example/signalwire/InboundSmsReceiver.kt` | `BroadcastReceiver` subclass. `onReceive` extracts `SmsMessage[]` via `Telephony.Sms.Intents.getMessagesFromIntent`, reassembles multipart parts grouped by `originatingAddress`, and appends one `SmsEvent` per logical message to the shared `EventLogStore` from `SmsApp`. Uses `goAsync()` + `pendingResult.finish()` so the suspend write completes before the receiver process is torn down. |

### Modified files

| File | Change |
|---|---|
| `app/src/main/java/com/example/signalwire/EventLog.kt` | Add `enum class SmsDirection { OUTBOUND, INBOUND }` (with `@Serializable`). Add `direction: SmsDirection = SmsDirection.OUTBOUND` field to `SmsEvent`. Add `RECEIVED` to the `SmsStatus` enum. `EventLogStore.newEvent(...)` keeps its current signature (defaults to OUTBOUND); inbound callers construct `SmsEvent` directly via the data-class constructor since they need to set both `direction` and `status` explicitly. |
| `app/src/main/java/com/example/signalwire/MainActivity.kt` | Add `TabRow` (Sent / Received) above the history list. Filter the `events` flow by direction based on selected tab. Add a third status-card row for `RECEIVE_SMS` permission with its own Grant button. Hide the Test FAB when the Received tab is selected. Adjust empty-state text per tab. Use `Icons.Filled.CallReceived` for the INBOUND/RECEIVED row icon. |
| `app/src/main/AndroidManifest.xml` | Add `<uses-permission android:name="android.permission.RECEIVE_SMS" />`. Add a `<receiver android:name=".InboundSmsReceiver" android:exported="true" android:permission="android.permission.BROADCAST_SMS">` with intent filter for `android.provider.Telephony.SMS_RECEIVED` at priority 999. |
| `app/src/test/java/com/example/signalwire/EventLogTest.kt` | Add three tests: (a) old JSON without `direction` field deserializes with `direction = OUTBOUND`; (b) `SmsEvent(direction = INBOUND, status = RECEIVED)` round-trips; (c) a list containing `SmsStatus.RECEIVED` round-trips. |

### Unchanged

- `SmsSender.kt`, `FcmService.kt`, `TokenStore.kt`, `SmsApp.kt` — no behavioral changes. They rely on the default `direction = OUTBOUND` on `SmsEvent` and continue to work without modification.
- Gradle / Firebase config — no new dependencies.

## 4. Data Model

### `SmsEvent` shape (modified)

```kotlin
@Serializable
data class SmsEvent(
    val id: String,
    val timestamp: Long,
    val to: String,            // "the other party" — recipient for OUTBOUND, sender for INBOUND
    val body: String,
    val status: SmsStatus,
    val error: String? = null,
    val direction: SmsDirection = SmsDirection.OUTBOUND,   // ← new, default keeps old logs valid
)
```

**Field semantics:**

- `to` keeps its JSON key (`"to"`) and Kotlin name for backward compatibility with
  persisted log entries. Semantic is "the other party's phone number": the
  recipient on outbound, the sender on inbound. The UI labels it appropriately
  per direction (rendered as `To` on Sent rows, `From` on Received rows, or
  unlabeled with a direction icon — see Section 5).
- `direction` defaults to `OUTBOUND` so existing serialized entries deserialize
  without a migration step.
- `error` stays `null` for INBOUND events. Receive-side failures (e.g. malformed
  broadcasts) are skipped silently rather than logged as failed events.

### New enums

```kotlin
@Serializable
enum class SmsDirection { OUTBOUND, INBOUND }

// existing SmsStatus, with one added value:
@Serializable
enum class SmsStatus { PENDING, SENT, FAILED, PERMISSION_DENIED, MALFORMED, RECEIVED }
```

`RECEIVED` is the only valid status for INBOUND events. It is set at append time
and never transitions.

## 5. Permission Flow & UI

### Runtime permission

`RECEIVE_SMS` is a dangerous runtime permission, requested the same way as
`SEND_SMS`:

- On launch, `MainActivity` checks both permissions independently.
- The status card now has **three rows** (was two): SMS send permission, SMS
  receive permission, FCM token.
- Each permission row has its own Grant button and its own
  `rememberLauncherForActivityResult(RequestPermission)` launcher.
- The existing `LifecycleEventObserver` re-checks BOTH permissions on `ON_RESUME`
  so flipping the toggle in system settings is reflected when the user returns.
- The Test FAB visibility remains gated on `SEND_SMS` only (inbound is unrelated).
- If `RECEIVE_SMS` is never granted, `InboundSmsReceiver` is never invoked by the
  system. The app continues to function for outbound. The status row makes it
  obvious why no inbound rows are appearing.

### Updated screen layout (Sent tab)

```
┌──────────────────────────────────────────────┐
│  SMS Relay                                   │   TopAppBar
├──────────────────────────────────────────────┤
│ ┌──────────────────────────────────────────┐ │
│ │ ● Send SMS permission granted        ✓   │ │
│ │ ● Receive SMS permission missing  Grant  │ │   StatusCard (3 rows)
│ │ ● FCM token  e3a8…f10c          Copy     │ │
│ └──────────────────────────────────────────┘ │
│                                              │
│ ┌─────────┬──────────┐                       │
│ │  Sent   │ Received │                       │   TabRow
│ └─────────┴──────────┘                       │
│ ┌──────────────────────────────────────────┐ │
│ │ ✓  14:23   +1 555-123-4567               │ │
│ │    Order #4821 shipped — tracking…       │ │   filtered LazyColumn
│ ├──────────────────────────────────────────┤ │   (OUTBOUND only)
│ │ ⏳  14:21   +1 555-987-6543              │ │
│ │    Reminder: appointment tomorrow…       │ │
│ ├──────────────────────────────────────────┤ │
│ │ ✗  14:18   +1 555-000-1234               │ │
│ │    no_service                            │ │
│ └──────────────────────────────────────────┘ │
│                                              │
│                                  ┌─────────┐ │
│                                  │ + Test  │ │   FAB (Sent tab only,
│                                  └─────────┘ │   requires SEND_SMS)
└──────────────────────────────────────────────┘
```

### Received tab

When the **Received** tab is selected, the LazyColumn filters to
`direction == INBOUND` events, the FAB is hidden, and the empty state text
changes accordingly.

```
│ ┌──────────────────────────────────────────┐ │
│ │ ⬇  14:25   +1 555-555-1212               │ │
│ │    Got your message, thanks               │ │
│ ├──────────────────────────────────────────┤ │
│ │ ⬇  14:10   +1 555-222-3333               │ │
│ │    Reply STOP to unsubscribe              │ │
│ └──────────────────────────────────────────┘ │
```

### Composable additions / changes (all in `MainActivity.kt`)

| Composable | Change |
|---|---|
| `SmsRelayScreen` | Add `selectedTab: Tab` state (`Tab.SENT` / `Tab.RECEIVED`). Add second permission launcher for `RECEIVE_SMS`. Filter events by direction. Hide FAB on Received tab. |
| `StatusCard` | Add a third row mirroring the existing permission row, for `RECEIVE_SMS`. |
| `RelayTabs` (new) | Material3 `TabRow` with two `Tab` entries; calls `onTabSelected(Tab)`. |
| `HistoryList` | Empty-state text depends on tab and permission state: Sent → existing "No messages yet…"; Received tab with permission granted → "No inbound messages yet."; Received tab without permission → "Grant Receive SMS permission to see inbound messages." |
| `EventRow` | Use a direction-aware status icon (mapping below). Address label is unchanged. |

### Icon / color mapping

| Direction + status | Icon | Tint |
|---|---|---|
| OUTBOUND + SENT | `Icons.Filled.CheckCircle` | `colorScheme.primary` |
| OUTBOUND + PENDING | `Icons.Filled.HourglassTop` | `colorScheme.outline` |
| OUTBOUND + FAILED / MALFORMED / PERMISSION_DENIED | `Icons.Filled.Error` | `colorScheme.error` |
| INBOUND + RECEIVED | `Icons.Filled.CallReceived` | `colorScheme.primary` |

`CallReceived` is provided by `material-icons-extended` (already on the
classpath). The icon doesn't need RTL mirroring (it's an angled glyph, not a
straight directional arrow), so the regular `Filled` namespace is correct.

### State summary (added to `SmsRelayScreen`)

```kotlin
var selectedTab by remember { mutableStateOf(Tab.SENT) }
var sendPermissionGranted by remember { mutableStateOf(...) }
var receivePermissionGranted by remember { mutableStateOf(...) }

val filteredEvents = remember(events, selectedTab) {
    val wanted = when (selectedTab) {
        Tab.SENT -> SmsDirection.OUTBOUND
        Tab.RECEIVED -> SmsDirection.INBOUND
    }
    events.filter { it.direction == wanted }
}
```

## 6. `InboundSmsReceiver` Behavior

```kotlin
class InboundSmsReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.applicationContext as SmsApp

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val grouped: Map<String, List<SmsMessage>> =
            messages.groupBy { it.originatingAddress.orEmpty() }

        val pendingResult = goAsync()
        scope.launch {
            try {
                for ((address, parts) in grouped) {
                    if (address.isEmpty()) continue
                    val body = parts.joinToString("") { it.messageBody.orEmpty() }
                    if (body.isEmpty()) continue
                    val timestamp = parts.minOfOrNull { it.timestampMillis }
                        ?: System.currentTimeMillis()
                    app.eventLog.append(
                        SmsEvent(
                            id = UUID.randomUUID().toString(),
                            timestamp = timestamp,
                            to = address,
                            body = body,
                            status = SmsStatus.RECEIVED,
                            direction = SmsDirection.INBOUND,
                        ),
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
```

### Edge cases

| Case | Behavior |
|---|---|
| Multipart message > 160 chars from one sender | Concatenated into one `SmsEvent`. |
| Multi-sender broadcast (rare) | Grouped by `originatingAddress`; one event per sender. |
| Missing / empty `originatingAddress` | Skipped (malformed broadcast). |
| Empty `messageBody` (silent SMS / WAP push slipping through) | Skipped. |
| Inbound from a number that's also in outbound history | Logged independently; no correlation. (Thread-view UI is out of scope.) |
| `RECEIVE_SMS` not granted | Receiver is never invoked. App still functions for outbound. |

## 7. Testing & Verification

### Automated tests (`EventLogTest.kt`)

1. **Old JSON deserializes with default direction.** Construct a JSON string for
   an `SmsEvent` *without* the `direction` field and decode it — assert
   `direction == OUTBOUND`. Guards backward compat with logs persisted before this
   feature.

2. **Inbound event round-trips.** Build an `SmsEvent` with
   `direction = INBOUND` and `status = RECEIVED`, encode, decode, assert equal.

3. **`RECEIVED` status round-trips inside a list.** Encode a list with mixed
   statuses including `RECEIVED`, round-trip, assert all preserved.

No tests for `InboundSmsReceiver` (Android framework class; not unit-testable).

### Manual verification ladder

| Level | What you're testing | How |
|---|---|---|
| **1. Permission UI** | Status card third row + Grant button | Open the app. Tap **Grant** on the new "Receive SMS permission" row. Allow in the system dialog. Status flips green. Switch to the Received tab — empty state should now read "No inbound messages yet." (not the permission prompt). |
| **2. Single-segment inbound** | Receiver wiring + manifest + reassembly path | Have another phone (or the relay phone itself, via Messages app) text the relay phone a short message like `Hello relay`. Within a few seconds, switch to the Received tab — a row should appear with the sender's number and `Hello relay` as the body. |
| **3. Multipart inbound** | Reassembly logic | Send a >160-character SMS to the relay phone. Confirm it appears as a **single** row in Received (not 2+), with the full body visible after tap-to-expand. |

### Failure modes and what they tell you

- **Nothing in Received tab:** receiver isn't firing. Check (a) `RECEIVE_SMS`
  granted, (b) manifest `<receiver>` declaration present, (c) app process not
  force-stopped (open once if it has been).
- **Inbound row missing body:** WAP push / silent SMS; the `body.isEmpty()` skip
  caught it. Not a bug.
- **Multipart shows as 2+ rows:** parts arrived in separate broadcasts (rare
  carrier-dependent case). Out of scope to fix.

## 8. Out of Scope

- **Webhook forwarding** of inbound events to the user's email server. Deferred
  until the user has a concrete server-side handler in mind. The `direction`
  field on `SmsEvent` is the seam where this will plug in.
- **Correlation between inbound replies and prior outbound events** (e.g., a
  thread view UI grouping by phone number). Useful eventually; not now.
- **MMS** (images, group chats). Different broadcast (`WAP_PUSH_DELIVER_ACTION` +
  content-provider walks); not in scope.
- **Reply UI** from inside the app. User long-presses the row in their normal
  Messages app to reply.
- **System notification on inbound.** App stays silent. User checks the Received
  tab when they want to see what came in. Matches the existing outbound design.
- **Becoming the default SMS app.** Not needed — passive listening via
  `SMS_RECEIVED` works alongside the existing Messages app and avoids the
  default-app complexity.
