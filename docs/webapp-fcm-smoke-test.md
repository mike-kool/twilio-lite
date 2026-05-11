# Smoke Test: webapp → Android SMS relay

**Goal:** From the Node.js webapp, send a Firebase Cloud Messaging (FCM) data-only push to the existing Android relay app and confirm an SMS actually goes out. No webapp UI yet — this is a one-off script run from the command line. Once green, we'll build the dispatch endpoint on top.

**Outcome you want:** running `node smoke-test-fcm.js` on the webapp server causes the phone to send a real SMS to a number you choose. The phone's in-app "Sent" tab shows the message with status `SENT`.

## Context Claude will need

- **Android app repo (already complete, you don't touch it):** Compose app that runs a `FirebaseMessagingService` (`com.example.signalwire.FcmService`). It listens for FCM data pushes shaped `{ "to": "+15551234567", "body": "..." }` and uses `SmsManager` to send the SMS. The app is installed on the phone and shows its current FCM token in the home screen's status card.
- **Webapp repo (where you're working):** Node.js + React + Mongo. You're adding *one* throwaway script. **Do not** add Express routes, React UI, Mongo writes, env-var conventions, or anything else yet — that's the next phase.

## Prerequisites the user must hand you

Confirm these before writing code. If any are missing, ask.

1. **Firebase project ID** (from the Firebase console — Project Settings → General → "Project ID"). The Android app is already registered against this project.
2. **Service account JSON file.** The user obtains it by:
   - Firebase Console → **Project Settings → Service Accounts → Generate new private key**.
   - Saves the downloaded JSON file *outside* the repo, e.g. `~/.config/signalwire-fcm/service-account.json`. **Never commit this file.**
   - Shares the absolute path with you.
3. **Phone's current FCM token.** The user opens the Android app, taps the copy icon on the "FCM token" row in the status card, and pastes the long string to you. (Tokens can rotate — if the smoke test fails with `UNREGISTERED` or `INVALID_ARGUMENT`, ask for a fresh token.)
4. **A destination phone number** in E.164 format (e.g. `+15551234567`). The user's *own* number is ideal — they can confirm the SMS arrives.
5. **A test message body.** Anything short, e.g. `"Smoke test from webapp"`.

## What to build

### File 1: `smoke-test-fcm.js` (project root)

Standalone Node script. Reads the four values above from environment variables so nothing sensitive ends up in the file.

```js
// smoke-test-fcm.js
// Usage:
//   GOOGLE_APPLICATION_CREDENTIALS=/abs/path/to/service-account.json \
//   PHONE_FCM_TOKEN='...' \
//   SMS_TO='+15551234567' \
//   SMS_BODY='Smoke test from webapp' \
//   node smoke-test-fcm.js

const admin = require('firebase-admin');

const {
  GOOGLE_APPLICATION_CREDENTIALS,
  PHONE_FCM_TOKEN,
  SMS_TO,
  SMS_BODY,
} = process.env;

for (const [name, value] of Object.entries({
  GOOGLE_APPLICATION_CREDENTIALS,
  PHONE_FCM_TOKEN,
  SMS_TO,
  SMS_BODY,
})) {
  if (!value) {
    console.error(`Missing required env var: ${name}`);
    process.exit(1);
  }
}

admin.initializeApp({
  credential: admin.credential.applicationDefault(),
});

(async () => {
  try {
    const messageId = await admin.messaging().send({
      token: PHONE_FCM_TOKEN,
      // Data-only push — no `notification` field. The phone runs FcmService silently.
      data: { to: SMS_TO, body: SMS_BODY },
      android: { priority: 'high' },   // wake the device even in Doze
    });
    console.log(`OK — FCM accepted. messageId=${messageId}`);
    console.log(`Now check the phone:`);
    console.log(`  1. The phone's "Sent" tab should show a new row to ${SMS_TO}.`);
    console.log(`  2. ${SMS_TO} should actually receive the SMS within a few seconds.`);
  } catch (err) {
    console.error('FCM send failed:', err);
    process.exit(2);
  }
})();
```

### Install the dep

```bash
npm install --save firebase-admin
```

Add `firebase-admin` to `package.json` dependencies. **Do not** add it as a `devDependency` — it will be reused for the real dispatch endpoint in the next phase.

### `.gitignore`

Make sure the service-account JSON path **cannot** be accidentally committed. If the user is storing it inside the repo (they shouldn't, but check), add the exact filename or directory to `.gitignore`. If they're storing it outside the repo (recommended), no change needed.

## How the user runs it

```bash
GOOGLE_APPLICATION_CREDENTIALS=/Users/<them>/.config/signalwire-fcm/service-account.json \
PHONE_FCM_TOKEN='<long-string-from-android-app>' \
SMS_TO='+15551234567' \
SMS_BODY='Smoke test from webapp' \
node smoke-test-fcm.js
```

**Expected stdout on success:**

```
OK — FCM accepted. messageId=projects/.../messages/...
Now check the phone:
  1. The phone's "Sent" tab should show a new row to +15551234567.
  2. +15551234567 should actually receive the SMS within a few seconds.
```

**Expected on the phone (within ~5 seconds):**

- A new row appears in the **Sent** tab with status icon ✓ (`SENT`).
- The destination number receives the SMS.

## Troubleshooting ladder

If something fails, walk down this list — each level isolates one cause.

| Symptom | Likely cause | Fix |
|---|---|---|
| Node script prints `Missing required env var: ...` | Env var not set in shell | Re-run with all four env vars on the same command line. |
| `FCM send failed: Error: Failed to determine project ID` | Service account JSON not readable, or `GOOGLE_APPLICATION_CREDENTIALS` points to wrong path | `cat $GOOGLE_APPLICATION_CREDENTIALS` should print the JSON contents. |
| `messaging/registration-token-not-registered` | Phone's FCM token rotated; the value you have is stale | Ask user to re-copy the token from the Android app's status card. |
| `messaging/invalid-argument` | `to` or `body` empty, or token malformed | Print the env vars right before `send()` and verify shapes. |
| Script prints `OK ... messageId=...` but no row on phone | Phone is force-stopped, offline, or the app was uninstalled | Open the app on the phone manually so it's not force-stopped; confirm it has data/wifi; re-run. |
| Row appears on phone with status `PERMISSION_DENIED` | Phone hasn't granted `SEND_SMS` runtime permission | On the phone: tap **Grant** on the "Send SMS permission" row in the status card; re-run. |
| Row appears with status `FAILED` and error `no_service` / `radio_off` | Phone has no cellular signal or radio is off | Check signal bars, disable airplane mode; re-run. |
| Row appears `SENT` but the recipient never gets the SMS | Carrier filtered it, or destination number is wrong | Verify number format (`+1` + 10 digits for US). Try sending to a different known-good number. |

## What this smoke test does NOT cover

These are explicitly out of scope here. They come in the next phase (dispatch endpoint).

- Multiple recipients per call.
- Per-recipient bodies / blast mode.
- Webapp API endpoint (`POST /api/dispatches`).
- React UI.
- Mongo persistence.
- Status callback from the phone.
- Auth on a webapp-exposed endpoint (this script doesn't expose anything — it's a one-way client of FCM).

## When this smoke test passes

The user will come back to me (Claude in the Android repo) to spec out the real dispatch endpoint. Don't proactively build that here.
