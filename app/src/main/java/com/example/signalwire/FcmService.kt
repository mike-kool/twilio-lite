package com.example.signalwire

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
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

        val dispatchJson = message.data["dispatch"]
        if (!dispatchJson.isNullOrEmpty()) {
            handleDispatch(dispatchJson)
            return
        }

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

    private fun handleDispatch(dispatchJson: String) {
        val dispatchId = try {
            json.decodeFromString<DispatchPayload>(dispatchJson).dispatchId
        } catch (e: Exception) {
            return
        }

        val request = OneTimeWorkRequestBuilder<DispatchWorker>()
            .setInputData(
                Data.Builder()
                    .putString(DispatchWorker.KEY_DISPATCH_JSON, dispatchJson)
                    .build(),
            )
            .build()

        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            dispatchId,
            ExistingWorkPolicy.APPEND,
            request,
        )
    }
}
