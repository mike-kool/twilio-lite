package com.example.signalwire

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.relayConfigDataStore by preferencesDataStore(name = "relay_config")
private val INBOUND_URL_KEY = stringPreferencesKey("inbound_url")
private val SECRET_KEY = stringPreferencesKey("relay_secret")

data class RelayConfig(val inboundUrl: String, val secret: String) {
    val isComplete: Boolean get() = inboundUrl.isNotBlank() && secret.isNotBlank()
}

/**
 * Where inbound SMS gets forwarded, and the secret it authenticates with.
 *
 * Editable on the device so the endpoint or a rotated secret can change without
 * rebuilding and reinstalling the APK. Values are written to disk, so they
 * survive app restarts, force-stops and reboots; only uninstall or "Clear data"
 * loses them.
 *
 * The build-time values from local.properties act as the initial defaults, so a
 * fresh install is already working and the screen is only needed to change them.
 */
class RelayConfigStore(private val context: Context) {

    val config: Flow<RelayConfig> = context.relayConfigDataStore.data.map { prefs ->
        RelayConfig(
            inboundUrl = prefs[INBOUND_URL_KEY] ?: BuildConfig.RELAY_INBOUND_URL,
            secret = prefs[SECRET_KEY] ?: BuildConfig.RELAY_SECRET,
        )
    }

    suspend fun set(inboundUrl: String, secret: String) {
        context.relayConfigDataStore.edit { prefs ->
            prefs[INBOUND_URL_KEY] = inboundUrl.trim()
            prefs[SECRET_KEY] = secret.trim()
        }
    }

    /** Drops the on-device overrides, falling back to the values compiled in. */
    suspend fun resetToBuildDefaults() {
        context.relayConfigDataStore.edit { prefs ->
            prefs.remove(INBOUND_URL_KEY)
            prefs.remove(SECRET_KEY)
        }
    }
}

/** Shown in the UI so a secret is never displayed in full by default. */
fun maskSecret(secret: String): String = when {
    secret.isEmpty() -> "not set"
    secret.length <= 8 -> "•".repeat(secret.length)
    else -> "${secret.take(4)}${"•".repeat(8)}${secret.takeLast(4)}"
}
