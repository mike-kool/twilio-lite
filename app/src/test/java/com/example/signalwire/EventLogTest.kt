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

    @Test
    fun `old JSON without direction field deserializes with OUTBOUND default`() {
        val oldJson = """{"id":"x","timestamp":1,"to":"+15551111111","body":"hi","status":"SENT"}"""
        val decoded = json.decodeFromString<SmsEvent>(oldJson)
        assertEquals(SmsDirection.OUTBOUND, decoded.direction)
        assertEquals("x", decoded.id)
        assertEquals("hi", decoded.body)
    }

    @Test
    fun `INBOUND event round-trips through JSON`() {
        val event = SmsEvent(
            id = "inbound-1",
            timestamp = 1_700_000_000_000L,
            to = "+15559999999",
            body = "reply text",
            status = SmsStatus.RECEIVED,
            error = null,
            direction = SmsDirection.INBOUND,
        )
        val encoded = json.encodeToString(event)
        val decoded = json.decodeFromString<SmsEvent>(encoded)
        assertEquals(event, decoded)
    }

    @Test
    fun `RECEIVED status round-trips in a list`() {
        val list = listOf(
            SmsEvent("1", 1L, "+15551111111", "a", SmsStatus.SENT),
            SmsEvent("2", 2L, "+15552222222", "b", SmsStatus.RECEIVED, direction = SmsDirection.INBOUND),
        )
        val encoded = json.encodeToString(list)
        val decoded = json.decodeFromString<List<SmsEvent>>(encoded)
        assertEquals(list, decoded)
    }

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
}
