package com.example.signalwire

import kotlinx.serialization.Serializable

@Serializable
data class DispatchPayload(
    val dispatchId: String,
    val chunkIndex: Int,
    val chunkTotal: Int,
    val recipients: List<DispatchRecipient>,
)

@Serializable
data class DispatchRecipient(
    val index: Int,
    val to: String,
    val body: String,
)
