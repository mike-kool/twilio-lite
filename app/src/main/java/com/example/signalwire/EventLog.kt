package com.example.signalwire

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.eventLogDataStore by preferencesDataStore(name = "event_log")
private val EVENTS_KEY = stringPreferencesKey("events_json")

internal const val MAX_EVENTS = 200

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

class EventLogStore(private val context: Context) {

    val events: Flow<List<SmsEvent>> = context.eventLogDataStore.data.map { prefs ->
        prefs[EVENTS_KEY]?.let { json.decodeFromString<List<SmsEvent>>(it) } ?: emptyList()
    }

    suspend fun append(event: SmsEvent) {
        context.eventLogDataStore.edit { prefs ->
            val current = prefs[EVENTS_KEY]
                ?.let { json.decodeFromString<List<SmsEvent>>(it) }
                ?: emptyList()
            val next = capLog(current + event)
            prefs[EVENTS_KEY] = json.encodeToString(next)
        }
    }

    suspend fun clear() {
        context.eventLogDataStore.edit { prefs -> prefs.remove(EVENTS_KEY) }
    }

    suspend fun update(id: String, status: SmsStatus, error: String? = null) {
        context.eventLogDataStore.edit { prefs ->
            val current = prefs[EVENTS_KEY]
                ?.let { json.decodeFromString<List<SmsEvent>>(it) }
                ?: emptyList()
            val next = current.map {
                if (it.id == id) it.copy(status = status, error = error) else it
            }
            prefs[EVENTS_KEY] = json.encodeToString(next)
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
