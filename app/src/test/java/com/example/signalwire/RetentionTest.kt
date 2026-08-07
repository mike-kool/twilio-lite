package com.example.signalwire

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetentionTest {

    private val now = 1_700_000_000_000L

    private fun event(
        id: String,
        ageMs: Long,
        status: SmsStatus = SmsStatus.SENT,
        direction: SmsDirection = SmsDirection.OUTBOUND,
    ) = SmsEvent(
        id = id,
        timestamp = now - ageMs,
        to = "+15551234567",
        body = "b",
        status = status,
        direction = direction,
    )

    @Test
    fun `events younger than 7 days are kept`() {
        val kept = pruneLog(
            listOf(
                event("6d", RETENTION_MS - 1),
                event("1h", 3_600_000L),
                event("now", 0),
            ),
            now,
        )

        assertEquals(listOf("6d", "1h", "now"), kept.map { it.id })
    }

    @Test
    fun `events at or past 7 days are dropped`() {
        val kept = pruneLog(
            listOf(
                event("exactly7d", RETENTION_MS),
                event("8d", RETENTION_MS + 86_400_000L),
                event("fresh", 0),
            ),
            now,
        )

        assertEquals(listOf("fresh"), kept.map { it.id })
    }

    @Test
    fun `size ceiling keeps the newest when a week overflows it`() {
        val many = (1..MAX_EVENTS + 50).map { event("e$it", it.toLong()) }

        val kept = pruneLog(many, now)

        assertEquals(MAX_EVENTS, kept.size)
        assertEquals("e${MAX_EVENTS + 50}", kept.last().id)
    }

    @Test
    fun `only terminal outbound events count toward totals`() {
        assertTrue(countsTowardTotals(event("a", 0, SmsStatus.SENT)))
        assertTrue(countsTowardTotals(event("b", 0, SmsStatus.FAILED)))
        assertTrue(countsTowardTotals(event("c", 0, SmsStatus.MALFORMED)))
        assertTrue(countsTowardTotals(event("d", 0, SmsStatus.PERMISSION_DENIED)))

        // Still in flight — counted later, when it resolves.
        assertFalse(countsTowardTotals(event("e", 0, SmsStatus.PENDING)))
        // Inbound is neither sent nor failed.
        assertFalse(
            countsTowardTotals(
                event("f", 0, SmsStatus.RECEIVED, SmsDirection.INBOUND),
            ),
        )
    }

    @Test
    fun `failure bucket covers every non-sent terminal status`() {
        assertTrue(isTerminalFailure(SmsStatus.FAILED))
        assertTrue(isTerminalFailure(SmsStatus.MALFORMED))
        assertTrue(isTerminalFailure(SmsStatus.PERMISSION_DENIED))
        assertFalse(isTerminalFailure(SmsStatus.SENT))
        assertFalse(isTerminalFailure(SmsStatus.PENDING))
        assertFalse(isTerminalFailure(SmsStatus.RECEIVED))
    }
}
