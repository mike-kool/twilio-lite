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
