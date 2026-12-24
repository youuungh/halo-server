package com.ninezero.features.chat.presentation.models.response

import kotlinx.serialization.Serializable

@Serializable
data class RoomMutedEvent(
    val roomId: Int,
    val muted: Boolean
)
