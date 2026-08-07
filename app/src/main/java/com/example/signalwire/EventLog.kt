package com.example.signalwire

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.TimeUnit

private val Context.eventLogDataStore by preferencesDataStore(name = "event_log")
private val EVENTS_KEY = stringPreferencesKey("events_json")
private val SENT_TOTAL_KEY = longPreferencesKey("sent_total")
private val FAILED_TOTAL_KEY = longPreferencesKey("failed_total")

/** Messages are kept for a week, then dropped. Totals below outlive them. */
internal val RETENTION_MS: Long = TimeUnit.DAYS.toMillis(7)

/**
 * Hard ceiling regardless of age. The whole log is one JSON blob rewritten on
 * every append, so this bounds that cost; without it a busy week would make each
 * append proportionally slower.
 */
internal const val MAX_EVENTS = 1000

@Serializable
enum class SmsStatus { PENDING, SENT, FAILED, PERMISSION_DENIED, MALFORMED, RECEIVED }

@Serializable
enum class SmsDirection { OUTBOUND, INBOUND }

@Serializable
data class SmsEvent(
    val id: String,
    val timestamp: Long,
    val to: String,
    val body: String,
    val status: SmsStatus,
    val error: String? = null,
    val direction: SmsDirection = SmsDirection.OUTBOUND,
    val dispatchId: String? = null,
    val dispatchIndex: Int? = null,
)

internal val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun capLog(events: List<SmsEvent>, max: Int = MAX_EVENTS): List<SmsEvent> =
    if (events.size <= max) events else events.takeLast(max)

/** Running totals that survive pruning — the only record of anything older than a week. */
@Serializable
data class RelayTotals(val sent: Long = 0, val failed: Long = 0)

/** An outbound attempt that will never change status again. */
internal fun isTerminalFailure(status: SmsStatus): Boolean =
    status == SmsStatus.FAILED ||
        status == SmsStatus.MALFORMED ||
        status == SmsStatus.PERMISSION_DENIED

internal fun countsTowardTotals(event: SmsEvent): Boolean =
    event.direction == SmsDirection.OUTBOUND &&
        (event.status == SmsStatus.SENT || isTerminalFailure(event.status))

/** Drops anything older than [RETENTION_MS], then applies the size ceiling. */
internal fun pruneLog(
    events: List<SmsEvent>,
    now: Long,
    retentionMs: Long = RETENTION_MS,
    max: Int = MAX_EVENTS,
): List<SmsEvent> = capLog(events.filter { now - it.timestamp < retentionMs }, max)

class EventLogStore(private val context: Context) {

    /** Expired events are filtered on read so the UI is correct even if nothing
     *  has been appended since they aged out; they are physically dropped on the
     *  next write. */
    val events: Flow<List<SmsEvent>> = context.eventLogDataStore.data.map { prefs ->
        val stored = prefs[EVENTS_KEY]
            ?.let { json.decodeFromString<List<SmsEvent>>(it) }
            ?: emptyList()
        pruneLog(stored, System.currentTimeMillis())
    }

    val totals: Flow<RelayTotals> = context.eventLogDataStore.data.map { prefs ->
        RelayTotals(
            sent = prefs[SENT_TOTAL_KEY] ?: 0L,
            failed = prefs[FAILED_TOTAL_KEY] ?: 0L,
        )
    }

    suspend fun append(event: SmsEvent) {
        context.eventLogDataStore.edit { prefs ->
            val current = prefs[EVENTS_KEY]
                ?.let { json.decodeFromString<List<SmsEvent>>(it) }
                ?: emptyList()
            val next = pruneLog(current + event, System.currentTimeMillis())
            prefs[EVENTS_KEY] = json.encodeToString(next)
            // An event appended already terminal (MALFORMED, PERMISSION_DENIED)
            // never passes through update(), so it is counted here instead.
            if (countsTowardTotals(event)) prefs.bump(event.status)
        }
    }

    suspend fun clear() {
        context.eventLogDataStore.edit { prefs -> prefs.remove(EVENTS_KEY) }
    }

    /** Lifetime totals are deliberately not cleared with the message log. */
    suspend fun resetTotals() {
        context.eventLogDataStore.edit { prefs ->
            prefs.remove(SENT_TOTAL_KEY)
            prefs.remove(FAILED_TOTAL_KEY)
        }
    }

    suspend fun update(id: String, status: SmsStatus, error: String? = null) {
        context.eventLogDataStore.edit { prefs ->
            val current = prefs[EVENTS_KEY]
                ?.let { json.decodeFromString<List<SmsEvent>>(it) }
                ?: emptyList()
            val previous = current.firstOrNull { it.id == id }
            val next = current.map {
                if (it.id == id) it.copy(status = status, error = error) else it
            }
            prefs[EVENTS_KEY] = json.encodeToString(next)
            // Count the PENDING -> terminal transition once. Guarding on the
            // previous status keeps a repeated update from double-counting.
            if (previous != null &&
                !countsTowardTotals(previous) &&
                countsTowardTotals(previous.copy(status = status))
            ) {
                prefs.bump(status)
            }
        }
    }

    private fun MutablePreferences.bump(status: SmsStatus) {
        if (status == SmsStatus.SENT) {
            this[SENT_TOTAL_KEY] = (this[SENT_TOTAL_KEY] ?: 0L) + 1
        } else {
            this[FAILED_TOTAL_KEY] = (this[FAILED_TOTAL_KEY] ?: 0L) + 1
        }
    }

    fun newEvent(
        to: String,
        body: String,
        status: SmsStatus,
        error: String? = null,
        dispatchId: String? = null,
        dispatchIndex: Int? = null,
    ) = SmsEvent(
        id = UUID.randomUUID().toString(),
        timestamp = System.currentTimeMillis(),
        to = to,
        body = body,
        status = status,
        error = error,
        dispatchId = dispatchId,
        dispatchIndex = dispatchIndex,
    )
}
