package com.example.signalwire

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.tokenDataStore by preferencesDataStore(name = "fcm_token")
private val TOKEN_KEY = stringPreferencesKey("token")

class TokenStore(private val context: Context) {

    val token: Flow<String?> = context.tokenDataStore.data.map { it[TOKEN_KEY] }

    suspend fun set(token: String) {
        context.tokenDataStore.edit { it[TOKEN_KEY] = token }
    }
}
