# FCM Payload Contract

Firebase project: **`ezviteme`**. All pushes are data-only (no `notification` field), high-priority.

```js
await admin.messaging().send({
  token: PHONE_FCM_TOKEN,
  data: { /* see modes below */ },
  android: { priority: 'high' },
});
```

---

## Mode 1 — Single send

Pass `to` and `body` as top-level data keys.

```json
{
  "to": "+15551234567",
  "body": "Hello"
}
```

The phone sends the SMS immediately inline. No WorkManager, no pacing, no deduplication.

---

## Mode 2 — Dispatch (batch)

Pass a single `dispatch` key whose value is a JSON-serialized object.

```json
{
  "dispatch": "{\"dispatchId\":\"<uuid>\",\"chunkIndex\":0,\"chunkTotal\":1,\"recipients\":[{\"index\":0,\"to\":\"+15551234567\",\"body\":\"Hi Alice\"},{\"index\":1,\"to\":\"+15552222222\",\"body\":\"Hi Bob\"}]}"
}
```

Expanded, the `dispatch` value has this shape:

```json
{
  "dispatchId": "<uuid>",
  "chunkIndex": 0,
  "chunkTotal": 2,
  "recipients": [
    { "index": 0, "to": "+15551234567", "body": "Hi Alice" },
    { "index": 1, "to": "+15552222222", "body": "Hi Bob" }
  ]
}
```

### Field rules

| Field | Type | Notes |
|---|---|---|
| `dispatchId` | string (UUID) | Same value on every chunk for one logical dispatch |
| `chunkIndex` | int | Zero-based; informational only |
| `chunkTotal` | int | Total chunks for this dispatch; informational only |
| `recipients[].index` | int | **Global** zero-based across the entire dispatch, not per-chunk |
| `recipients[].to` | string | E.164 format: `+` + country code + digits, no spaces/dashes |
| `recipients[].body` | string | SMS body text |

### Chunking constraints

- ≤ 50 recipients per FCM push
- ≤ 3500 bytes serialized per chunk (FCM hard limit is 4096; budget ~600 bytes for envelope overhead)
- All chunks for one dispatch share the same `dispatchId`
- Send chunks sequentially; WorkManager `APPEND` policy on `dispatchId` serializes execution on the phone automatically

### Pacing

The phone delays **2 seconds** between each SMS. A 60-recipient dispatch takes ~120 seconds.

### Deduplication

On startup the worker checks the event log for any `dispatchIndex` values already `SENT` or `PENDING` for the given `dispatchId` and skips them. Re-sending a chunk after a crash is safe.

---

## Phone numbers

All `to` values must be E.164: `+` followed by 6–15 digits. No dashes, spaces, or parentheses.

Valid: `+15551234567`  
Invalid: `555-123-4567`, `(555) 123-4567`, `15551234567`
