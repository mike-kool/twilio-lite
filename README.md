# twilioLite (SignalWire)

An Android app that turns a physical phone with a SIM card into a cheap SMS
relay for your own backend — an alternative to paying Twilio per message. The
phone receives dispatch instructions over Firebase Cloud Messaging and sends
real SMS through the carrier; SMS the phone receives is forwarded back to the
backend over HTTPS.

Package: `com.example.signalwire` · Gradle project name: `SignalWire`

## How it works

```
Backend                         Phone (this app)                    Carrier
   |                                   |                               |
   |--- FCM data push (single/batch)-->|                               |
   |                                   |--- SmsManager.sendMultipart-->|
   |                                   |                               |
   |                                   |<---- SMS_RECEIVED broadcast --|
   |<--- POST /webhooks/sms/inbound ---|                               |
```

**Outbound** — The backend sends a data-only FCM message. `FcmService` handles
two shapes:
- **Single send** — top-level `to` / `body` keys, sent immediately.
- **Dispatch (batch)** — a `dispatch` key with a JSON-encoded batch of up to 50
  recipients. `DispatchWorker` (WorkManager, `APPEND` policy per `dispatchId`)
  sends them 2 seconds apart and skips any recipient index already `SENT` or
  `PENDING`, so a retried/re-delivered chunk is safe. See
  [`docs/fcm-payload-contract.md`](docs/fcm-payload-contract.md) for the full
  payload contract, chunking rules, and pacing math.

**Inbound** — `InboundSmsReceiver` catches `SMS_RECEIVED`, reassembles
multipart messages, and enqueues an `InboundForwardWorker` per sender/message
(network-constrained, exponential backoff, gives up after 24h). Each forward
POSTs to the backend's inbound webhook with a deterministic `messageId`
(`sha256(from|smsCentreTimestampMillis|body)`) so retries and redelivered
broadcasts dedupe on the server. See
[`docs/webapp-inbound-sms-endpoint.md`](docs/webapp-inbound-sms-endpoint.md)
for the server-side contract this client expects.

**On-device UI** (`MainActivity`) shows a live Sent/Received log (7-day
retention, 1000-event cap, lifetime sent/failed totals that survive pruning),
the current FCM token (for registering the phone with the backend), and
permission status for `SEND_SMS` / `RECEIVE_SMS`.

## Source layout

```
app/src/main/java/com/example/signalwire/
  FcmService.kt            FCM message entry point (single send vs dispatch)
  DispatchWorker.kt         Paced batch sender with per-recipient dedup
  DispatchPayload.kt        Dispatch/recipient data classes
  InboundSmsReceiver.kt     SMS_RECEIVED broadcast receiver, reassembly
  InboundForward.kt         messageId hashing, forward payload, enqueue helper
  InboundForwardWorker.kt   POSTs one inbound SMS to the backend webhook
  SmsSender.kt              SmsManager wrapper + delivery-result receiver
  EventLog.kt               DataStore-backed event log, retention, totals
  TokenStore.kt             DataStore-backed FCM token storage
  SmsApp.kt                 Application class wiring the above together
  MainActivity.kt           Compose UI (Sent/Received tabs, token, test-send)
```

## Configuration

Build-time config is compiled into `BuildConfig` from `local.properties`
(gitignored — never commit secrets) via `app/build.gradle.kts`:

```properties
# local.properties
relay.secret=<shared secret the backend expects in X-Relay-Secret>
# relay.inboundUrl=http://127.0.0.1:3001/api/webhooks/sms/inbound  # dev only, see below
```

- `relay.secret` — sent as `X-Relay-Secret` on every inbound forward. Left
  blank, inbound forwarding is disabled (`InboundForwardWorker` refuses to
  post without one).
- `relay.inboundUrl` — defaults to the production endpoint hardcoded in
  `app/build.gradle.kts`. Only override for local/staging testing, and use
  `127.0.0.1` (not `localhost`) reached via `adb reverse tcp:3001 tcp:3001` —
  leaving this uncommented on a build installed on the real relay phone will
  silently blackhole every forward.

There is deliberately no in-app/runtime override of the endpoint — it's
compiled in at build time so the relay can't be misconfigured from the
device.

You'll also need your own Firebase project's `google-services.json` in `app/`.

## Required permissions

`SEND_SMS`, `RECEIVE_SMS`, `INTERNET`. The app is **not** the default SMS
handler, which means Android caps outbound messages per rolling 30-minute
window (`SmsManager.RESULT_ERROR_LIMIT_EXCEEDED` when exceeded) — see the
pacing notes in `docs/fcm-payload-contract.md` and the canary/rate-limit
discussion in `docs/webapp-inbound-sms-endpoint.md`.

## Building

```
./gradlew assembleDebug
```

Requires `local.properties` to contain `relay.secret` for inbound forwarding
to work (an empty secret still builds, it just disables forwarding).

## Docs

- [`docs/fcm-payload-contract.md`](docs/fcm-payload-contract.md) — FCM push payload shapes (single send / dispatch), chunking and pacing rules.
- [`docs/webapp-inbound-sms-endpoint.md`](docs/webapp-inbound-sms-endpoint.md) — backend contract for the inbound webhook this app posts to.
- [`docs/webapp-fcm-dispatch-test.md`](docs/webapp-fcm-dispatch-test.md), [`docs/webapp-fcm-smoke-test.md`](docs/webapp-fcm-smoke-test.md) — manual test procedures.
- [`docs/superpowers/`](docs/superpowers/) — design specs and implementation plans this app was built from.
