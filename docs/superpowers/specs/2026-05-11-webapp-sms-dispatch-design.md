# Web App SMS Dispatch — Design

**Status:** Approved 2026-05-11
**Spans two repos:** the webapp (Node.js + React + Mongo, separate repo) and the existing Android relay (`SignalWire`, this repo).
**Prerequisite:** the FCM smoke test in `docs/webapp-fcm-smoke-test.md` passes — the webapp can already push a single `{to, body}` FCM payload that the phone turns into an SMS.

## 1. Purpose

Let the user trigger **batch SMS sends** from the webapp. The webapp accepts a dispatch (either one body to many recipients, or many `{to, body}` pairs), expands it into a flat list of recipients, and pushes it to the existing Android relay over FCM. The phone fans the list out via `SmsManager`, paced one second apart. Set-and-forget — no callback, no live status, no Mongo writes for dispatches. The user can inspect what was sent on the phone's own log.

This replaces ad-hoc manual sends from the phone's test FAB for any batch the user wants to fire from their normal webapp workflow.

## 2. Architecture & Data Flow

```
┌───────────────────────────────┐    ① POST /api/dispatches
│  Web app (Node + React)       │       (JWT bearer from user)
│                               │
│  /dispatch page  ──────────►  │  ② expand blast into {to,body} pairs
│                               │     + chunk into ≤50 / FCM push
│  routes/dispatches.js  ────►  │
│                               │  ③ admin.messaging().send({
│  services/fcm.js              │      token: PHONE_FCM_TOKEN,
│                               │      data: dispatchChunk,
└──────────────────┬────────────┘      android: { priority: 'high' } })
                   │
                   ▼
        ┌────────────────────┐
        │  Firebase Cloud    │
        │  Messaging         │
        └────────┬───────────┘
                 │  data push, high priority
                 ▼
┌──────────────────────────────────────────────────┐
│  Android phone (this repo, already running)      │
│                                                  │
│  FcmService                                      │
│    └─ if payload.dispatchId present:             │
│         enqueue DispatchWorker                   │
│             (uniqueWorkName = dispatchId,        │
│              policy = APPEND)                    │
│                                                  │
│  DispatchWorker (CoroutineWorker)                │
│    └─ for each recipient:                        │
│         SmsSender.send(to, body)                 │
│         delay 1000ms                             │
│       (writes one SmsEvent per recipient to      │
│        EventLogStore, tagged with dispatchId)    │
└──────────────────────────────────────────────────┘
```

**Key invariants:**

- The phone is offered exactly one payload shape per push: an array of `{to, body}` pairs plus a `dispatchId`. The webapp normalizes both blast and per-recipient inputs into this shape *before* pushing.
- One logical dispatch = one `dispatchId`, but may correspond to N FCM pushes (chunks). The phone treats each chunk as a separate WorkManager work item that appends to the same unique-work chain — chunks process sequentially regardless of FCM delivery order.
- No status flows back to the webapp. The phone's local `EventLogStore` is the only durable record of what got sent.

## 3. Scope

**In scope:**
- New `POST /api/dispatches` endpoint on the webapp (JWT-bearer auth, single-user app).
- New `/dispatch` React page in the webapp (mode toggle, send button, queued toast).
- Webapp-side recipient API integration is the *caller's* concern — this spec accepts whatever shape the user's existing recipient API returns and converts it into the request body shape below.
- Branch in the phone's existing `FcmService` to recognize dispatch payloads.
- New `DispatchWorker` on the phone.
- Additive fields on the phone's `SmsEvent` for dispatch correlation.

**Out of scope (do not build):**
- Status callback from phone → webapp.
- Mongo persistence of dispatches (the user's other application handles audit/history).
- Server-Sent Events / WebSockets / live progress UI.
- Per-recipient retry beyond what `SmsManager` already provides.
- Foreground service / persistent notification — WorkManager is sufficient for these batch sizes.
- Recipient list management UI (add/remove contacts, saved groups).
- CSV upload.
- Throttling configurability from the webapp (1s pacing is hard-coded on the phone).
- Multi-phone fan-out — there is one phone.
- Inbound SMS forwarding (already covered by `feature/sms-inbound`; that work is merged and unrelated to dispatch).

## 4. API Contract

### `POST /api/dispatches`

**Auth:** `Authorization: Bearer <user JWT>` (existing webapp JWT scheme — single-user app, so one valid token).

**Request — blast mode** (one body, many recipients):
```json
{
  "mode": "blast",
  "body": "Reminder: appointment tomorrow at 9am",
  "recipients": ["+15551234567", "+15557654321", "+15555550111"]
}
```

**Request — per-recipient mode** (custom body per recipient):
```json
{
  "mode": "per-recipient",
  "messages": [
    {"to": "+15551234567", "body": "Hi Alice, your appt is at 3"},
    {"to": "+15557654321", "body": "Hi Bob, yours is at 4"}
  ]
}
```

**Validation (return `400` on failure):**
- `mode` must be `"blast"` or `"per-recipient"`.
- `body` (blast): non-empty string.
- `recipients` (blast): non-empty array of E.164-looking strings (`/^\+\d{6,15}$/`).
- `messages` (per-recipient): non-empty array; each entry must have non-empty `to` (E.164) and non-empty `body`.
- Mixing fields across modes (e.g. sending `recipients` in per-recipient mode) → `400`.

**Response — success (`202 Accepted`):**
```json
{
  "dispatchId": "5f6c2b1a-…",
  "totalRecipients": 47,
  "chunks": 1
}
```

`dispatchId` is a UUID minted by the webapp. `chunks` is how many FCM pushes were fired. The webapp returns 202 the moment FCM has accepted all chunks — it has not yet been confirmed that any SMS went out, only that the relay has been instructed.

**Response — failure modes:**
- `400` — validation error (per above).
- `401` — missing / bad JWT.
- `502` — FCM rejected the push (e.g. `messaging/registration-token-not-registered` because the phone token is stale; the webapp should log the FCM error code in its response body so the user can update `PHONE_FCM_TOKEN`).
- `500` — any other unexpected error.

### FCM payload (webapp → phone), per chunk

```json
{
  "dispatchId": "5f6c2b1a-…",
  "chunkIndex": 0,
  "chunkTotal": 3,
  "recipients": [
    {"index": 0, "to": "+15551234567", "body": "Hi Alice, your appt is at 3"},
    {"index": 1, "to": "+15557654321", "body": "Hi Bob, yours is at 4"}
  ]
}
```

- **`index`** on each recipient is a *global, zero-based, dispatch-wide* position. The webapp assigns it across the entire dispatch *before* chunking. It is the dedupe key on the phone (`(dispatchId, index)` uniquely identifies a send).
- **No `to`/`body` top-level keys** — that's the existing single-send contract. Presence of `dispatchId` is the discriminator on the phone.
- All values are JSON. `firebase-admin`'s `data` field requires string values; the webapp must `JSON.stringify` the payload and the phone must `JSON.parse` the matching key. To keep it simple, *all* dispatch info goes under a single key:
  ```js
  data: { dispatch: JSON.stringify(dispatchChunk) }
  ```
  The phone reads `intent.data["dispatch"]`, JSON-parses it, and proceeds.
- Sent with `android: { priority: "high" }` so the phone wakes from Doze.
- Chunk size: ≤ 50 recipients per chunk, and ≤ 3500 bytes serialized (FCM's hard cap is 4096 bytes; we leave headroom for the wrapper). The webapp's chunker takes the lower of the two limits.

## 5. Web App Implementation

### Files to add

| File | Purpose |
|---|---|
| `routes/dispatches.js` | `POST /api/dispatches` handler. Validates request, normalizes to a flat `recipients` array, chunks, fires N FCM pushes via `services/fcm.js`, returns `202`. |
| `services/fcm.js` | Wraps `firebase-admin`. Initializes once at startup using `applicationDefault()` credentials. Exposes `sendDispatchChunk({ dispatchId, chunkIndex, chunkTotal, recipients })` that returns a promise resolving to the FCM message ID or rejecting with the FCM error. |
| `client/src/pages/DispatchPage.jsx` | React route `/dispatch`. Mode toggle (radio: Blast / Per-recipient). Conditional UI: blast shows single body textarea + recipients textarea (one number per line); per-recipient shows a single textarea where each line is `<to>,<body>` (or two parallel textareas — implementor's call, keep it simple). Submit button. On success: toast "Dispatch queued — N recipients, M chunks". On failure: toast with the error. |
| `client/src/api/dispatches.js` | Tiny client wrapper around `POST /api/dispatches` that attaches the user's JWT. |

### Files to modify

| File | Change |
|---|---|
| `package.json` | Add dependency: `"firebase-admin": "^13.x"` (already added by smoke test; verify and keep). |
| `client/src/App.jsx` (or wherever routes are declared) | Register the `/dispatch` route. |
| `.env` (or `.env.example` if you publish it) | Document two new env vars: `GOOGLE_APPLICATION_CREDENTIALS=/abs/path/to/firebase-service-account.json` and `PHONE_FCM_TOKEN=<long-string-from-android-app>`. |
| `.gitignore` | Ensure no Firebase service account JSON path can be accidentally committed (the user keeps the JSON outside the repo per the smoke-test doc — re-check). |

### Validation helpers

- E.164 regex `/^\+\d{6,15}$/`. Reject anything that doesn't match before the FCM call — saves a wasted push.
- Strip whitespace from each recipient line before validating (frontend may paste numbers with trailing newlines).
- Deduplicate within a single dispatch — if `+15551234567` appears twice, send once. Log a warning in the response (`"duplicates": ["+15551234567"]` is fine if you want to surface it; otherwise silent-dedup is acceptable).

### Normalization + indexing

After validation:
1. Normalize blast → flat array: `recipients.map((to) => ({ to, body }))`.
2. Normalize per-recipient → flat array: `messages.map(({to, body}) => ({to, body}))`.
3. Assign a global zero-based `index` to each entry: `flat.map((r, i) => ({ index: i, ...r }))`.

The `index` is what makes `(dispatchId, index)` a unique key for the phone's dedupe. Do this once, before chunking.

### Chunking algorithm

```
function chunkRecipients(recipientsWithIndex) {
  const chunks = []
  let current = []
  let currentBytes = 200 // budget for envelope keys
  for (const r of recipientsWithIndex) {
    const rBytes = JSON.stringify(r).length
    if (current.length >= 50 || currentBytes + rBytes > 3500) {
      chunks.push(current)
      current = []
      currentBytes = 200
    }
    current.push(r)
    currentBytes += rBytes
  }
  if (current.length > 0) chunks.push(current)
  return chunks
}
```

Fire chunks in order with `Promise.all` (FCM ordering is not strict anyway — the phone's WorkManager `APPEND` policy handles sequencing).

## 6. Android Implementation

### Files to add

| File | Purpose |
|---|---|
| `app/src/main/java/com/example/signalwire/DispatchPayload.kt` | `@Serializable` data classes for the dispatch JSON. Two types: `DispatchPayload(dispatchId, chunkIndex, chunkTotal, recipients)` and `DispatchRecipient(index, to, body)`. Uses `kotlinx.serialization` (already in the project). |
| `app/src/main/java/com/example/signalwire/DispatchWorker.kt` | `CoroutineWorker` that takes a dispatch JSON string as an input data key, parses it, iterates recipients, calls `SmsSender.send(to, body, dispatchId, recipient.index)` for each, then `delay(1000)`. Writes status via the existing `EventLogStore` (each send already logs; `dispatchId` and `dispatchIndex` are threaded through via a new `SmsSender.send` overload — see modifications below). |

### Files to modify

| File | Change |
|---|---|
| `app/src/main/java/com/example/signalwire/FcmService.kt` | Branch on `remoteMessage.data["dispatch"]`. If present, enqueue a `OneTimeWorkRequest` for `DispatchWorker` with input data `{ dispatch: <raw json string> }` and `WorkManager.enqueueUniqueWork(dispatchId, ExistingWorkPolicy.APPEND, request)`. If absent, fall through to the existing `{to, body}` path. |
| `app/src/main/java/com/example/signalwire/EventLog.kt` | Add two optional fields to `SmsEvent` with safe defaults: `val dispatchId: String? = null` and `val dispatchIndex: Int? = null`. Existing data round-trips unchanged (the `Json { ignoreUnknownKeys = true; encodeDefaults = true }` config already handles both directions). |
| `app/src/main/java/com/example/signalwire/SmsSender.kt` | Add an overload (or default-arg parameters) so callers can pass `dispatchId` and `dispatchIndex`, which get stored on the resulting `SmsEvent`. Existing single-send callsite (the test FAB) continues to call the no-arg version. |
| `app/src/main/java/com/example/signalwire/MainActivity.kt` | Optional UI sugar: when a `WorkManager` chain named `<dispatchId>` is in-flight (`getWorkInfosForUniqueWorkLiveData(...)`), show a small banner "Dispatch in progress — X of Y sent" above the tab row. If implementation balloons, skip — the log alone is acceptable. |
| `app/build.gradle.kts` | Add `implementation("androidx.work:work-runtime-ktx:2.10.0")` (or current stable). |
| `gradle/libs.versions.toml` | Add a version alias for `androidx.work`. |
| `app/src/main/AndroidManifest.xml` | No changes — WorkManager registers its own components, no new permissions needed. |

### Dedupe / idempotency

WorkManager will re-run a work item from scratch on process death. Before sending each recipient, the worker checks `EventLogStore.events.first()` for an existing entry with the same `(dispatchId, dispatchIndex)` and `status in {SENT, PENDING}`; if present, skip. (`PENDING` covers the case where the previous run sent the SMS but was killed before the `sentIntent` broadcast updated the row — re-sending would deliver the message twice.) This makes the worker safe to retry.

## 7. Error Handling

| Scenario | Behavior |
|---|---|
| Webapp validation rejects request | `400` with field-level error message. Webapp does not push to FCM. |
| FCM rejects push (`registration-token-not-registered`) | `502` to the caller with body `{"error": "fcm_token_invalid"}`. User updates `PHONE_FCM_TOKEN` from the phone's UI and re-fires the dispatch. |
| Phone offline when push arrives | FCM queues the push (high priority extends TTL). When the phone reconnects, the push delivers and the worker runs. No webapp action needed. |
| `SEND_SMS` permission revoked mid-dispatch | Each affected recipient logs `PERMISSION_DENIED`. Worker continues with the remaining recipients (does not bail). |
| Per-send carrier failure | `SmsResultReceiver` updates the `SmsEvent` to `FAILED` with the carrier reason. Worker continues. |
| `SmsManager` throws on malformed number | Recipient logs `MALFORMED`. Worker continues. |
| Process killed mid-dispatch | WorkManager re-runs the work item. Dedupe (above) skips already-sent recipients. |
| Two dispatches in flight at once | `enqueueUniqueWork(dispatchId, APPEND, ...)` — different dispatch IDs run as separate work chains. Chunks within a dispatch ID are sequential. |

## 8. Verification Ladder

| Level | What you're testing | How |
|---|---|---|
| **0. Smoke test passes** | The single-send FCM path | `docs/webapp-fcm-smoke-test.md` — must be green before starting. |
| **1. Endpoint validation** | Webapp request validation | `curl -X POST /api/dispatches` with malformed bodies; expect `400` for each invalid case. |
| **2. Single-recipient blast** | End-to-end happy path | `POST /api/dispatches` with `{mode: "blast", body: "test", recipients: ["<your-number>"]}`. Phone log gets one row with `dispatchId` set; SMS arrives. |
| **3. Multi-recipient blast (single chunk)** | Pacing + fan-out | `POST /api/dispatches` with `{mode: "blast", body: "test N", recipients: [<3 numbers>]}`. All 3 SMSes arrive, ~1s apart; phone log shows 3 rows with the same `dispatchId` and `dispatchIndex` 0/1/2. |
| **4. Per-recipient mode** | Different body per row | `POST /api/dispatches` with `{mode: "per-recipient", messages: [{to: ..., body: "Hi A"}, {to: ..., body: "Hi B"}]}`. Each recipient gets their own body. |
| **5. Multi-chunk dispatch** | Chunking + WorkManager APPEND | `POST /api/dispatches` with 60 recipients. Webapp returns `chunks: 2`. Phone processes all 60 in order, ~1s apart, all with the same `dispatchId`. |
| **6. Idempotency** | Worker retry behavior | While a 10-recipient dispatch is running, force-stop the app. Reopen. Remaining recipients send; previously-sent ones do not duplicate. |

If a level fails, the next level isn't attempted until the prior is green.

## 9. Future seams (not built now)

These are *deliberately* deferred. Mentioned only so the design doesn't paint into a corner.

- **Status callback** — if the webapp ever needs to know what got sent, the phone has the `dispatchId` already on every `SmsEvent`. Add a `POST /api/dispatches/:id/status` later + a `DispatchStatusReporter` on the phone, without changing this dispatch contract.
- **Recipient list management UI** — orthogonal to the endpoint. The endpoint already takes a list; the caller is free to evolve into a CRUD-y group manager without touching this spec.
- **Throttling configurability** — currently hard-coded to 1s pace on the phone. If carrier limits become a problem, surface as a settings row in the Android app's status card, persisted via `WebappConfig` (a new DataStore) — does not affect the API.
