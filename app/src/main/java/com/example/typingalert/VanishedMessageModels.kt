package com.example.typingalert

import org.json.JSONObject

enum class MediaKind {
    TEXT,
    PHOTO,
    VOICE,
    AUDIO,
    VIDEO,
    VIDEO_NOTE,
    ANIMATION,
    STICKER,
    DOCUMENT,
    UNAVAILABLE
}

data class CachedUnreadMessage(
    val chatId: Long,
    val messageId: Long,
    val senderName: String,
    val sentTimestamp: Long,
    val contentType: String,
    val mediaKind: MediaKind,
    val text: String,
    var mediaPath: String? = null,
    var thumbnailPath: String? = null,
    var durationSeconds: Int = 0,
    var mediaSizeBytes: Long = 0,
    var mediaLabel: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("chatId", chatId)
        .put("messageId", messageId)
        .put("senderName", senderName)
        .put("sentTimestamp", sentTimestamp)
        .put("contentType", contentType)
        .put("mediaKind", mediaKind.name)
        .put("text", text)
        .put("mediaPath", mediaPath)
        .put("thumbnailPath", thumbnailPath)
        .put("durationSeconds", durationSeconds)
        .put("mediaSizeBytes", mediaSizeBytes)
        .put("mediaLabel", mediaLabel)

    companion object {
        fun fromJson(item: JSONObject): CachedUnreadMessage = CachedUnreadMessage(
            chatId = item.optLong("chatId"),
            messageId = item.optLong("messageId"),
            senderName = item.optString("senderName", "Telegram contact"),
            sentTimestamp = item.optLong("sentTimestamp"),
            contentType = item.optString("contentType", "Text"),
            mediaKind = parseMediaKind(item.optString("mediaKind", ""), item.optString("contentType", "Text")),
            text = item.optString("text", ""),
            mediaPath = item.optString("mediaPath").takeIf { it.isNotBlank() },
            thumbnailPath = item.optString("thumbnailPath").takeIf { it.isNotBlank() },
            durationSeconds = item.optInt("durationSeconds"),
            mediaSizeBytes = item.optLong("mediaSizeBytes"),
            mediaLabel = item.optString("mediaLabel", "")
        )
    }
}

fun parseMediaKind(saved: String, contentType: String): MediaKind {
    return runCatching { MediaKind.valueOf(saved) }.getOrElse {
        when {
            contentType.contains("Photo", ignoreCase = true) -> MediaKind.PHOTO
            contentType.contains("Voice", ignoreCase = true) -> MediaKind.VOICE
            contentType.contains("Audio", ignoreCase = true) -> MediaKind.AUDIO
            contentType.contains("Video note", ignoreCase = true) -> MediaKind.VIDEO_NOTE
            contentType.contains("Video", ignoreCase = true) -> MediaKind.VIDEO
            contentType.contains("Animation", ignoreCase = true) || contentType.contains("GIF", ignoreCase = true) -> MediaKind.ANIMATION
            contentType.contains("Sticker", ignoreCase = true) -> MediaKind.STICKER
            contentType.contains("Document", ignoreCase = true) -> MediaKind.DOCUMENT
            contentType.contains("Text", ignoreCase = true) -> MediaKind.TEXT
            else -> MediaKind.UNAVAILABLE
        }
    }
}

data class SevenParts(
    val first: String,
    val second: String,
    val third: String?,
    val fourth: String?,
    val fifth: Int,
    val sixth: Long,
    val seventh: String
)

data class DeletedMessageEntry(
    val chatId: Long,
    val messageId: Long,
    val senderName: String,
    val sentTimestamp: Long,
    val deletedTimestamp: Long,
    val contentType: String,
    val mediaKind: MediaKind,
    val text: String,
    val mediaPath: String? = null,
    val thumbnailPath: String? = null,
    val durationSeconds: Int = 0,
    val mediaSizeBytes: Long = 0,
    val mediaLabel: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("chatId", chatId)
        .put("messageId", messageId)
        .put("senderName", senderName)
        .put("sentTimestamp", sentTimestamp)
        .put("deletedTimestamp", deletedTimestamp)
        .put("contentType", contentType)
        .put("mediaKind", mediaKind.name)
        .put("text", text)
        .put("mediaPath", mediaPath)
        .put("thumbnailPath", thumbnailPath)
        .put("durationSeconds", durationSeconds)
        .put("mediaSizeBytes", mediaSizeBytes)
        .put("mediaLabel", mediaLabel)

    companion object {
        fun fromJson(item: JSONObject): DeletedMessageEntry = DeletedMessageEntry(
            chatId = item.optLong("chatId"),
            messageId = item.optLong("messageId"),
            senderName = item.optString("senderName", "Telegram contact"),
            sentTimestamp = item.optLong("sentTimestamp"),
            deletedTimestamp = item.optLong("deletedTimestamp"),
            contentType = item.optString("contentType", "Text"),
            mediaKind = parseMediaKind(item.optString("mediaKind", ""), item.optString("contentType", "Text")),
            text = item.optString("text", ""),
            mediaPath = item.optString("mediaPath").takeIf { it.isNotBlank() },
            thumbnailPath = item.optString("thumbnailPath").takeIf { it.isNotBlank() },
            durationSeconds = item.optInt("durationSeconds"),
            mediaSizeBytes = item.optLong("mediaSizeBytes"),
            mediaLabel = item.optString("mediaLabel", "")
        )
    }
}
