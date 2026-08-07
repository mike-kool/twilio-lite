package com.example.signalwire

import android.app.Application
import android.content.IntentFilter
import androidx.core.content.ContextCompat

class SmsApp : Application() {

    lateinit var eventLog: EventLogStore
        private set
    lateinit var tokenStore: TokenStore
        private set
    lateinit var smsSender: SmsSender
        private set
    lateinit var relayConfig: RelayConfigStore
        private set

    override fun onCreate() {
        super.onCreate()
        eventLog = EventLogStore(this)
        tokenStore = TokenStore(this)
        smsSender = SmsSender(this, eventLog)
        relayConfig = RelayConfigStore(this)

        ContextCompat.registerReceiver(
            this,
            SmsResultReceiver(eventLog),
            IntentFilter(SmsSender.ACTION_SMS_SENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }
}
