package com.example.signalwire

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SmsSender(
    private val context: Context,
    private val eventLog: EventLogStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun send(
        to: String,
        body: String,
        dispatchId: String? = null,
        dispatchIndex: Int? = null,
    ) {
        val cleanedTo = to.trim()
        val cleanedBody = body.trim()
        if (cleanedTo.isEmpty() || cleanedBody.isEmpty()) {
            scope.launch {
                eventLog.append(
                    eventLog.newEvent(
                        to = cleanedTo,
                        body = cleanedBody,
                        status = SmsStatus.MALFORMED,
                        error = "blank to or body",
                        dispatchId = dispatchId,
                        dispatchIndex = dispatchIndex,
                    ),
                )
            }
            return
        }

        val event = eventLog.newEvent(
            to = cleanedTo,
            body = cleanedBody,
            status = SmsStatus.PENDING,
            dispatchId = dispatchId,
            dispatchIndex = dispatchIndex,
        )
        scope.launch { eventLog.append(event) }

        try {
            val sm = context.getSystemService(SmsManager::class.java)
            val parts = sm.divideMessage(cleanedBody)
            val sentIntents = ArrayList<PendingIntent>(parts.size)
            for (i in parts.indices) {
                val intent = Intent(ACTION_SMS_SENT).apply {
                    setPackage(context.packageName)
                    putExtra(EXTRA_EVENT_ID, event.id)
                    putExtra(EXTRA_PART_INDEX, i)
                    putExtra(EXTRA_PART_COUNT, parts.size)
                }
                sentIntents += PendingIntent.getBroadcast(
                    context,
                    (event.id.hashCode() * 31) + i,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
            sm.sendMultipartTextMessage(cleanedTo, null, parts, sentIntents, null)
        } catch (e: IllegalArgumentException) {
            scope.launch {
                eventLog.update(event.id, SmsStatus.MALFORMED, e.message ?: "illegal_argument")
            }
        } catch (e: SecurityException) {
            scope.launch {
                eventLog.update(event.id, SmsStatus.PERMISSION_DENIED, e.message)
            }
        }
    }

    companion object {
        const val ACTION_SMS_SENT = "com.example.signalwire.ACTION_SMS_SENT"
        const val EXTRA_EVENT_ID = "event_id"
        const val EXTRA_PART_INDEX = "part_index"
        const val EXTRA_PART_COUNT = "part_count"
    }
}

class SmsResultReceiver(private val eventLog: EventLogStore) : BroadcastReceiver() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val partResults = mutableMapOf<String, MutableMap<Int, Int>>()

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SmsSender.ACTION_SMS_SENT) return
        val eventId = intent.getStringExtra(SmsSender.EXTRA_EVENT_ID) ?: return
        val partIndex = intent.getIntExtra(SmsSender.EXTRA_PART_INDEX, -1)
        val partCount = intent.getIntExtra(SmsSender.EXTRA_PART_COUNT, -1)
        if (partIndex < 0 || partCount <= 0) return

        val perPart = partResults.getOrPut(eventId) { mutableMapOf() }
        perPart[partIndex] = resultCode

        if (perPart.size < partCount) return

        val firstFailureCode = perPart.values.firstOrNull { it != Activity.RESULT_OK }
        val (status, error) = if (firstFailureCode == null) {
            SmsStatus.SENT to null
        } else {
            SmsStatus.FAILED to resultCodeToReason(firstFailureCode)
        }
        partResults.remove(eventId)
        scope.launch { eventLog.update(eventId, status, error) }
    }

    private fun resultCodeToReason(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_NO_SERVICE -> "no_service"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "radio_off"
        SmsManager.RESULT_ERROR_NULL_PDU -> "null_pdu"
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "generic_failure"
        // The framework's per-app ceiling (SmsUsageMonitor): N messages per
        // rolling window for an app that isn't the default SMS handler. Pacing
        // does not avoid it — it counts messages, not rate.
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "limit_exceeded"
        else -> "code_$code"
    }
}
