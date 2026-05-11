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

        val pendingResult = goAsync()
        scope.launch {
            try {
                for ((address, parts) in grouped) {
                    if (address.isEmpty()) continue
                    val body = parts.joinToString("") { it.messageBody.orEmpty() }
                    if (body.isEmpty()) continue
                    val timestamp = parts.minOfOrNull { it.timestampMillis }
                        ?: System.currentTimeMillis()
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
