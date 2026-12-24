package com.ninezero.features.social.presentation.models.response

import kotlinx.serialization.Serializable

@Serializable
data class MentionResponse(
    val userId: Int,
    val username: String
)
