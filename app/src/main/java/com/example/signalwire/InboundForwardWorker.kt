package com.example.signalwire

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Posts one received SMS to the backend's inbound webhook.
 *
 * Retries with exponential backoff on any non-2xx or network failure, and gives
 * up once the message is [MAX_AGE_MS] old — a day-old health signal is worthless
 * and a stale forward would confuse the server's liveness logic.
 *
 * Message bodies are never logged. Log lines carry the messageId hash only.
 */
class InboundForwardWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val from = inputData.getString(KEY_FROM) ?: return Result.failure()
        val body = inputData.getString(KEY_BODY) ?: return Result.failure()
        val messageId = inputData.getString(KEY_MESSAGE_ID) ?: return Result.failure()
        val receivedAt = inputData.getLong(KEY_RECEIVED_AT, 0L)
        if (receivedAt <= 0L) return Result.failure()

        if (isTooOldToForward(receivedAt, System.currentTimeMillis())) {
            Log.w(TAG, "dropping $messageId: older than 24h")
            return Result.failure()
        }

        // Read per-attempt, so a secret or endpoint corrected on the device is
        // picked up by messages already queued and retrying.
        val config = (applicationContext as SmsApp).relayConfig.config.first()
        if (!config.isComplete) {
            Log.e(TAG, "relay endpoint or secret not configured; set them in the app's Settings")
            return Result.failure()
        }

        val payload = InboundSmsPayload(
            from = from,
            body = body,
            receivedAt = isoUtc(receivedAt),
            messageId = messageId,
        )

        return withContext(Dispatchers.IO) {
            try {
                val code = post(config, json.encodeToString(payload))
                if (code in 200..299) {
                    Log.i(TAG, "forwarded $messageId ($code)")
                    Result.success()
                } else {
                    Log.w(TAG, "forward of $messageId failed with HTTP $code; will retry")
                    Result.retry()
                }
            } catch (e: IOException) {
                Log.w(TAG, "forward of $messageId failed: ${e.javaClass.simpleName}; will retry")
                Result.retry()
            }
        }
    }

    private fun post(config: RelayConfig, jsonBody: String): Int {
        val connection = URL(config.inboundUrl).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("X-Relay-Secret", config.secret)
            connection.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val KEY_FROM = "from"
        const val KEY_BODY = "body"
        const val KEY_MESSAGE_ID = "message_id"
        const val KEY_RECEIVED_AT = "received_at"

        const val INITIAL_BACKOFF_SECONDS = 30L

        private const val TIMEOUT_MS = 20_000
        private const val TAG = "InboundForward"
    }
}
