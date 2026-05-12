package com.example.signalwire

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

class DispatchWorker(
    context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val raw = inputData.getString(KEY_DISPATCH_JSON) ?: return Result.failure()
        val payload = try {
            json.decodeFromString<DispatchPayload>(raw)
        } catch (e: Exception) {
            return Result.failure()
        }

        val app = applicationContext as SmsApp
        val alreadyHandled = app.eventLog.events.first()
            .asSequence()
            .filter { it.dispatchId == payload.dispatchId }
            .filter { it.status == SmsStatus.SENT || it.status == SmsStatus.PENDING }
            .mapNotNull { it.dispatchIndex }
            .toSet()

        for ((position, recipient) in payload.recipients.withIndex()) {
            if (recipient.index in alreadyHandled) continue
            app.smsSender.send(
                to = recipient.to,
                body = recipient.body,
                dispatchId = payload.dispatchId,
                dispatchIndex = recipient.index,
            )
            if (position < payload.recipients.lastIndex) {
                delay(PACING_MS)
            }
        }

        return Result.success()
    }

    companion object {
        const val KEY_DISPATCH_JSON = "dispatch_json"
        private const val PACING_MS = 1000L
    }
}
