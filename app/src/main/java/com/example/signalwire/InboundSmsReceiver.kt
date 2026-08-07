package com.example.signalwire

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID

class InboundSmsReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.applicationContext as SmsApp

        val messages: Array<SmsMessage> =
            Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val grouped: Map<String, List<SmsMessage>> =
            messages.groupBy { it.originatingAddress.orEmpty() }

        // Reassembled up front so the forward is enqueued inside onReceive's
        // budget: enqueueing is a local DB write, the POST happens in the worker.
        val reassembled = grouped.mapNotNull { (address, parts) ->
            if (address.isEmpty()) return@mapNotNull null
            val body = parts.joinToString("") { it.messageBody.orEmpty() }
            if (body.isEmpty()) return@mapNotNull null
            val timestamp = parts.minOfOrNull { it.timestampMillis }
                ?: System.currentTimeMillis()
            Triple(address, body, timestamp)
        }

        for ((address, body, timestamp) in reassembled) {
            enqueueInboundForward(context, from = address, body = body, timestampMillis = timestamp)
        }

        val pendingResult = goAsync()
        scope.launch {
            try {
                for ((address, body, timestamp) in reassembled) {
                    app.eventLog.append(
                        SmsEvent(
                            id = UUID.randomUUID().toString(),
                            timestamp = timestamp,
                            to = address,
                            body = body,
                            status = SmsStatus.RECEIVED,
                            direction = SmsDirection.INBOUND,
                        ),
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
