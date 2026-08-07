package com.example.signalwire

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** Request body for POST /api/webhooks/sms/inbound. */
@Serializable
data class InboundSmsPayload(
    val from: String,
    val body: String,
    val receivedAt: String,
    val messageId: String,
)

/**
 * Device-local id the server dedupes on: SHA-256 of sender, SMS-centre
 * timestamp and body. Deterministic, so a redelivered broadcast or a retried
 * upload produces the same id, and it carries no message content.
 */
fun inboundMessageId(from: String, timestampMillis: Long, body: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$from|$timestampMillis|$body".toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/**
 * Forwards are abandoned once the message is a day old: a stale health signal
 * is worthless and would confuse the server's liveness logic.
 */
fun isTooOldToForward(receivedAtMillis: Long, nowMillis: Long): Boolean =
    nowMillis - receivedAtMillis > MAX_FORWARD_AGE_MS

val MAX_FORWARD_AGE_MS: Long = TimeUnit.HOURS.toMillis(24)

private val iso8601Utc: SimpleDateFormat
    get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

fun isoUtc(timestampMillis: Long): String = iso8601Utc.format(Date(timestampMillis))

/**
 * Queues one inbound SMS for delivery to the backend. Safe to call from
 * BroadcastReceiver.onReceive — enqueuing is local and returns immediately;
 * the network round trip happens in [InboundForwardWorker].
 */
fun enqueueInboundForward(
    context: Context,
    from: String,
    body: String,
    timestampMillis: Long,
) {
    val messageId = inboundMessageId(from, timestampMillis, body)

    val request = OneTimeWorkRequestBuilder<InboundForwardWorker>()
        .setInputData(
            Data.Builder()
                .putString(InboundForwardWorker.KEY_FROM, from)
                .putString(InboundForwardWorker.KEY_BODY, body)
                .putString(InboundForwardWorker.KEY_MESSAGE_ID, messageId)
                .putLong(InboundForwardWorker.KEY_RECEIVED_AT, timestampMillis)
                .build(),
        )
        .setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        )
        .setBackoffCriteria(
            BackoffPolicy.EXPONENTIAL,
            InboundForwardWorker.INITIAL_BACKOFF_SECONDS,
            TimeUnit.SECONDS,
        )
        .build()

    // KEEP: if the same message is broadcast twice, the first upload stands.
    WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
        "inbound-$messageId",
        ExistingWorkPolicy.KEEP,
        request,
    )
}
