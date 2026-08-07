package com.example.signalwire

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InboundForwardTest {

    @Test
    fun `messageId is stable for the same message`() {
        val a = inboundMessageId("+15125550142", 1_700_000_000_000L, "hello")
        val b = inboundMessageId("+15125550142", 1_700_000_000_000L, "hello")

        assertEquals(a, b)
    }

    @Test
    fun `messageId differs when sender, time or body differ`() {
        val base = inboundMessageId("+15125550142", 1_700_000_000_000L, "hello")

        assertNotEquals(base, inboundMessageId("+15125550143", 1_700_000_000_000L, "hello"))
        assertNotEquals(base, inboundMessageId("+15125550142", 1_700_000_000_001L, "hello"))
        assertNotEquals(base, inboundMessageId("+15125550142", 1_700_000_000_000L, "hello!"))
    }

    @Test
    fun `messageId leaks no message content`() {
        val id = inboundMessageId("+15125550142", 1_700_000_000_000L, "pickup at 5pm")

        assertEquals(64, id.length)
        assertTrue(id.all { it in "0123456789abcdef" })
    }

    @Test
    fun `receivedAt is ISO-8601 UTC with milliseconds`() {
        assertEquals("2023-11-14T22:13:20.000Z", isoUtc(1_700_000_000_000L))
    }

    @Test
    fun `forwards are dropped only once older than 24h`() {
        val received = 1_700_000_000_000L

        assertTrue(isTooOldToForward(received, received + MAX_FORWARD_AGE_MS + 1))
        assertTrue(!isTooOldToForward(received, received + MAX_FORWARD_AGE_MS))
        assertTrue(!isTooOldToForward(received, received + 60_000L))
    }

    @Test
    fun `payload serializes to the agreed contract`() {
        val payload = InboundSmsPayload(
            from = "+15125550142",
            body = "full message text",
            receivedAt = "2026-08-07T20:55:12.345Z",
            messageId = "device-local-unique-id",
        )

        assertEquals(
            """{"from":"+15125550142","body":"full message text",""" +
                """"receivedAt":"2026-08-07T20:55:12.345Z","messageId":"device-local-unique-id"}""",
            json.encodeToString(payload),
        )
    }
}
