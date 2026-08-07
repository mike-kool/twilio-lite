# Task: receive forwarded inbound SMS from the Android relay

You are working on the OrangeSliceSport backend (Node/Fastify + Mongo). A physical
Android phone with a SIM acts as our SMS relay: the backend sends it FCM data
pushes and it sends the SMS. **The Android side of the reverse direction is now
built and verified** — the phone forwards every SMS it receives to an HTTP
endpoint on this backend. Your job is the server half.

Do not change the Android app. Its behaviour is fixed and described below; treat
it as a third-party client you cannot modify.

## Current state

`POST /api/webhooks/sms/inbound` already exists as a route with JSON schema
validation (a body missing `from` is correctly rejected with a 400). With a
valid body it currently returns:

```
HTTP/1.1 503 Service Unavailable
{"error":"Inbound SMS is not configured"}
```

because the shared-secret env var is unset. Setting it is part of this task.

## The contract

```
POST /api/webhooks/sms/inbound
Content-Type: application/json
X-Relay-Secret: <shared secret from env>

{
  "from":       "+15125550142",
  "body":       "full message text",
  "receivedAt": "2026-08-07T22:06:59.000Z",
  "messageId":  "fca0a7d14a58f2bc79ba697e415017d612cd023bf5d256fda52b6a25ffa5a6e1"
}
```

- `from` — the sender's address as the device reports it. Usually E.164, but do
  not assume it; short codes and alphanumeric sender IDs are possible.
- `body` — the complete message. Multipart/concatenated SMS is already
  reassembled on the device; you will never receive fragments.
- `receivedAt` — ISO-8601 UTC with milliseconds, from the **device clock**, and
  it is the time the SMS arrived, not the time it was forwarded. A queued
  forward delivered an hour late still carries the original arrival time. Do not
  treat it as a trusted clock — phones drift.
- `messageId` — 64 lowercase hex characters. See below.

Return **200** on success. The device treats any 2xx as success.

## Client behaviour you must design around

**`messageId` is `sha256("<from>|<smsCentreTimestampMillis>|<body>")`.** It is
deterministic: a retried upload or a redelivered broadcast produces byte-identical
ids. Dedupe on it. It contains no message content, so it is safe to log and index.

**The device retries any non-2xx and any network error**, with exponential backoff
starting at 30s, only while it has connectivity, and it gives up and drops the
message after 24 hours. Consequences:

- Your handler must be **idempotent**. The same `messageId` will arrive twice if
  your 200 is lost in transit after you commit.
- Return 2xx only once you have durably accepted the message. A 200 sent before
  the write lands means the message is gone forever — the device deletes it.
- A 500 costs you nothing; it will come back. Prefer failing loudly over
  swallowing.

**4xx is retried too, including auth failures.** This is worth a decision: as
built, a mismatched secret causes every inbound message to retry for 24 hours
before dropping. If you would rather a 401 be terminal, say so — it is a small
change on the Android side, but it requires rebuilding and reinstalling the APK
on the phone, so decide now rather than later.

**The app never filters or interprets messages.** Everything the phone receives
is forwarded, including spam, wrong numbers, and carrier notifications. All
matching logic is yours.

**The app does not report the phone's own number.** `READ_PHONE_NUMBERS` returns
null on most US carriers, so this was deliberately not implemented. Configure the
relay phone's number server-side as config.

## What to build

### 1. Secret verification

Read the shared secret from an env var (follow whatever convention this codebase
already uses for webhook secrets). Compare against `X-Relay-Secret` using a
**timing-safe** comparison. Reject mismatches; keep the 503 behaviour when the
env var is absent so a misconfigured deploy is obvious rather than silently
accepting everything.

### 2. Idempotent ingest

Persist each message keyed on `messageId`. A duplicate is a 200 with no side
effects, not an error. Decide and document a TTL — these accumulate forever
otherwise, and they contain real message content.

Never log message bodies. They are real messages from parents about children.
The Android side logs only the `messageId` hash and the HTTP status; match that.

### 3. Canary heartbeat

A scheduled job that proves the SMS path is actually working end to end:

- Generate a long random nonce, store it as outstanding with a timestamp.
- Send it by SMS to the relay phone's own number, through the normal outbound
  dispatch path — the point is to exercise the real machinery, not a shortcut.
- When an inbound message arrives whose body contains an outstanding nonce, mark
  that check healthy and **retire the nonce**.
- If a nonce goes unanswered past a threshold, alert the platform team.

Nonces must be single-use and must expire. A replayable nonce means a forged
request can hold the health check green while SMS is actually down, which is
worse than having no health check at all.

Pick the interval deliberately. Every heartbeat is a real SMS that costs money
and consumes the phone's rate-limit budget (see below).

### 4. Rate-limit awareness

Android caps an app that is not the default SMS handler at a limited number of
outgoing messages per rolling 30-minute window. We raised the ceiling on the
relay phone itself, but the constraint is real and shared: a large parent
dispatch plus a frequent canary are drawing on the same budget. Do not schedule
the heartbeat so aggressively that it eats into dispatch headroom.

For context, a real batch of parent messages recently failed silently for exactly
this reason — the phone reported `RESULT_ERROR_LIMIT_EXCEEDED` and the backend
had no idea, because FCM had accepted the push. That failure is the reason this
canary exists.

## Related, but out of scope

`POST /api/dispatches/status` returns 500 on every call because the route never
resolves an org, so `req.db` is undefined. Fix it if you like, but be aware of
something that was confirmed while building the Android side: **the relay app has
never called that endpoint.** There is no HTTP client in the app prior to the
inbound-forwarding work. So no outbound delivery-status callback has ever been
sent, and fixing the route will not populate delivery status — that client still
needs building. Do not assume the 500s are coming from the phone.

## How to verify

1. With the env var unset, a valid body still returns 503.
2. With it set, a wrong `X-Relay-Secret` is rejected and a correct one returns 200.
3. Post the same `messageId` twice; confirm one stored record and two 200s.
4. Trigger a canary run; confirm the nonce is stored as outstanding, the SMS goes
   out, and a matching inbound retires it.
5. Let a canary go unanswered; confirm the alert fires.
6. Confirm no message body appears in your logs.
