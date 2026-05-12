# Phone-Side SMS Dispatch Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Teach the Android relay to consume FCM dispatch payloads (multiple `{index, to, body}` recipients under one `dispatchId`), fan them out through `SmsSender` with 1-second pacing, and survive process death via WorkManager. The existing single-send `{to, body}` path stays untouched.

**Architecture:** A new `DispatchWorker` (`CoroutineWorker`) is enqueued by `FcmService` whenever the incoming FCM payload contains a `dispatch` data key. The worker parses the JSON, iterates recipients, calls `SmsSender.send(...)` with `dispatchId` + `dispatchIndex` so each `SmsEvent` is correlated, then `delay(1000)` between sends. WorkManager `enqueueUniqueWork(dispatchId, APPEND, ...)` makes multi-chunk dispatches process sequentially even if FCM delivers chunks out of order. Re-runs after process kill skip already-sent recipients by dedupe on `(dispatchId, dispatchIndex)`.

**Tech Stack:**
- Kotlin 2.0.21, Android Gradle Plugin 9.0.1
- WorkManager (`androidx.work:work-runtime-ktx`, new dependency)
- `kotlinx.serialization.json` (already in project)
- Existing: `SmsSender`, `EventLogStore`, Firebase Messaging

**Spec:** `docs/superpowers/specs/2026-05-11-webapp-sms-dispatch-design.md`

**Scope of this plan:** Phone-side changes only. The webapp side (`POST /api/dispatches` endpoint + React UI) is implemented separately by the webapp's repo.

**File map:**

| File | Status | Task |
|---|---|---|
| `app/src/test/java/com/example/signalwire/EventLogTest.kt` | Modify | 1 |
| `app/src/main/java/com/example/signalwire/EventLog.kt` | Modify | 1 |
| `gradle/libs.versions.toml` | Modify | 2 |
| `app/build.gradle.kts` | Modify | 2 |
| `app/src/test/java/com/example/signalwire/DispatchPayloadTest.kt` | Create | 3 |
| `app/src/main/java/com/example/signalwire/DispatchPayload.kt` | Create | 3 |
| `app/src/main/java/com/example/signalwire/SmsSender.kt` | Modify | 4 |
| `app/src/main/java/com/example/signalwire/DispatchWorker.kt` | Create | 5 |
| `app/src/main/java/com/example/signalwire/FcmService.kt` | Modify | 6 |

---

## Task 1: Extend `SmsEvent` with `dispatchId` + `dispatchIndex` (TDD)

Adds two optional fields to `SmsEvent` so each send can be correlated back to the dispatch that produced it. The fields default to `null` so existing entries deserialize unchanged. Also extends the `newEvent` factory so callers can pass them in.

**Files:**
- Modify: `app/src/test/java/com/example/signalwire/EventLogTest.kt`
- Modify: `app/src/main/java/com/example/signalwire/EventLog.kt`

- [ ] **Step 1: Add three new failing tests to `EventLogTest`**

Append these three tests to `app/src/test/java/com/example/signalwire/EventLogTest.kt`, immediately before the closing `}` of the class. Do NOT touch the existing seven tests.

```kotlin
    @Test
    fun `SmsEvent dispatch fields default to null`() {
        val event = SmsEvent(
            id = "x",
            timestamp = 1L,
            to = "+15551111111",
            body = "hi",
            status = SmsStatus.SENT,
        )
        assertEquals(null, event.dispatchId)
        assertEquals(null, event.dispatchIndex)
    }

    @Test
    fun `SmsEvent with dispatch fields round-trips through JSON`() {
        val event = SmsEvent(
            id = "ev-1",
            timestamp = 1_700_000_000_000L,
            to = "+15551234567",
            body = "Hi Alice",
            status = SmsStatus.SENT,
            error = null,
            direction = SmsDirection.OUTBOUND,
            dispatchId = "5f6c2b1a-0000-1111-2222-333344445555",
            dispatchIndex = 7,
        )
        val encoded = json.encodeToString(event)
        val decoded = json.decodeFromString<SmsEvent>(encoded)
        assertEquals(event, decoded)
    }

    @Test
    fun `old JSON without dispatch fields deserializes with null defaults`() {
        val oldJson = """{"id":"x","timestamp":1,"to":"+15551111111","body":"hi","status":"SENT","direction":"OUTBOUND"}"""
        val decoded = json.decodeFromString<SmsEvent>(oldJson)
        assertEquals(null, decoded.dispatchId)
        assertEquals(null, decoded.dispatchIndex)
    }
```

- [ ] **Step 2: Run the tests and verify they fail**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:testDebugUnitTest --tests "com.example.signalwire.EventLogTest"
```

Expected: FAIL — compile error. `dispatchId` and `dispatchIndex` are not yet on `SmsEvent`.

- [ ] **Step 3: Add the fields to `SmsEvent` and extend the `newEvent` factory**

In `app/src/main/java/com/example/signalwire/EventLog.kt`, modify the `SmsEvent` data class and the `EventLogStore.newEvent` method.

Replace the `SmsEvent` data class (lines 25-34) with:

```kotlin
@Serializable
data class SmsEvent(
    val id: String,
    val timestamp: Long,
    val to: String,
    val body: String,
    val status: SmsStatus,
    val error: String? = null,
    val direction: SmsDirection = SmsDirection.OUTBOUND,
    val dispatchId: String? = null,
    val dispatchIndex: Int? = null,
)
```

Replace the `newEvent` function inside `EventLogStore` (lines 72-84) with:

```kotlin
    fun newEvent(
        to: String,
        body: String,
        status: SmsStatus,
        error: String? = null,
        dispatchId: String? = null,
        dispatchIndex: Int? = null,
    ) = SmsEvent(
        id = UUID.randomUUID().toString(),
        timestamp = System.currentTimeMillis(),
        to = to,
        body = body,
        status = status,
        error = error,
        dispatchId = dispatchId,
        dispatchIndex = dispatchIndex,
    )
```

- [ ] **Step 4: Run the tests and verify all 10 pass**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:testDebugUnitTest --tests "com.example.signalwire.EventLogTest"
```

Expected: `BUILD SUCCESSFUL`. All 10 tests pass (7 existing + 3 new). Look at `app/build/test-results/testDebugUnitTest/TEST-com.example.signalwire.EventLogTest.xml` if you want to confirm counts.

- [ ] **Step 5: Verify the rest of the app still compiles**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. Existing callers of `newEvent(to, body, status, error?)` keep working — the two new params have defaults.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/example/signalwire/EventLog.kt \
        app/src/test/java/com/example/signalwire/EventLogTest.kt
git commit -m "feat: add dispatchId/dispatchIndex correlation fields to SmsEvent"
```

---

## Task 2: Add WorkManager dependency

Adds `androidx.work:work-runtime-ktx` so the `DispatchWorker` (Task 5) can compile. Pure plumbing — no behavior change.

**Files:**
- Modify: `gradle/libs.versions.toml`
- Modify: `app/build.gradle.kts`

- [ ] **Step 1: Add the version + library alias to `gradle/libs.versions.toml`**

In `gradle/libs.versions.toml`, add a version under the `[versions]` block (after `googleServices`):

```toml
workManager = "2.10.0"
```

And add a library alias under the `[libraries]` block (after `firebase-messaging`):

```toml
androidx-work-runtime-ktx = { group = "androidx.work", name = "work-runtime-ktx", version.ref = "workManager" }
```

- [ ] **Step 2: Reference the new library in `app/build.gradle.kts`**

In `app/build.gradle.kts`, add a new line inside the `dependencies { ... }` block, immediately after the existing `implementation(libs.firebase.messaging)` line:

```kotlin
    implementation(libs.androidx.work.runtime.ktx)
```

- [ ] **Step 3: Verify build**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. Gradle pulls the new dependency.

- [ ] **Step 4: Commit**

```bash
git add gradle/libs.versions.toml app/build.gradle.kts
git commit -m "deps: add androidx.work runtime for DispatchWorker"
```

---

## Task 3: Create `DispatchPayload.kt` (TDD)

`@Serializable` data classes that mirror the FCM payload contract from the spec. Pure data, no logic. Tested via a small JSON round-trip.

**Files:**
- Create: `app/src/test/java/com/example/signalwire/DispatchPayloadTest.kt`
- Create: `app/src/main/java/com/example/signalwire/DispatchPayload.kt`

- [ ] **Step 1: Write the failing test**

Create `app/src/test/java/com/example/signalwire/DispatchPayloadTest.kt`:

```kotlin
package com.example.signalwire

import org.junit.Assert.assertEquals
import org.junit.Test

class DispatchPayloadTest {

    @Test
    fun `parses the canonical FCM dispatch payload from the spec`() {
        val raw = """
            {
              "dispatchId": "5f6c2b1a-0000-1111-2222-333344445555",
              "chunkIndex": 0,
              "chunkTotal": 3,
              "recipients": [
                {"index": 0, "to": "+15551234567", "body": "Hi Alice, your appt is at 3"},
                {"index": 1, "to": "+15557654321", "body": "Hi Bob, yours is at 4"}
              ]
            }
        """.trimIndent()

        val payload = json.decodeFromString<DispatchPayload>(raw)

        assertEquals("5f6c2b1a-0000-1111-2222-333344445555", payload.dispatchId)
        assertEquals(0, payload.chunkIndex)
        assertEquals(3, payload.chunkTotal)
        assertEquals(2, payload.recipients.size)
        assertEquals(DispatchRecipient(index = 0, to = "+15551234567", body = "Hi Alice, your appt is at 3"), payload.recipients[0])
        assertEquals(DispatchRecipient(index = 1, to = "+15557654321", body = "Hi Bob, yours is at 4"), payload.recipients[1])
    }

    @Test
    fun `round-trips through JSON`() {
        val payload = DispatchPayload(
            dispatchId = "d1",
            chunkIndex = 1,
            chunkTotal = 2,
            recipients = listOf(
                DispatchRecipient(index = 50, to = "+15550000001", body = "x"),
                DispatchRecipient(index = 51, to = "+15550000002", body = "y"),
            ),
        )

        val encoded = json.encodeToString(DispatchPayload.serializer(), payload)
        val decoded = json.decodeFromString<DispatchPayload>(encoded)

        assertEquals(payload, decoded)
    }
}
```

- [ ] **Step 2: Run the test and verify it fails**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:testDebugUnitTest --tests "com.example.signalwire.DispatchPayloadTest"
```

Expected: FAIL — compile error. `DispatchPayload` and `DispatchRecipient` are not defined yet.

- [ ] **Step 3: Create `DispatchPayload.kt`**

Create `app/src/main/java/com/example/signalwire/DispatchPayload.kt`:

```kotlin
package com.example.signalwire

import kotlinx.serialization.Serializable

@Serializable
data class DispatchPayload(
    val dispatchId: String,
    val chunkIndex: Int,
    val chunkTotal: Int,
    val recipients: List<DispatchRecipient>,
)

@Serializable
data class DispatchRecipient(
    val index: Int,
    val to: String,
    val body: String,
)
```

- [ ] **Step 4: Run the test and verify it passes**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:testDebugUnitTest --tests "com.example.signalwire.DispatchPayloadTest"
```

Expected: `BUILD SUCCESSFUL`. Both tests pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/example/signalwire/DispatchPayload.kt \
        app/src/test/java/com/example/signalwire/DispatchPayloadTest.kt
git commit -m "feat: DispatchPayload + DispatchRecipient @Serializable data classes"
```

---

## Task 4: Extend `SmsSender.send` to accept `dispatchId` + `dispatchIndex`

Adds two optional parameters with `null` defaults so the existing test-FAB caller and the existing `FcmService` single-send caller are unaffected. The `DispatchWorker` (Task 5) is the only code that will pass them.

**Files:**
- Modify: `app/src/main/java/com/example/signalwire/SmsSender.kt`

- [ ] **Step 1: Modify the `send` signature and threading**

In `app/src/main/java/com/example/signalwire/SmsSender.kt`, replace the `send` function (lines 20-63) with:

```kotlin
    fun send(
        to: String,
        body: String,
        dispatchId: String? = null,
        dispatchIndex: Int? = null,
    ) {
        val cleanedTo = to.trim()
        val cleanedBody = body.trim()
        if (cleanedTo.isEmpty() || cleanedBody.isEmpty()) {
            scope.launch {
                eventLog.append(
                    eventLog.newEvent(
                        to = cleanedTo,
                        body = cleanedBody,
                        status = SmsStatus.MALFORMED,
                        error = "blank to or body",
                        dispatchId = dispatchId,
                        dispatchIndex = dispatchIndex,
                    ),
                )
            }
            return
        }

        val event = eventLog.newEvent(
            to = cleanedTo,
            body = cleanedBody,
            status = SmsStatus.PENDING,
            dispatchId = dispatchId,
            dispatchIndex = dispatchIndex,
        )
        scope.launch { eventLog.append(event) }

        try {
            val sm = context.getSystemService(SmsManager::class.java)
            val parts = sm.divideMessage(cleanedBody)
            val sentIntents = ArrayList<PendingIntent>(parts.size)
            for (i in parts.indices) {
                val intent = Intent(ACTION_SMS_SENT).apply {
                    setPackage(context.packageName)
                    putExtra(EXTRA_EVENT_ID, event.id)
                    putExtra(EXTRA_PART_INDEX, i)
                    putExtra(EXTRA_PART_COUNT, parts.size)
                }
                sentIntents += PendingIntent.getBroadcast(
                    context,
                    (event.id.hashCode() * 31) + i,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
            sm.sendMultipartTextMessage(cleanedTo, null, parts, sentIntents, null)
        } catch (e: IllegalArgumentException) {
            scope.launch {
                eventLog.update(event.id, SmsStatus.MALFORMED, e.message ?: "illegal_argument")
            }
        } catch (e: SecurityException) {
            scope.launch {
                eventLog.update(event.id, SmsStatus.PERMISSION_DENIED, e.message)
            }
        }
    }
```

(The only changes vs. the existing body are the two new parameters and the four call sites where `dispatchId`/`dispatchIndex` are now passed to `eventLog.newEvent(...)`. The SMS sending logic is untouched.)

- [ ] **Step 2: Verify the project compiles + existing tests still pass**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:assembleDebug :app:testDebugUnitTest
```

Expected: `BUILD SUCCESSFUL`. All 12 unit tests (10 EventLogTest + 2 DispatchPayloadTest) still pass.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/example/signalwire/SmsSender.kt
git commit -m "feat: thread dispatchId/dispatchIndex through SmsSender.send"
```

---

## Task 5: Create `DispatchWorker.kt`

A `CoroutineWorker` that parses a dispatch chunk from its input data, iterates recipients with 1-second pacing, dedupes against the existing `EventLogStore`, and delegates each send to `SmsSender`.

**Files:**
- Create: `app/src/main/java/com/example/signalwire/DispatchWorker.kt`

- [ ] **Step 1: Implement the worker**

Create `app/src/main/java/com/example/signalwire/DispatchWorker.kt`:

```kotlin
package com.example.signalwire

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

class DispatchWorker(
    context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val raw = inputData.getString(KEY_DISPATCH_JSON) ?: return Result.failure()
        val payload = try {
            json.decodeFromString<DispatchPayload>(raw)
        } catch (e: Exception) {
            return Result.failure()
        }

        val app = applicationContext as SmsApp
        val alreadyHandled = app.eventLog.events.first()
            .asSequence()
            .filter { it.dispatchId == payload.dispatchId }
            .filter { it.status == SmsStatus.SENT || it.status == SmsStatus.PENDING }
            .mapNotNull { it.dispatchIndex }
            .toSet()

        for ((position, recipient) in payload.recipients.withIndex()) {
            if (recipient.index in alreadyHandled) continue
            app.smsSender.send(
                to = recipient.to,
                body = recipient.body,
                dispatchId = payload.dispatchId,
                dispatchIndex = recipient.index,
            )
            if (position < payload.recipients.lastIndex) {
                delay(PACING_MS)
            }
        }

        return Result.success()
    }

    companion object {
        const val KEY_DISPATCH_JSON = "dispatch_json"
        private const val PACING_MS = 1000L
    }
}
```

- [ ] **Step 2: Verify the project compiles**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. The worker class compiles. It's not yet enqueued — `FcmService` still routes everything to the single-send path.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/example/signalwire/DispatchWorker.kt
git commit -m "feat: DispatchWorker — paced fan-out with idempotent retry"
```

---

## Task 6: Branch `FcmService` on dispatch payload

When the FCM `data` map contains a `dispatch` key, enqueue `DispatchWorker` via `WorkManager` with `uniqueWorkName = dispatchId` and policy `APPEND`. Otherwise fall through to the existing `{to, body}` single-send path unchanged.

**Files:**
- Modify: `app/src/main/java/com/example/signalwire/FcmService.kt`

- [ ] **Step 1: Add the dispatch branch**

In `app/src/main/java/com/example/signalwire/FcmService.kt`, replace the `onMessageReceived` function (lines 17-46) with:

```kotlin
    override fun onMessageReceived(message: RemoteMessage) {
        val app = applicationContext as SmsApp

        val dispatchJson = message.data["dispatch"]
        if (!dispatchJson.isNullOrEmpty()) {
            handleDispatch(dispatchJson)
            return
        }

        val to = message.data["to"]?.trim().orEmpty()
        val body = message.data["body"].orEmpty()

        if (to.isEmpty() || body.isEmpty()) {
            runBlocking {
                app.eventLog.append(
                    app.eventLog.newEvent(to, body, SmsStatus.MALFORMED, "missing to or body"),
                )
            }
            return
        }

        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.SEND_SMS,
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            runBlocking {
                app.eventLog.append(
                    app.eventLog.newEvent(to, body, SmsStatus.PERMISSION_DENIED),
                )
            }
            return
        }

        app.smsSender.send(to, body)
    }

    private fun handleDispatch(dispatchJson: String) {
        val dispatchId = try {
            json.decodeFromString<DispatchPayload>(dispatchJson).dispatchId
        } catch (e: Exception) {
            return
        }

        val request = OneTimeWorkRequestBuilder<DispatchWorker>()
            .setInputData(
                Data.Builder()
                    .putString(DispatchWorker.KEY_DISPATCH_JSON, dispatchJson)
                    .build(),
            )
            .build()

        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            dispatchId,
            ExistingWorkPolicy.APPEND,
            request,
        )
    }
```

Add these imports at the top of the file (alongside the existing ones):

```kotlin
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
```

- [ ] **Step 2: Verify the project compiles**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/example/signalwire/FcmService.kt
git commit -m "feat: FcmService routes dispatch payloads to DispatchWorker"
```

---

## Task 7: Manual end-to-end verification ladder

Confirms each behavior on a real device. Requires the smoke test from `docs/webapp-fcm-smoke-test.md` to be green first.

**Files:** none modified — this task is verification.

- [ ] **Step 1: Install the build and launch the app**

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home \
  ./gradlew :app:installDebug
adb shell am start -n com.example.signalwire/.MainActivity
```

Expected: The app opens. Status card shows `SEND_SMS` granted, `RECEIVE_SMS` granted (or whichever you'd granted earlier), and the FCM token. Sent / Received tabs render.

- [ ] **Step 2: Level 1 — single-recipient dispatch**

From the webapp (or a one-off Node script using the dispatch contract), POST a dispatch with one recipient to your own number:

```js
// scratch script — same shape as the smoke test but with dispatch payload
const admin = require('firebase-admin');
admin.initializeApp({ credential: admin.credential.applicationDefault() });

const dispatchId = require('crypto').randomUUID();

await admin.messaging().send({
  token: process.env.PHONE_FCM_TOKEN,
  data: {
    dispatch: JSON.stringify({
      dispatchId,
      chunkIndex: 0,
      chunkTotal: 1,
      recipients: [
        { index: 0, to: process.env.SMS_TO, body: 'Dispatch level 1' },
      ],
    }),
  },
  android: { priority: 'high' },
});
console.log('dispatchId =', dispatchId);
```

Expected on the phone within ~5 seconds:
- One new row in the **Sent** tab with status `SENT`, to your number, body "Dispatch level 1".
- The SMS arrives.

If the row appears but `dispatchId` doesn't seem set, that's still OK at the UI level — the field is on `SmsEvent` but the existing `EventRow` composable doesn't render it. To verify, tap the row to expand; or open the `app/build/intermediates` adb shell and inspect the DataStore. (Optional — the SMS arriving is the primary signal.)

- [ ] **Step 3: Level 2 — three-recipient dispatch (single chunk)**

Same script, but with three recipients:

```js
recipients: [
  { index: 0, to: '+1...', body: 'Dispatch level 2 — A' },
  { index: 1, to: '+1...', body: 'Dispatch level 2 — B' },
  { index: 2, to: '+1...', body: 'Dispatch level 2 — C' },
],
```

(Use numbers you can verify — your own number three times is fine; you'll receive three SMSes.)

Expected:
- Three new rows appear in the **Sent** tab.
- They appear roughly 1 second apart (pacing). Watch the timestamps.
- All three SMSes arrive.

If they all fire at once with no pacing, `delay(1000)` in the worker isn't being hit — re-check Task 5.

- [ ] **Step 4: Level 3 — multi-chunk dispatch**

Construct a dispatch with 60 recipients split into two chunks (chunk 0: indexes 0-49, chunk 1: indexes 50-59), fire both pushes back-to-back with the same `dispatchId`.

```js
const dispatchId = require('crypto').randomUUID();
const allRecipients = Array.from({ length: 60 }, (_, i) => ({
  index: i,
  to: process.env.SMS_TO,
  body: `Dispatch level 3 — row ${i}`,
}));

const chunk0 = allRecipients.slice(0, 50);
const chunk1 = allRecipients.slice(50);

for (const [chunkIndex, chunk] of [chunk0, chunk1].entries()) {
  await admin.messaging().send({
    token: process.env.PHONE_FCM_TOKEN,
    data: {
      dispatch: JSON.stringify({
        dispatchId,
        chunkIndex,
        chunkTotal: 2,
        recipients: chunk,
      }),
    },
    android: { priority: 'high' },
  });
}
```

Expected:
- 60 rows in the **Sent** tab over ~60 seconds.
- `index` values 0-59 are all present (none skipped, none duplicated).
- All 60 SMSes arrive in order.

Carrier rate limits *may* throttle if you actually send to 60 distinct numbers; sending all to your own number is fine for verification.

- [ ] **Step 5: Level 4 — idempotency under process kill**

1. Trigger a 10-recipient dispatch as in Level 2 (10 recipients, ~10s of work).
2. Within the first 2 seconds, force-stop the app:
   ```bash
   adb shell am force-stop com.example.signalwire
   ```
3. Wait 30 seconds. Reopen the app (`adb shell am start -n com.example.signalwire/.MainActivity`).

Expected:
- WorkManager picks the worker back up; remaining recipients send.
- The **Sent** tab shows 10 rows total, not 20. No duplicates.

(If the SmsManager broadcast was already in-flight for some sends at the moment of force-stop, you might see a few rows stuck in `PENDING`. That's expected; the dedupe treats `PENDING` as "already attempted" so it doesn't re-send.)

- [ ] **Step 6: Final commit — none expected**

```bash
git status
```

Expected: nothing to commit.

---

## Summary checklist

- [ ] Task 1: `SmsEvent` dispatch fields (TDD, 10 tests passing)
- [ ] Task 2: WorkManager dependency added
- [ ] Task 3: `DispatchPayload` + `DispatchRecipient` (TDD, 2 tests passing, 12 total)
- [ ] Task 4: `SmsSender.send` threads dispatch correlation
- [ ] Task 5: `DispatchWorker` paced fan-out with idempotent retry
- [ ] Task 6: `FcmService` routes dispatch payloads to `WorkManager`
- [ ] Task 7: All four verification levels pass on device
