package com.example.signalwire

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking

class FcmService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        val app = applicationContext as SmsApp
        runBlocking { app.tokenStore.set(token) }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val app = applicationContext as SmsApp
        val to = message.data["to"]?.trim().orEmpty()
        val body = message.data["body"].orEmpty()

        if (to.isEmpty() || body.isEmpty()) {
            runBlocking {
                app.eventLog.append(
                    app.eventLog.newEvent(to, body, SmsStatus.MALFORMED, "missing to or body"),
                )
            }
            return
        }

        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.SEND_SMS,
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            runBlocking {
                app.eventLog.append(
                    app.eventLog.newEvent(to, body, SmsStatus.PERMISSION_DENIED),
                )
            }
            return
        }

        app.smsSender.send(to, body)
    }
}
