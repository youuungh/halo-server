package com.ninezero.features.chat.domain

import com.ninezero.core.common.config.ChatMessageType

/** 채팅방 목록 마지막 메시지 미리보기 */
fun createMessagePreview(
    content: String?,
    messageType: ChatMessageType,
    mediaAttachments: List<String>?
): String {
    return when {
        !content.isNullOrBlank() -> content.take(50)
        messageType == ChatMessageType.IMAGE -> {
            val count = mediaAttachments?.size ?: 1
            if (count > 1) "사진 ${count}장을 보냈습니다" else "사진을 보냈습니다"
        }
        messageType == ChatMessageType.VIDEO -> {
            val count = mediaAttachments?.size ?: 1
            if (count > 1) "동영상 ${count}개를 보냈습니다" else "동영상을 보냈습니다"
        }
        messageType == ChatMessageType.FILE -> {
            val count = mediaAttachments?.size ?: 1
            if (count > 1) "파일 ${count}개를 보냈습니다" else "파일을 보냈습니다"
        }
        messageType == ChatMessageType.PRODUCT_LINK -> "상품을 공유했습니다"
        messageType == ChatMessageType.POST_LINK -> "포스트를 공유했습니다"
        else -> "메시지를 보냈습니다"
    }
}
