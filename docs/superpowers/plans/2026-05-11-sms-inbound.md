# SMS Inbound Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Extend the SMS relay to also receive inbound SMS, log every received message in a new "Received" tab, and keep the outbound flow unchanged. No webhook forwarding yet; the `direction` field on `SmsEvent` is the seam for a future forwarding task.

**Architecture:** A manifest-declared `BroadcastReceiver` listens for `android.provider.Telephony.SMS_RECEIVED`. It reassembles multipart parts grouped by `originatingAddress` and appends one `SmsEvent(direction = INBOUND, status = RECEIVED)` per logical message to the existing `EventLogStore`. The Compose UI gains a `TabRow` (Sent / Received) and filters the existing events flow by direction.

**Tech Stack:**
- Kotlin 2.0.21, Android Gradle Plugin 9.0.1
- Jetpack Compose (Material3) — already in project
- DataStore-preferences + `kotlinx-serialization-json` — already in project
- `material-icons-extended` — already in project (for `Icons.Filled.CallReceived`)

**Spec:** `docs/superpowers/specs/2026-05-11-sms-inbound-design.md`

**File map:**

| File | Status | Task |
|---|---|---|
| `app/src/main/java/com/example/signalwire/EventLog.kt` | Modify | 1 |
| `app/src/test/java/com/example/signalwire/EventLogTest.kt` | Modify | 1 |
| `app/src/main/java/com/example/signalwire/InboundSmsReceiver.kt` | Create | 2 |
| `app/src/main/AndroidManifest.xml` | Modify | 3 |
| `app/src/main/java/com/example/signalwire/MainActivity.kt` | Replace | 4 |

---

## Task 1: Extend the data model (TDD)

Adds `SmsDirection` enum, a `direction: SmsDirection = SmsDirection.OUTBOUND` field on `SmsEvent`, and a new `RECEIVED` value on `SmsStatus`. The default on `direction` is what keeps already-persisted log entries (without a `direction` key) deserializing correctly.

Three new tests cover the round-trips. The existing four tests must still pass.

**Files:**
- Modify: `app/src/test/java/com/example/signalwire/EventLogTest.kt`
- Modify: `app/src/main/java/com/example/signalwire/EventLog.kt`

- [ ] **Step 1: Add the three new failing tests**

Append the following three test methods to the existing `EventLogTest` class in `app/src/test/java/com/example/signalwire/EventLogTest.kt`, immediately before the closing `}` of the class. Do NOT touch the existing four tests.

```kotlin
    @Test
    fun `old JSON without direction field deserializes with OUTBOUND default`() {
        val oldJson = """{"id":"x","timestamp":1,"to":"+15551111111","body":"hi","status":"SENT"}"""
        val decoded = json.decodeFromString<SmsEvent>(oldJson)
        assertEquals(SmsDirection.OUTBOUND, decoded.direction)
        assertEquals("x", decoded.id)
        assertEquals("hi", decoded.body)
    }

    @Test
    fun `INBOUND event round-trips through JSON`() {
        val event = SmsEvent(
            id = "inbound-1",
            timestamp = 1_700_000_000_000L,
            to = "+15559999999",
            body = "reply text",
            status = SmsStatus.RECEIVED,
            error = null,
            direction = SmsDirection.INBOUND,
        )
        val encoded = json.encodeToString(event)
        val decoded = json.decodeFromString<SmsEvent>(encoded)
        assertEquals(event, decoded)
    }

    @Test
    fun `RECEIVED status round-trips in a list`() {
        val list = listOf(
            SmsEvent("1", 1L, "+15551111111", "a", SmsStatus.SENT),
            SmsEvent("2", 2L, "+15552222222", "b", SmsStatus.RECEIVED, direction = SmsDirection.INBOUND),
        )
        val encoded = json.encodeToString(list)
        val decoded = json.decodeFromString<List<SmsEvent>>(encoded)
        assertEquals(list, decoded)
    }
```

- [ ] **Step 2: Run the tests and verify they fail**

```bash
./gradlew :app:testDebugUnitTest --tests "com.example.signalwire.EventLogTest"
```

Expected: FAIL — compile error. `SmsDirection` is not yet defined, and `SmsStatus.RECEIVED` is not yet a valid enum value. The 4 existing tests would still pass on their own, but compilation fails so nothing runs.

- [ ] **Step 3: Update `EventLog.kt` to add the data-model changes**

Replace the contents of `app/src/main/java/com/example/signalwire/EventLog.kt` with the following file. The only differences from the existing file are:
- `SmsStatus` enum gains a `RECEIVED` value.
- New `SmsDirection` enum.
- `SmsEvent` gets `val direction: SmsDirection = SmsDirection.OUTBOUND` as the LAST field.
- `EventLogStore` body is unchanged.

```kotlin
package com.example.signalwire

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.eventLogDataStore by preferencesDataStore(name = "event_log")
private val EVENTS_KEY = stringPreferencesKey("events_json")

internal const val MAX_EVENTS = 200

@Serializable
enum class SmsStatus { PENDING, SENT, FAILED, PERMISSION_DENIED, MALFORMED, RECEIVED }

@Serializable
enum class SmsDirection { OUTBOUND, INBOUND }

@Serializable
data class SmsEvent(
    val id: String,
    val timestamp: Long,
    val to: String,
    val body: String,
    val status: SmsStatus,
    val error: String? = null,
    val direction: SmsDirection = SmsDirection.OUTBOUND,
)

internal val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun capLog(events: List<SmsEvent>, max: Int = MAX_EVENTS): List<SmsEvent> =
    if (events.size <= max) events else events.takeLast(max)

class EventLogStore(private val context: Context) {

    val events: Flow<List<SmsEvent>> = context.eventLogDataStore.data.map { prefs ->
        prefs[EVENTS_KEY]?.let { json.decodeFromString<List<SmsEvent>>(it) } ?: emptyList()
    }

    suspend fun append(event: SmsEvent) {
        context.eventLogDataStore.edit { prefs ->
            val current = prefs[EVENTS_KEY]
                ?.let { json.decodeFromString<List<SmsEvent>>(it) }
                ?: emptyList()
            val next = capLog(current + event)
            prefs[EVENTS_KEY] = json.encodeToString(next)
        }
    }

    suspend fun update(id: String, status: SmsStatus, error: String? = null) {
        context.eventLogDataStore.edit { prefs ->
            val current = prefs[EVENTS_KEY]
                ?.let { json.decodeFromString<List<SmsEvent>>(it) }
                ?: emptyList()
            val next = current.map {
                if (it.id == id) it.copy(status = status, error = error) else it
            }
            prefs[EVENTS_KEY] = json.encodeToString(next)
        }
    }

    fun newEvent(
        to: String,
        body: String,
        status: SmsStatus,
        error: String? = null,
    ) = SmsEvent(
        id = UUID.randomUUID().toString(),
        timestamp = System.currentTimeMillis(),
        to = to,
        body = body,
        status = status,
        error = error,
    )
}
```

- [ ] **Step 4: Run the tests and verify all 7 pass**

```bash
./gradlew :app:testDebugUnitTest --tests "com.example.signalwire.EventLogTest"
```

Expected: `BUILD SUCCESSFUL`. All 7 tests pass (the original 4 plus the 3 new ones).

- [ ] **Step 5: Verify the rest of the app still compiles**

```bash
./gradlew :app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. `SmsSender.kt`, `FcmService.kt`, and `MainActivity.kt` all use the existing `EventLogStore.newEvent(...)` factory, which now produces `SmsEvent(direction = OUTBOUND)` by way of the default — no behavioral change for the outbound path.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/example/signalwire/EventLog.kt \
        app/src/test/java/com/example/signalwire/EventLogTest.kt
git commit -m "feat: add SmsDirection + RECEIVED status to event model"
```

---

## Task 2: Implement `InboundSmsReceiver`

A `BroadcastReceiver` for `SMS_RECEIVED`. Uses `Telephony.Sms.Intents.getMessagesFromIntent` to extract `SmsMessage` parts, groups them by sender, concatenates `messageBody` per group, and appends one `SmsEvent(direction = INBOUND, status = RECEIVED)` per logical message. Uses `goAsync()` so the suspend DataStore write completes before Android tears down the receiver.

**Files:**
- Create: `app/src/main/java/com/example/signalwire/InboundSmsReceiver.kt`

- [ ] **Step 1: Implement `InboundSmsReceiver.kt`**

Create `app/src/main/java/com/example/signalwire/InboundSmsReceiver.kt`:

```kotlin
package com.example.signalwire

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID

class InboundSmsReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.applicationContext as SmsApp

        val messages: Array<SmsMessage> =
            Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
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

- [ ] **Step 2: Verify the project compiles**

```bash
./gradlew :app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. The receiver class compiles. It's not yet registered in the manifest, so Android will not invoke it — that's the next task.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/example/signalwire/InboundSmsReceiver.kt
git commit -m "feat: InboundSmsReceiver with multipart reassembly"
```

---

## Task 3: Register receiver + add `RECEIVE_SMS` permission

Adds the `RECEIVE_SMS` permission and the `<receiver>` element so Android delivers `SMS_RECEIVED` broadcasts to `InboundSmsReceiver`.

**Files:**
- Modify: `app/src/main/AndroidManifest.xml`

- [ ] **Step 1: Replace `AndroidManifest.xml`**

Replace the contents of `app/src/main/AndroidManifest.xml` with the following. The only differences from the existing manifest are:
- A new `<uses-permission android:name="android.permission.RECEIVE_SMS" />` line after the existing `SEND_SMS` line.
- A new `<receiver>` block for `InboundSmsReceiver` inside `<application>`, placed after the `<service>` and before the `<activity>`.

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.SEND_SMS" />
    <uses-permission android:name="android.permission.RECEIVE_SMS" />

    <application
        android:name=".SmsApp"
        android:allowBackup="true"
        android:dataExtractionRules="@xml/data_extraction_rules"
        android:fullBackupContent="@xml/backup_rules"
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name"
        android:roundIcon="@mipmap/ic_launcher_round"
        android:supportsRtl="true"
        android:theme="@style/Theme.SignalWire">

        <service
            android:name=".FcmService"
            android:exported="false">
            <intent-filter>
                <action android:name="com.google.firebase.MESSAGING_EVENT" />
            </intent-filter>
        </service>

        <receiver
            android:name=".InboundSmsReceiver"
            android:exported="true"
            android:permission="android.permission.BROADCAST_SMS">
            <intent-filter android:priority="999">
                <action android:name="android.provider.Telephony.SMS_RECEIVED" />
            </intent-filter>
        </receiver>

        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:label="@string/app_name"
            android:theme="@style/Theme.SignalWire">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />

                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>

</manifest>
```

- [ ] **Step 2: Verify the build**

```bash
./gradlew :app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. (A lint warning about `PermissionImpliesUnsupportedChromeOsHardware` is expected and unrelated to this task — it was present before, and is irrelevant for a personal-use Android app.)

- [ ] **Step 3: Commit**

```bash
git add app/src/main/AndroidManifest.xml
git commit -m "feat: register InboundSmsReceiver + RECEIVE_SMS permission"
```

---

## Task 4: Replace `MainActivity.kt` with the tabbed UI

Replaces the single-list screen with a two-tab screen (Sent / Received). Adds a third permission row in the status card for `RECEIVE_SMS`. Filters events by direction per active tab. Hides the Test FAB when the Received tab is selected.

**Files:**
- Modify: `app/src/main/java/com/example/signalwire/MainActivity.kt` (full replacement)

- [ ] **Step 1: Replace `MainActivity.kt`**

Replace the contents of `app/src/main/java/com/example/signalwire/MainActivity.kt` with:

```kotlin
package com.example.signalwire

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallReceived
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.signalwire.ui.theme.SignalWireTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class RelayTab { SENT, RECEIVED }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = applicationContext as SmsApp
        setContent {
            SignalWireTheme {
                SmsRelayScreen(
                    eventLog = app.eventLog,
                    tokenStore = app.tokenStore,
                    smsSender = app.smsSender,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmsRelayScreen(
    eventLog: EventLogStore,
    tokenStore: TokenStore,
    smsSender: SmsSender,
) {
    val context = LocalContext.current
    val events by eventLog.events.collectAsState(initial = emptyList())
    val token by tokenStore.token.collectAsState(initial = null)
    var sendPermissionGranted by remember {
        mutableStateOf(checkPermission(context, Manifest.permission.SEND_SMS))
    }
    var receivePermissionGranted by remember {
        mutableStateOf(checkPermission(context, Manifest.permission.RECEIVE_SMS))
    }
    var showTestDialog by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(RelayTab.SENT) }

    val sendPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> sendPermissionGranted = granted }

    val receivePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> receivePermissionGranted = granted }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                sendPermissionGranted = checkPermission(context, Manifest.permission.SEND_SMS)
                receivePermissionGranted = checkPermission(context, Manifest.permission.RECEIVE_SMS)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val filteredEvents = remember(events, selectedTab) {
        val wanted = when (selectedTab) {
            RelayTab.SENT -> SmsDirection.OUTBOUND
            RelayTab.RECEIVED -> SmsDirection.INBOUND
        }
        events.filter { it.direction == wanted }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("SMS Relay") }) },
        floatingActionButton = {
            if (sendPermissionGranted && selectedTab == RelayTab.SENT) {
                ExtendedFloatingActionButton(
                    onClick = { showTestDialog = true },
                    icon = { Icon(Icons.Filled.Send, contentDescription = null) },
                    text = { Text("Test") },
                )
            }
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusCard(
                sendPermissionGranted = sendPermissionGranted,
                receivePermissionGranted = receivePermissionGranted,
                token = token,
                onGrantSend = { sendPermissionLauncher.launch(Manifest.permission.SEND_SMS) },
                onGrantReceive = { receivePermissionLauncher.launch(Manifest.permission.RECEIVE_SMS) },
                onCopyToken = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("FCM token", token ?: ""))
                },
            )
            RelayTabs(selectedTab = selectedTab, onTabSelected = { selectedTab = it })
            HistoryList(
                events = filteredEvents,
                tab = selectedTab,
                receivePermissionGranted = receivePermissionGranted,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }

    if (showTestDialog) {
        TestSendDialog(
            onSend = { to, body ->
                smsSender.send(to, body)
                showTestDialog = false
            },
            onDismiss = { showTestDialog = false },
        )
    }
}

@Composable
fun StatusCard(
    sendPermissionGranted: Boolean,
    receivePermissionGranted: Boolean,
    token: String?,
    onGrantSend: () -> Unit,
    onGrantReceive: () -> Unit,
    onCopyToken: () -> Unit,
) {
    Card {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PermissionRow(
                granted = sendPermissionGranted,
                grantedLabel = "Send SMS permission granted",
                missingLabel = "Send SMS permission missing",
                onGrant = onGrantSend,
            )
            PermissionRow(
                granted = receivePermissionGranted,
                grantedLabel = "Receive SMS permission granted",
                missingLabel = "Receive SMS permission missing",
                onGrant = onGrantReceive,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (token != null) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("FCM token  ${shortToken(token)}", Modifier.weight(1f))
                    IconButton(onClick = onCopyToken) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy token")
                    }
                } else {
                    Icon(
                        Icons.Filled.HourglassTop,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("FCM token loading…")
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    granted: Boolean,
    grantedLabel: String,
    missingLabel: String,
    onGrant: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (granted) {
            Icon(
                Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(8.dp))
            Text(grantedLabel, Modifier.weight(1f))
        } else {
            Icon(
                Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.width(8.dp))
            Text(missingLabel, Modifier.weight(1f))
            TextButton(onClick = onGrant) { Text("Grant") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelayTabs(selectedTab: RelayTab, onTabSelected: (RelayTab) -> Unit) {
    TabRow(selectedTabIndex = selectedTab.ordinal) {
        Tab(
            selected = selectedTab == RelayTab.SENT,
            onClick = { onTabSelected(RelayTab.SENT) },
            text = { Text("Sent") },
        )
        Tab(
            selected = selectedTab == RelayTab.RECEIVED,
            onClick = { onTabSelected(RelayTab.RECEIVED) },
            text = { Text("Received") },
        )
    }
}

@Composable
fun HistoryList(
    events: List<SmsEvent>,
    tab: RelayTab,
    receivePermissionGranted: Boolean,
    modifier: Modifier = Modifier,
) {
    if (events.isEmpty()) {
        val message = when {
            tab == RelayTab.SENT ->
                "No messages yet. Tap \"Test\" below to verify your phone can send SMS."
            tab == RelayTab.RECEIVED && !receivePermissionGranted ->
                "Grant Receive SMS permission to see inbound messages."
            else -> "No inbound messages yet."
        }
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.outline,
            )
        }
        return
    }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(events.asReversed(), key = { it.id }) { event ->
            EventRow(
                event = event,
                expanded = expanded[event.id] == true,
                onToggle = { expanded[event.id] = !(expanded[event.id] == true) },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventRow(event: SmsEvent, expanded: Boolean, onToggle: () -> Unit) {
    val (icon, tint) = statusIcon(event.direction, event.status)
    Card(onClick = onToggle) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = tint)
                Spacer(Modifier.width(8.dp))
                Text(formatTime(event.timestamp), style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(12.dp))
                Text(
                    event.to,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                event.body,
                style = MaterialTheme.typography.bodySmall,
                maxLines = if (expanded) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (expanded && event.error != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Error: ${event.error}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
fun TestSendDialog(onSend: (String, String) -> Unit, onDismiss: () -> Unit) {
    var to by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Test send") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = to,
                    onValueChange = { to = it },
                    label = { Text("To (e.g. +15551234567)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text("Body") },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSend(to, body) },
                enabled = to.isNotBlank() && body.isNotBlank(),
            ) { Text("Send") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun statusIcon(
    direction: SmsDirection,
    status: SmsStatus,
): Pair<ImageVector, Color> = when {
    direction == SmsDirection.INBOUND ->
        Icons.Filled.CallReceived to MaterialTheme.colorScheme.primary
    status == SmsStatus.SENT ->
        Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
    status == SmsStatus.PENDING ->
        Icons.Filled.HourglassTop to MaterialTheme.colorScheme.outline
    else ->
        Icons.Filled.Error to MaterialTheme.colorScheme.error
}

private fun checkPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) ==
        PackageManager.PERMISSION_GRANTED

private fun shortToken(token: String): String =
    if (token.length <= 12) token else "${token.take(4)}…${token.takeLast(4)}"

private fun formatTime(epochMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
```

Key differences from the prior `MainActivity.kt`:
- New `enum class RelayTab { SENT, RECEIVED }` at file scope.
- `SmsRelayScreen` now holds `sendPermissionGranted`, `receivePermissionGranted`, and `selectedTab` state, plus a second `rememberLauncherForActivityResult` for receive permission.
- `LifecycleEventObserver` re-checks both permissions on `ON_RESUME`.
- Events are filtered by direction per active tab via `remember(events, selectedTab)`.
- `StatusCard` takes two permission booleans and two grant callbacks; row rendering is factored out into a private `PermissionRow` composable.
- New `RelayTabs` composable wraps Material3 `TabRow` + two `Tab` entries.
- `HistoryList` takes a `tab` and `receivePermissionGranted` to render the right empty-state text.
- `EventRow` calls `statusIcon(direction, status)` (new signature) — `Icons.Filled.CallReceived` is used for INBOUND/RECEIVED rows; outbound statuses are mapped as before.
- `statusIcon`'s signature changed from `(SmsStatus)` to `(SmsDirection, SmsStatus)`.
- Old `checkSmsPermission(context)` helper is renamed to the generic `checkPermission(context, permission)`.
- The FAB visibility now requires BOTH `sendPermissionGranted == true` AND `selectedTab == RelayTab.SENT`.

- [ ] **Step 2: Verify build**

```bash
./gradlew :app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. Compose compiler should validate all `@Composable` usages without error. If you get "unresolved reference: CallReceived", confirm `material-icons-extended` is in `app/build.gradle.kts` (it was added by Task 1 of the outbound plan; should already be there).

- [ ] **Step 3: Install and verify the UI renders (skip if no device)**

```bash
./gradlew :app:installDebug
adb shell am start -n com.example.signalwire/.MainActivity
```

Verify on the device:
- Status card shows **three** rows (Send permission, Receive permission, FCM token).
- TabRow shows "Sent" and "Received".
- When **Sent** tab is selected: the existing outbound history is visible; the Test FAB appears in the bottom-right (assuming `SEND_SMS` is granted).
- When **Received** tab is selected: the Test FAB disappears; the empty state reads "Grant Receive SMS permission to see inbound messages." if `RECEIVE_SMS` is not granted, otherwise "No inbound messages yet."
- Tapping **Grant** on the Receive row shows the system permission dialog and updates the row when granted.

If no device available, skip and report it.

- [ ] **Step 4: Commit**

```bash
git add app/src/main/java/com/example/signalwire/MainActivity.kt
git commit -m "feat: tabbed Sent/Received UI with receive-permission row"
```

---

## Task 5: Manual end-to-end verification ladder

Confirms the receiver fires for real SMS, multipart works, and the UI surfaces inbound rows correctly. Requires the SIM to be active and the relay phone to be able to receive SMS.

**Files:** none modified — this task is verification.

- [ ] **Step 1: Level 1 — permission UI**

On the phone:
1. Open the app.
2. Tap **Grant** on the new "Receive SMS permission" row.
3. System dialog → Allow.
4. The Receive permission row flips green.
5. Tap the **Received** tab. Empty state should now read "No inbound messages yet." (instead of the Grant prompt).

If the row doesn't flip green, escalate as BLOCKED — the permission flow isn't wired up.

- [ ] **Step 2: Level 2 — single-segment inbound SMS**

From another phone (or from the relay phone's own Messages app sending to itself if your carrier supports self-SMS):
1. Send a short message like `Hello relay` to the relay phone's number.
2. Open the SMS Relay app on the relay phone.
3. Tap the **Received** tab.

Expected:
- Within a few seconds (carrier latency), a new row appears at the top of the Received tab with:
  - The sender's number in the `to` field
  - `Hello relay` as the body
  - An incoming-arrow icon (`Icons.Filled.CallReceived`) in green/primary tint

If no row appears, in order:
- Confirm `RECEIVE_SMS` permission is granted in the app.
- Confirm the app process hasn't been force-stopped (open it once if it has been — Android won't deliver broadcasts to force-stopped apps).
- Check that the manifest `<receiver>` declaration was committed correctly.

- [ ] **Step 3: Level 3 — multipart inbound SMS**

From another phone, send a long SMS to the relay phone — a paragraph of ~200+ characters. Example body:
```
This is a longer test message intended to exceed the single-segment SMS length so that we can verify the multipart reassembly logic in the InboundSmsReceiver. It should arrive as one row in the Received tab, with all the text concatenated together when expanded.
```

Expected:
- A single row appears in the Received tab (not 2+ separate rows).
- Tap the row to expand it — the full body should be visible.

If the message shows up as 2+ separate rows, the carrier delivered the parts in separate broadcasts (rare, out of scope per the spec).

- [ ] **Step 4: Final commit (if anything was added)**

Verification adds nothing to the repo, but confirm the working tree is clean:

```bash
git status
```

Expected: nothing to commit.

---

## Summary checklist

- [ ] Task 1: Data model extended (TDD, 7 tests passing)
- [ ] Task 2: `InboundSmsReceiver` implemented
- [ ] Task 3: Manifest receiver + RECEIVE_SMS permission registered
- [ ] Task 4: `MainActivity` replaced with tabbed UI
- [ ] Task 5: All three verification levels pass
