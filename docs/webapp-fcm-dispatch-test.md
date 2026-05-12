# Dispatch Trigger Script: webapp → Android batch SMS

**Goal:** Fire a dispatch FCM payload at the Android relay so it fans out a batch of SMSes via `DispatchWorker`. Use this to manually run the verification ladder in `docs/superpowers/plans/2026-05-11-phone-sms-dispatch.md` (Task 7, Levels 1-4) without needing the full webapp `POST /api/dispatches` endpoint built yet.

**Prerequisite:** the smoke test in `docs/webapp-fcm-smoke-test.md` passes (proves Firebase Admin SDK, the phone's FCM token, and project alignment with `ezviteme` are all working).

## What this script does

1. Reads dispatch input from an env var (either blast or per-recipient mode).
2. Normalizes both modes into a flat array of `{to, body}` pairs.
3. Assigns a global zero-based `index` to each recipient (dispatch-wide).
4. Chunks the array into ≤ 50 recipients per FCM push, ≤ 3500 bytes serialized.
5. Sends N FCM data pushes, all sharing the same `dispatchId`.
6. The Android `FcmService` routes each push to `DispatchWorker` via `WorkManager.enqueueUniqueWork(dispatchId, APPEND, ...)`. The worker iterates with 1-second pacing and logs each send.

## Setup (one-time, alongside the smoke test)

Same prereqs as the smoke test:

- Firebase service account JSON (from the `ezviteme` project) saved outside the repo. `GOOGLE_APPLICATION_CREDENTIALS` points at it.
- Phone's current FCM token (copy from the app's home screen status card).
- `npm install firebase-admin` is already done (from the smoke test). If not: `npm install --save firebase-admin`.

## File: `dispatch-test-fcm.js` (in your webapp repo root, or anywhere with `firebase-admin` available)

```js
// dispatch-test-fcm.js
// Usage:
//   GOOGLE_APPLICATION_CREDENTIALS=/abs/path/to/service-account.json \
//   PHONE_FCM_TOKEN='...' \
//   DISPATCH_INPUT_JSON='<see shapes below>' \
//   node dispatch-test-fcm.js
//
// DISPATCH_INPUT_JSON shapes:
//
//   Blast (same body, many recipients):
//     {"mode":"blast","body":"Reminder: 9am","recipients":["+15551111111","+15552222222"]}
//
//   Per-recipient (distinct body per row):
//     {"mode":"per-recipient","messages":[
//       {"to":"+15551111111","body":"Hi Alice, 3pm"},
//       {"to":"+15552222222","body":"Hi Bob, 4pm"}
//     ]}

const admin = require('firebase-admin');
const crypto = require('crypto');

const {
  GOOGLE_APPLICATION_CREDENTIALS,
  PHONE_FCM_TOKEN,
  DISPATCH_INPUT_JSON,
} = process.env;

for (const [name, value] of Object.entries({
  GOOGLE_APPLICATION_CREDENTIALS,
  PHONE_FCM_TOKEN,
  DISPATCH_INPUT_JSON,
})) {
  if (!value) {
    console.error(`Missing required env var: ${name}`);
    process.exit(1);
  }
}

let input;
try {
  input = JSON.parse(DISPATCH_INPUT_JSON);
} catch (e) {
  console.error('DISPATCH_INPUT_JSON is not valid JSON:', e.message);
  process.exit(1);
}

// ---- Normalize blast | per-recipient into flat [{to, body}, ...]
function normalize(input) {
  if (input.mode === 'blast') {
    if (!input.body || !Array.isArray(input.recipients) || input.recipients.length === 0) {
      throw new Error('blast mode requires non-empty body and recipients[]');
    }
    return input.recipients.map((to) => ({ to: String(to).trim(), body: input.body }));
  }
  if (input.mode === 'per-recipient') {
    if (!Array.isArray(input.messages) || input.messages.length === 0) {
      throw new Error('per-recipient mode requires non-empty messages[]');
    }
    return input.messages.map((m) => {
      if (!m.to || !m.body) throw new Error('each message needs to + body');
      return { to: String(m.to).trim(), body: String(m.body) };
    });
  }
  throw new Error(`unknown mode: ${input.mode}`);
}

// ---- Assign global indexes (dispatch-wide, zero-based)
function withIndexes(pairs) {
  return pairs.map((p, i) => ({ index: i, to: p.to, body: p.body }));
}

// ---- Chunk by count + serialized-byte budget (matches spec §4 contract)
function chunkRecipients(recipients) {
  const chunks = [];
  let current = [];
  let currentBytes = 200; // envelope overhead budget
  for (const r of recipients) {
    const rBytes = JSON.stringify(r).length;
    if (current.length >= 50 || currentBytes + rBytes > 3500) {
      chunks.push(current);
      current = [];
      currentBytes = 200;
    }
    current.push(r);
    currentBytes += rBytes;
  }
  if (current.length > 0) chunks.push(current);
  return chunks;
}

// ---- E.164 sanity check (matches what the spec wants the webapp endpoint to enforce)
function validateE164(recipients) {
  const e164 = /^\+\d{6,15}$/;
  const bad = recipients.filter((r) => !e164.test(r.to));
  if (bad.length > 0) {
    throw new Error(
      `Recipients failed E.164 check: ${bad.map((r) => r.to).join(', ')}`,
    );
  }
}

admin.initializeApp({ credential: admin.credential.applicationDefault() });

(async () => {
  try {
    const flat = withIndexes(normalize(input));
    validateE164(flat);

    const dispatchId = crypto.randomUUID();
    const chunks = chunkRecipients(flat);

    console.log(`Dispatching ${flat.length} recipient(s) in ${chunks.length} chunk(s).`);
    console.log(`  dispatchId = ${dispatchId}`);

    for (let i = 0; i < chunks.length; i++) {
      const payload = {
        dispatchId,
        chunkIndex: i,
        chunkTotal: chunks.length,
        recipients: chunks[i],
      };
      const messageId = await admin.messaging().send({
        token: PHONE_FCM_TOKEN,
        data: { dispatch: JSON.stringify(payload) },
        android: { priority: 'high' },
      });
      console.log(`  chunk ${i + 1}/${chunks.length} (${chunks[i].length} recipients) — messageId=${messageId}`);
    }

    console.log('All chunks accepted by FCM. Watch the phone:');
    console.log(`  - "Sent" tab should show ${flat.length} new row(s), paced ~1s apart.`);
    console.log(`  - Each row should be tagged with dispatchId=${dispatchId} (visible in event log JSON, not in UI yet).`);
  } catch (err) {
    console.error('Dispatch failed:', err);
    process.exit(2);
  }
})();
```

## Running each verification level

The plan's Task 7 defines four levels. Here's the env-var input for each.

### Level 1 — single-recipient dispatch

```bash
GOOGLE_APPLICATION_CREDENTIALS=/path/to/service-account.json \
PHONE_FCM_TOKEN='<token-from-app>' \
DISPATCH_INPUT_JSON='{"mode":"blast","body":"Dispatch level 1","recipients":["+15551234567"]}' \
node dispatch-test-fcm.js
```

**Expected:** 1 chunk, 1 SMS arrives, 1 row in the **Sent** tab.

### Level 2 — three-recipient blast (single chunk, pacing visible)

```bash
DISPATCH_INPUT_JSON='{"mode":"blast","body":"Dispatch level 2","recipients":["+1555...","+1555...","+1555..."]}' \
node dispatch-test-fcm.js
```

(Use your own number three times if you only have one device to verify against — your phone will receive three SMSes.)

**Expected:** 1 chunk, 3 SMSes arriving ~1 second apart, 3 rows in the **Sent** tab with timestamps roughly 1s apart.

### Level 3 — per-recipient mode (custom body per row)

```bash
DISPATCH_INPUT_JSON='{"mode":"per-recipient","messages":[{"to":"+1555...","body":"Hi A"},{"to":"+1555...","body":"Hi B"}]}' \
node dispatch-test-fcm.js
```

**Expected:** 1 chunk, 2 SMSes with distinct bodies, 2 rows in the **Sent** tab.

### Level 4 — multi-chunk dispatch (60 recipients → 2 chunks)

The dispatch JSON would be ~3.5 KB on a single line. Easier to read from a file:

```bash
node -e '
  const N = 60;
  const to = "+15551234567"; // your own number
  const messages = Array.from({length: N}, (_, i) => ({to, body: `L4 #${i + 1}/${N}`}));
  process.stdout.write(JSON.stringify({mode:"per-recipient", messages}));
' > /tmp/dispatch-level-4.json

GOOGLE_APPLICATION_CREDENTIALS=/path/to/service-account.json \
PHONE_FCM_TOKEN='<token>' \
DISPATCH_INPUT_JSON="$(cat /tmp/dispatch-level-4.json)" \
node dispatch-test-fcm.js
```

Per-recipient mode with numbered bodies makes it trivial to identify gaps if the carrier throttles — missing message numbers tell you exactly which ones were dropped.

**Expected:** 2 chunks accepted, 60 SMSes over ~60 seconds, 60 rows in the **Sent** tab, all sharing one `dispatchId`. WorkManager `APPEND` policy guarantees the second chunk processes after the first finishes — total wall-clock time is ~60s regardless of FCM delivery order between chunks.

### Bonus — Level 5 idempotency under process kill (manual, not via this script)

1. Start a 10-recipient Level-2-style dispatch.
2. Within the first 2 seconds, `adb shell am force-stop com.example.signalwire`.
3. Wait 30s, then reopen the app.
4. **Expected:** WorkManager re-runs the worker; the dedupe set skips recipients with `status in {SENT, PENDING}` for that `dispatchId`; remaining recipients send. Total: 10 rows, no duplicates.

## Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| `Missing required env var` | Forgot one of the three env vars | Re-run with all three set on the same command line. |
| `DISPATCH_INPUT_JSON is not valid JSON` | Shell quoting ate a character | Wrap the JSON in single quotes (as shown); avoid embedded single quotes inside the JSON. |
| `Recipients failed E.164 check` | Number missing `+1` or has dashes/spaces | Reformat to `+15551234567` (`+`, country code, digits, no separators). |
| Script prints `chunk N/N — messageId=...` for all chunks but no SMSes arrive | Phone is force-stopped or offline | Open the app on the phone; confirm signal; re-run. |
| All chunks fire near-simultaneously and SMSes arrive in a rush, NOT paced ~1s apart | `DispatchWorker.delay(1000)` not running | Worker may have crashed before pacing — check Android logcat: `adb logcat \| grep -i dispatchworker`. |
| Some rows appear, then stop, then continue | Carrier rate-limit on the device | Real-world behavior. The worker continues; carrier may delay subsequent sends. |
| `messaging/registration-token-not-registered` | Phone's FCM token rotated | Re-copy the token from the app and re-run. |
| `messaging/invalid-argument` with mention of `data` payload size | Chunk serialized > 4096 bytes | The chunker is bounded at 3500 to leave envelope headroom — if you hit this, the bodies are unusually long. Reduce per-message body length or open an issue on the chunking budget. |

## What this script does NOT do

- Persist dispatches to a database (spec deferred this to the user's "other application").
- Surface per-recipient status back from the phone (spec deferred this; the phone is the source of truth via its local event log).
- Send via the real webapp endpoint (`POST /api/dispatches`) — that's the webapp Claude's job. This script is the diagnostic/verification tool.
