package com.example.signalwire

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Test

class EventLogTest {

    @Test
    fun `SmsEvent round-trips through JSON`() {
        val original = SmsEvent(
            id = "abc-123",
            timestamp = 1_700_000_000_000L,
            to = "+15551234567",
            body = "Hello",
            status = SmsStatus.SENT,
            error = null,
        )

        val encoded = json.encodeToString(original)
        val decoded = json.decodeFromString<SmsEvent>(encoded)

        assertEquals(original, decoded)
    }

    @Test
    fun `SmsEvent list round-trips through JSON, preserving error field`() {
        val list = listOf(
            SmsEvent("1", 1L, "+15551111111", "a", SmsStatus.SENT),
            SmsEvent("2", 2L, "+15552222222", "b", SmsStatus.FAILED, "no_service"),
        )

        val encoded = json.encodeToString(list)
        val decoded = json.decodeFromString<List<SmsEvent>>(encoded)

        assertEquals(list, decoded)
    }

    @Test
    fun `capLog drops oldest entries when over limit`() {
        val events = (1..205).map {
            SmsEvent("id-$it", it.toLong(), "+15550000000", "body $it", SmsStatus.SENT)
        }

        val capped = capLog(events, max = 200)

        assertEquals(200, capped.size)
        assertEquals("id-6", capped.first().id)   // oldest 5 dropped
        assertEquals("id-205", capped.last().id)
    }

    @Test
    fun `capLog returns input unchanged when under limit`() {
        val events = (1..100).map {
            SmsEvent("id-$it", it.toLong(), "+15550000000", "body $it", SmsStatus.SENT)
        }

        val capped = capLog(events, max = 200)

        assertEquals(events, capped)
    }
}
