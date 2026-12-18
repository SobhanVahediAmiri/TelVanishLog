package com.example.typingalert

import android.util.Log
import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.tdlibandroid.ktx.TdClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class AlertEntry(val contactName: String, val timestamp: Long)

object TelegramClientManager {
    private const val PREFS_NAME = "typing_alert_settings"
    private const val HISTORY_KEY = "alert_history"
    private const val MONITORING_KEY = "monitoring"
    private const val DELAY_KEY = "delay_seconds"
    private const val API_ID_KEY = "telegram_api_id"
    private const val API_HASH_KEY = "telegram_api_hash"
    private const val ALERT_CHANNEL_ID = "typing_alerts"
    private const val MAX_HISTORY_ENTRIES = 100
    private const val DELETED_HISTORY_KEY = "deleted_messages"
    private const val CACHED_MESSAGES_KEY = "cached_unread_messages"
    private const val LAST_READ_KEY = "last_read_inbox_ids"
    private const val IGNORE_OPENED_KEY = "ignore_already_opened"
    private const val MAX_CACHED_MESSAGES = 200
    private const val MAX_VANISH_MEDIA_BYTES = 150L * 1024L * 1024L
    private const val MAX_DOWNLOAD_BYTES = 30L * 1024L * 1024L
    private const val OUTGOING_IDS_KEY = "outgoing_message_ids"
    private const val LAST_USER_ID_KEY = "last_user_id"
    private const val MAX_OUTGOING_IDS = 1000
    private const val MAX_DELETED_MEDIA_BYTES = 250L * 1024L * 1024L

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingAlerts = ConcurrentHashMap<Long, PendingAlert>()
    private val incomingMessageVersions = ConcurrentHashMap<Long, Long>()
    private val cachedUnreadMessages = ConcurrentHashMap<String, CachedUnreadMessage>()
    private val lastReadInboxMessageIds = ConcurrentHashMap<Long, Long>()
    private val outgoingMessageIds: MutableSet<Long> = java.util.Collections.synchronizedSet(LinkedHashSet<Long>())
    private val deletedWhileDownloading = ConcurrentHashMap<String, Boolean>()
    private val inFlightCaches = ConcurrentHashMap.newKeySet<String>()
    private val downloadSemaphore = Semaphore(2)
    private val nonPrivateChatIds = ConcurrentHashMap.newKeySet<Long>()
    @Volatile private var client: TdClient? = null
    @Volatile private var currentUserId: Long? = null
    @Volatile private var preferences: SharedPreferences? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var clientInitialized = false
    private var updateCollector: Job? = null
    @Volatile private var collectorScope: CoroutineScope? = null
    @Volatile private var recreateOnClose = false
    @Volatile private var getMeJob: Job? = null

    private val _hasApiCredentials = MutableStateFlow(false)
    val hasApiCredentials: StateFlow<Boolean> = _hasApiCredentials.asStateFlow()
    private val _authorizationState = MutableStateFlow<TdApi.AuthorizationState?>(null)
    val authorizationState: StateFlow<TdApi.AuthorizationState?> = _authorizationState.asStateFlow()
    private val _history = MutableStateFlow<List<AlertEntry>>(emptyList())
    val history: StateFlow<List<AlertEntry>> = _history.asStateFlow()
    private val _monitoring = MutableStateFlow(true)
    val monitoring: StateFlow<Boolean> = _monitoring.asStateFlow()
    private val _delaySeconds = MutableStateFlow(15)
    val delaySeconds: StateFlow<Int> = _delaySeconds.asStateFlow()
    private val _deletedMessages = MutableStateFlow<List<DeletedMessageEntry>>(emptyList())
    val deletedMessages: StateFlow<List<DeletedMessageEntry>> = _deletedMessages.asStateFlow()
    private val _ignoreAlreadyOpened = MutableStateFlow(true)
    val ignoreAlreadyOpened: StateFlow<Boolean> = _ignoreAlreadyOpened.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    @Synchronized
    private fun ensurePrefs(context: Context): SharedPreferences {
        val app = context.applicationContext
        appContext = app
        val existing = preferences
        if (existing != null) return existing
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        preferences = prefs
        _history.update { loadHistory() }
        _monitoring.value = prefs.getBoolean(MONITORING_KEY, true)
        _delaySeconds.value = prefs.getInt(DELAY_KEY, 15).coerceIn(10, 60)
        _ignoreAlreadyOpened.value = prefs.getBoolean(IGNORE_OPENED_KEY, true)
        loadDeletedMessages()
        loadCachedUnreadMessages()
        loadLastReadInboxIds()
        cleanupOrphanedVanishMedia()
        loadOutgoingMessageIds()
        val savedId = prefs.getInt(API_ID_KEY, 0)
        val savedHash = prefs.getString(API_HASH_KEY, "")?.trim().orEmpty()
        _hasApiCredentials.value = savedId > 0 && savedHash.isNotEmpty()
        return prefs
    }

    @Synchronized
    fun initialize(context: Context, serviceScope: CoroutineScope) {
        val prefs = ensurePrefs(context)
        collectorScope = serviceScope

        val apiId = prefs.getInt(API_ID_KEY, 0)
        val apiHash = prefs.getString(API_HASH_KEY, "")?.trim().orEmpty()
        if (apiId <= 0 || apiHash.isEmpty()) {
            _hasApiCredentials.value = false
            return
        }
        _hasApiCredentials.value = true

        if (client == null) {
            try {
                val databaseDirectory = File(context.applicationContext.filesDir, "tdlib").apply { mkdirs() }
                client = TdClient(
                    filesDir = databaseDirectory.absolutePath,
                    apiId = apiId,
                    apiHash = apiHash,
                    verbosityLevel = 1
                )
            } catch (exception: Exception) {
                _error.value = exception.message ?: "Unable to start TDLib. Check the API credentials."
            } catch (error: UnsatisfiedLinkError) {
                _error.value = "TDLib native library could not be loaded: ${error.message}"
            }
        }

        val tdClient = client ?: return
        if (updateCollector?.isActive != true) {
            updateCollector = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                tdClient.updates.collect { update -> handleUpdate(tdClient, update) }
            }
            if (!clientInitialized) {
                tdClient.init()
                clientInitialized = true
            }
        }
    }

    fun preload(context: Context) {
        ensurePrefs(context)
    }

    fun submitApiCredentials(context: Context, apiIdInput: String, apiHashInput: String) {
        val parsedId = apiIdInput.trim().toIntOrNull()
        val cleanedHash = apiHashInput.trim()
        if (parsedId == null || parsedId <= 0) {
            _error.value = "Enter a valid numeric API ID from my.telegram.org."
            return
        }
        if (cleanedHash.length < 10 || cleanedHash.any { it.isWhitespace() }) {
            _error.value = "Enter a valid API Hash from my.telegram.org."
            return
        }
        val prefs = ensurePrefs(context)
        _error.value = null
        prefs.edit()
            .putInt(API_ID_KEY, parsedId)
            .putString(API_HASH_KEY, cleanedHash)
            .apply()
        _hasApiCredentials.value = true
        val app = context.applicationContext
        val scope = collectorScope ?: engineScope
        engineScope.launch { initialize(app, scope) }
    }

    suspend fun clearApiCredentials() {
        _error.value = null
        recreateOnClose = false
        preferences?.edit()
            ?.remove(API_ID_KEY)
            ?.remove(API_HASH_KEY)
            ?.apply()
        _hasApiCredentials.value = false
        val tdClient = client
        if (tdClient != null) {
            val closedResult = runCatching { tdClient.send(TdApi.Close()) }
            if (closedResult.isFailure) {
                handleClientClosed(tdClient)
            }
        } else {
            _authorizationState.value = null
        }
    }

    private fun handleUpdate(tdClient: TdClient, update: TdApi.Update) {
        when (update) {
            is TdApi.UpdateAuthorizationState -> {
                _authorizationState.value = update.authorizationState
                _error.value = null
                when (update.authorizationState) {
                    is TdApi.AuthorizationStateReady -> {
                        if (getMeJob?.isActive != true) {
                            getMeJob = engineScope.launch { fetchCurrentUserId() }
                        }
                    }
                    is TdApi.AuthorizationStateClosed -> handleClientClosed(tdClient)
                }
            }

            is TdApi.UpdateChatAction -> {
                val sender = update.senderId
                val ownUserId = currentUserId
                if (ownUserId == null) {
                    if (_authorizationState.value is TdApi.AuthorizationStateReady && getMeJob?.isActive != true) {
                        getMeJob = engineScope.launch { fetchCurrentUserId() }
                    }
                } else if (_monitoring.value && update.action is TdApi.ChatActionTyping &&
                    sender is TdApi.MessageSenderUser && sender.userId != ownUserId &&
                    !nonPrivateChatIds.contains(update.chatId)
                ) {
                    val version = incomingMessageVersions[update.chatId] ?: 0L
                    engineScope.launch { processTyping(update.chatId, version) }
                }
            }

            is TdApi.UpdateNewMessage -> {
                if (update.message.isOutgoing) {
                    addOutgoingMessageId(update.message.id)
                } else {
                    synchronized(pendingAlerts) {
                        val chatId = update.message.chatId
                        incomingMessageVersions[chatId] = (incomingMessageVersions[chatId] ?: 0L) + 1L
                        pendingAlerts.remove(chatId)?.job?.cancel()
                    }
                    if (!nonPrivateChatIds.contains(update.message.chatId)) {
                        engineScope.launch { cacheIncomingMessage(tdClient, update.message) }
                    }
                }
            }

            is TdApi.UpdateMessageSendSucceeded -> {
                addOutgoingMessageId(update.message.id)
                addOutgoingMessageId(update.oldMessageId)
            }

            is TdApi.UpdateChatReadInbox -> {
                lastReadInboxMessageIds[update.chatId] = update.lastReadInboxMessageId
                saveLastReadInboxIds()
                if (_ignoreAlreadyOpened.value) evictOpenedUnreadCache(update.chatId, update.lastReadInboxMessageId)
            }

            is TdApi.UpdateDeleteMessages -> {
                if (update.isPermanent && !update.fromCache) {
                    engineScope.launch { processDeletedMessages(tdClient, update) }
                }
            }
        }
    }

    private fun handleClientClosed(closedClient: TdClient) {
        val shouldRecreate: Boolean
        val app: Context?
        val scope: CoroutineScope?
        synchronized(this) {
            if (client !== closedClient) return
            stopDetection()
            currentUserId = null
            getMeJob?.cancel()
            getMeJob = null
            nonPrivateChatIds.clear()
            updateCollector?.cancel()
            updateCollector = null
            client = null
            clientInitialized = false
            shouldRecreate = recreateOnClose && _hasApiCredentials.value
            val wipeV2 = recreateOnClose
            recreateOnClose = false
            app = appContext
            scope = collectorScope
            if (!_hasApiCredentials.value) {
                _authorizationState.value = null
            }
            if (wipeV2) wipeV2Data()
        }
        if (shouldRecreate && app != null && scope != null && scope.coroutineContext[Job]?.isActive == true) {
            engineScope.launch { initialize(app, scope) }
        }
    }

    private suspend fun fetchCurrentUserId() {
        val delays = longArrayOf(1000L, 2000L, 5000L, 10000L)
        for (attempt in 0..delays.size) {
            val tdClient = client ?: return
            if (_authorizationState.value !is TdApi.AuthorizationStateReady) return
            try {
                val me = tdClient.send(TdApi.GetMe())
                if (me != null) {
                    val previousUserId = preferences?.getLong(LAST_USER_ID_KEY, 0L) ?: 0L
                    if (previousUserId != 0L && previousUserId != me.id) wipeV2Data()
                    preferences?.edit()?.putLong(LAST_USER_ID_KEY, me.id)?.apply()
                    currentUserId = me.id
                    _error.value = null
                    runCatching { tdClient.send(TdApi.LoadChats(TdApi.ChatListMain(), 100)) }
                    return
                }
                if (attempt == delays.size) return
            } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                if (attempt == delays.size) {
                    _error.value = exception.message ?: "Unable to verify Telegram account."
                    return
                }
            }
            delay(delays[attempt])
        }
    }

    private suspend fun cacheIncomingMessage(tdClient: TdClient, message: TdApi.Message) {
        val flightKey = cachedKey(message.chatId, message.id)
        inFlightCaches.add(flightKey)
        try {
            cacheIncomingMessageInner(tdClient, message)
        } finally {
            inFlightCaches.remove(flightKey)
            deletedWhileDownloading.remove(flightKey)
        }
    }

    private suspend fun cacheIncomingMessageInner(tdClient: TdClient, message: TdApi.Message) {
        if (message.isOutgoing) return
        if (message.selfDestructType != null) { addOutgoingMessageId(message.id); return }
        if (nonPrivateChatIds.contains(message.chatId)) return
        val chat = runCatching { tdClient.send(TdApi.GetChat(message.chatId)) }.getOrNull() ?: return
        val privateChat = chat.type as? TdApi.ChatTypePrivate
        if (privateChat == null) {
            nonPrivateChatIds.add(message.chatId)
            return
        }
        val senderName = resolvePrivateChatName(tdClient, privateChat, chat)
        val contentType = cachedContentType(message)
        val mediaKind = mediaKindForContent(message)
        val text = cachedText(message)
        val key = cachedKey(message.chatId, message.id)
        val initialEntry = CachedUnreadMessage(
            chatId = message.chatId,
            messageId = message.id,
            senderName = senderName,
            sentTimestamp = message.date * 1000L,
            contentType = contentType,
            mediaKind = mediaKind,
            text = text
        )
        synchronized(cachedUnreadMessages) {
            cachedUnreadMessages[key] = initialEntry
            saveCachedUnreadMessages()
        }

        val content = extractCachedContent(tdClient, message)
        val entry = CachedUnreadMessage(
            chatId = message.chatId,
            messageId = message.id,
            senderName = senderName,
            sentTimestamp = message.date * 1000L,
            contentType = content.first,
            mediaKind = mediaKind,
            text = content.second,
            mediaPath = content.third,
            thumbnailPath = content.fourth,
            durationSeconds = content.fifth,
            mediaSizeBytes = content.sixth,
            mediaLabel = content.seventh
        )
        synchronized(cachedUnreadMessages) {
            val readId = lastReadInboxMessageIds[message.chatId] ?: 0L
            if (_ignoreAlreadyOpened.value && message.id <= readId) {
                cachedUnreadMessages.remove(key)
                entry.mediaPath?.let { deleteMediaFile(it) }
                entry.thumbnailPath?.let { deleteMediaFile(it) }
                saveCachedUnreadMessages()
                return
            }
            if (deletedWhileDownloading.remove(key) == true) {
                cachedUnreadMessages.remove(key)
                var attached = false
                _deletedMessages.update { current ->
                    attached = false
                    current.map { deleted ->
                        if (deleted.chatId == entry.chatId && deleted.messageId == entry.messageId) {
                            attached = true
                            deleted.copy(
                                senderName = entry.senderName,
                                sentTimestamp = entry.sentTimestamp,
                                contentType = entry.contentType,
                                text = entry.text,
                                mediaKind = entry.mediaKind,
                                mediaPath = entry.mediaPath,
                                thumbnailPath = entry.thumbnailPath,
                                durationSeconds = entry.durationSeconds,
                                mediaSizeBytes = entry.mediaSizeBytes,
                                mediaLabel = entry.mediaLabel
                            )
                        } else deleted
                    }
                }
                saveDeletedMessages()
                if (attached) enforceDeletedMediaCap() else {
                    entry.mediaPath?.let { deleteMediaFile(it) }
                    entry.thumbnailPath?.let { deleteMediaFile(it) }
                }
                saveCachedUnreadMessages()
                return
            }
            cachedUnreadMessages[key] = entry
            enforceCacheBounds()
            saveCachedUnreadMessages()
        }
    }

    private fun cachedContentType(message: TdApi.Message): String = when (message.content) {
        is TdApi.MessageText -> "Text"
        is TdApi.MessagePhoto -> "Photo"
        is TdApi.MessageVoiceNote -> "Voice"
        is TdApi.MessageVideoNote -> "Video note"
        is TdApi.MessageVideo -> "Video"
        is TdApi.MessageAnimation -> "Animation"
        is TdApi.MessageAudio -> "Audio"
        is TdApi.MessageSticker -> "Sticker"
        is TdApi.MessageDocument -> "Document"
        else -> "Unavailable"
    }

    private fun mediaKindForContent(message: TdApi.Message): MediaKind = when (message.content) {
        is TdApi.MessageText -> MediaKind.TEXT
        is TdApi.MessagePhoto -> MediaKind.PHOTO
        is TdApi.MessageVoiceNote -> MediaKind.VOICE
        is TdApi.MessageVideoNote -> MediaKind.VIDEO_NOTE
        is TdApi.MessageVideo -> MediaKind.VIDEO
        is TdApi.MessageAnimation -> MediaKind.ANIMATION
        is TdApi.MessageAudio -> MediaKind.AUDIO
        is TdApi.MessageSticker -> MediaKind.STICKER
        is TdApi.MessageDocument -> MediaKind.DOCUMENT
        else -> MediaKind.UNAVAILABLE
    }

    private fun cachedText(message: TdApi.Message): String = when (val content = message.content) {
        is TdApi.MessageText -> content.text.text
        is TdApi.MessagePhoto -> content.caption.text
        is TdApi.MessageVoiceNote -> content.caption.text
        is TdApi.MessageVideo -> content.caption.text
        is TdApi.MessageAnimation -> content.caption.text
        is TdApi.MessageAudio -> content.caption.text
        is TdApi.MessageDocument -> content.caption.text
        is TdApi.MessageSticker -> content.sticker.emoji
        else -> ""
    }

    private suspend fun resolvePrivateChatName(
        tdClient: TdClient,
        privateChat: TdApi.ChatTypePrivate,
        chat: TdApi.Chat
    ): String {
        val user = runCatching { tdClient.send(TdApi.GetUser(privateChat.userId)) }.getOrNull()
        return listOfNotNull(user?.firstName, user?.lastName)
            .joinToString(" ")
            .ifBlank { chat.title.ifBlank { "Telegram contact" } }
    }

    private suspend fun extractCachedContent(
        tdClient: TdClient,
        message: TdApi.Message
    ): SevenParts {
        return when (val content = message.content) {
            is TdApi.MessageText -> SevenParts("Text", content.text.text, null, null, 0, 0, "")
            is TdApi.MessagePhoto -> {
                val caption = content.caption.text
                val photo = content.photo
                val candidates = photo.sizes.sortedByDescending { it.width.toLong() * it.height }
                val fullCandidate = candidates.firstOrNull {
                    val size = effectiveFileSize(it.photo)
                    size == 0L || size <= MAX_DOWNLOAD_BYTES
                } ?: candidates.lastOrNull { effectiveFileSize(it.photo).let { size -> size > 0 && size <= MAX_DOWNLOAD_BYTES } }
                val mediaPath = if (fullCandidate != null) copyDownloadedFile(tdClient, fullCandidate.photo) else null
                val thumbnailSource = candidates.lastOrNull()?.photo
                val thumbnailPath = if (
                    thumbnailSource != null && fullCandidate?.photo?.id != thumbnailSource.id
                ) {
                    val thumbnailSize = effectiveFileSize(thumbnailSource)
                    if (thumbnailSize == 0L || thumbnailSize <= MAX_DOWNLOAD_BYTES) copyDownloadedFile(tdClient, thumbnailSource) else null
                } else null
                val size = mediaPath?.let { File(it).length() } ?: thumbnailPath?.let { File(it).length() } ?: 0L
                val photoPath = mediaPath ?: thumbnailPath
                val distinctThumbnail = if (thumbnailPath != null && thumbnailPath != photoPath) thumbnailPath else null
                SevenParts("Photo", caption, photoPath, distinctThumbnail, 0, size, formatSize(size))
            }
            is TdApi.MessageVoiceNote -> {
                val file = content.voiceNote.voice
                val mediaPath = if (effectiveFileSize(file) in 1..MAX_DOWNLOAD_BYTES) copyDownloadedFile(tdClient, file) else null
                SevenParts("Voice note", content.caption.text, mediaPath, null, content.voiceNote.duration, mediaPath?.let { File(it).length() } ?: effectiveFileSize(file), formatSize(mediaPath?.let { File(it).length() } ?: effectiveFileSize(file)))
            }
            is TdApi.MessageVideoNote -> {
                val video = content.videoNote
                val mediaPath = if (effectiveFileSize(video.video) in 1..MAX_DOWNLOAD_BYTES) copyDownloadedFile(tdClient, video.video) else null
                val thumbnailPath = video.thumbnail?.file?.let { copyDownloadedThumbnail(tdClient, it) }
                val size = mediaPath?.let { File(it).length() } ?: effectiveFileSize(video.video)
                SevenParts("Video note", "", mediaPath, thumbnailPath, video.duration, size, formatSize(size))
            }
            is TdApi.MessageVideo -> {
                val video = content.video
                val mediaPath = if (effectiveFileSize(video.video) in 1..MAX_DOWNLOAD_BYTES) copyDownloadedFile(tdClient, video.video) else null
                val thumbnailPath = video.thumbnail?.file?.let { copyDownloadedThumbnail(tdClient, it) }
                val size = mediaPath?.let { File(it).length() } ?: effectiveFileSize(video.video)
                SevenParts("Video", content.caption.text, mediaPath, thumbnailPath, video.duration, size, formatSize(size))
            }
            is TdApi.MessageAnimation -> {
                val animation = content.animation
                val mediaPath = if (effectiveFileSize(animation.animation) in 1..MAX_DOWNLOAD_BYTES) copyDownloadedFile(tdClient, animation.animation) else null
                val thumbnailPath = animation.thumbnail?.file?.let { copyDownloadedThumbnail(tdClient, it) }
                val size = mediaPath?.let { File(it).length() } ?: effectiveFileSize(animation.animation)
                SevenParts("GIF/Animation", content.caption.text, mediaPath, thumbnailPath, animation.duration, size, formatSize(size))
            }
            is TdApi.MessageAudio -> {
                val audio = content.audio
                val mediaPath = if (effectiveFileSize(audio.audio) in 1..MAX_DOWNLOAD_BYTES) copyDownloadedFile(tdClient, audio.audio) else null
                val thumbnailPath = audio.albumCoverThumbnail?.file?.let { copyDownloadedThumbnail(tdClient, it) }
                val size = mediaPath?.let { File(it).length() } ?: effectiveFileSize(audio.audio)
                SevenParts("Audio", content.caption.text, mediaPath, thumbnailPath, audio.duration, size, formatSize(size))
            }
            is TdApi.MessageSticker -> {
                val sticker = content.sticker
                val mediaPath = if (effectiveFileSize(sticker.sticker) in 1..MAX_DOWNLOAD_BYTES) copyDownloadedFile(tdClient, sticker.sticker) else null
                val thumbnailPath = sticker.thumbnail?.file?.let { copyDownloadedThumbnail(tdClient, it) }
                val size = mediaPath?.let { File(it).length() } ?: effectiveFileSize(sticker.sticker)
                SevenParts("Sticker", content.sticker.emoji, mediaPath, thumbnailPath, 0, size, formatSize(size))
            }
            is TdApi.MessageDocument -> {
                val document = content.document
                val mediaPath = if (effectiveFileSize(document.document) in 1..MAX_DOWNLOAD_BYTES) copyDownloadedFile(tdClient, document.document) else null
                val thumbnailPath = document.thumbnail?.file?.let { copyDownloadedThumbnail(tdClient, it) }
                val size = mediaPath?.let { File(it).length() } ?: effectiveFileSize(document.document)
                SevenParts("Document: ${document.fileName}", content.caption.text, mediaPath, thumbnailPath, 0, size, formatSize(size))
            }
            else -> SevenParts("Unsupported message", "", null, null, 0, 0, "")
        }
    }

    private suspend fun copyDownloadedFile(tdClient: TdClient, file: TdApi.File): String? {
        return try {
            val downloaded = downloadSemaphore.withPermit {
                withTimeoutOrNull(60_000L) {
                    tdClient.send(TdApi.DownloadFile(file.id, 32, 0, 0, true))
                }
            }
            if (downloaded == null) return null
            val localPath = downloaded.local.path
            if (downloaded.local.isDownloadingCompleted && localPath.isNotBlank()) {
                val copied = copyToVanishMedia(localPath)
                if (copied != null) runCatching { tdClient.send(TdApi.DeleteFile(file.id)) }
                copied
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun copyDownloadedThumbnail(tdClient: TdClient, file: TdApi.File): String? {
        if (effectiveFileSize(file) > MAX_DOWNLOAD_BYTES) return null
        return copyDownloadedFile(tdClient, file)
    }

    private fun copyToVanishMedia(sourcePath: String): String? {
        val source = File(sourcePath)
        if (!source.exists() || !source.isFile) return null
        val mediaDir = File(appContext?.filesDir ?: return null, "vanish_media").apply { mkdirs() }
        val rawExtension = source.extension.lowercase().replace(Regex("[^a-z0-9]"), "")
        val extension = rawExtension.takeIf { it.length in 1..8 }?.let { ".$it" } ?: ""
        val destination = File(mediaDir, "${UUID.randomUUID()}$extension")
        return try {
            source.inputStream().use { input -> destination.outputStream().use { output -> input.copyTo(output) } }
            destination.absolutePath
        } catch (_: Exception) {
            destination.delete()
            null
        }
    }

    private fun effectiveFileSize(file: TdApi.File): Long = if (file.size > 0) file.size else file.expectedSize

    private fun formatSize(bytes: Long): String = when {
        bytes <= 0 -> "Size unavailable"
        bytes >= 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes bytes"
    }

    private suspend fun processDeletedMessages(tdClient: TdClient, update: TdApi.UpdateDeleteMessages) {
        if (nonPrivateChatIds.contains(update.chatId)) return
        val chat = runCatching { tdClient.send(TdApi.GetChat(update.chatId)) }.getOrNull() ?: return
        val privateChat = chat.type as? TdApi.ChatTypePrivate
        if (privateChat == null) {
            nonPrivateChatIds.add(update.chatId)
            return
        }
        val senderName = resolvePrivateChatName(tdClient, privateChat, chat)
        val now = System.currentTimeMillis()
        var deletedContactName = senderName
        var addedEntry = false
        var unknownCount = 0

        update.messageIds.forEach { messageId ->
            val readId = maxOf(
                lastReadInboxMessageIds[update.chatId] ?: 0L,
                chat.lastReadInboxMessageId
            )
            if (_ignoreAlreadyOpened.value && messageId <= readId) return@forEach

            if (outgoingMessageIds.contains(messageId)) return@forEach
            val key = cachedKey(update.chatId, messageId)
            deletedWhileDownloading[key] = true
            if (!inFlightCaches.contains(key)) deletedWhileDownloading.remove(key)
            val cached = synchronized(cachedUnreadMessages) {
                cachedUnreadMessages.remove(key)
            }
            if (cached == null && !deletedWhileDownloading.containsKey(key)) { unknownCount++; return@forEach }
            if (cached != null) {
                val entry = DeletedMessageEntry(
                    chatId = update.chatId,
                    messageId = messageId,
                    senderName = cached.senderName,
                    sentTimestamp = cached.sentTimestamp,
                    deletedTimestamp = now,
                    contentType = cached.contentType,
                    mediaKind = cached.mediaKind,
                    text = cached.text,
                    mediaPath = cached.mediaPath,
                    thumbnailPath = cached.thumbnailPath,
                    durationSeconds = cached.durationSeconds,
                    mediaSizeBytes = cached.mediaSizeBytes,
                    mediaLabel = cached.mediaLabel
                )
                deletedContactName = cached.senderName
                addDeletedMessage(entry)
                addedEntry = true
            } else {
                val entry = DeletedMessageEntry(
                    chatId = update.chatId,
                    messageId = messageId,
                    senderName = senderName,
                    sentTimestamp = 0L,
                    deletedTimestamp = now,
                    contentType = "Unavailable",
                    mediaKind = MediaKind.UNAVAILABLE,
                    text = "A message was deleted (direction and content unknown)",
                    mediaPath = null,
                    thumbnailPath = null,
                    durationSeconds = 0,
                    mediaSizeBytes = 0,
                    mediaLabel = ""
                )
                addDeletedMessage(entry)
                addedEntry = true
            }
        }

        saveCachedUnreadMessages()
        if (unknownCount > 0) {
            val summary = if (unknownCount == 1) "A message was deleted (direction and content unknown)"
                else "$unknownCount messages were deleted (direction and content unknown)"
            addDeletedMessage(
                DeletedMessageEntry(
                    chatId = update.chatId,
                    messageId = 0L,
                    senderName = senderName,
                    sentTimestamp = 0L,
                    deletedTimestamp = now,
                    contentType = "Unavailable",
                    mediaKind = MediaKind.UNAVAILABLE,
                    text = summary
                )
            )
            addedEntry = true
        }
        if (addedEntry) postDeletedNotification(deletedContactName, now)
    }

    private suspend fun processTyping(chatId: Long, messageVersion: Long) {
        val tdClient = client ?: return
        val chat = runCatching { tdClient.send(TdApi.GetChat(chatId)) }.getOrNull() ?: return
        val privateChat = chat.type as? TdApi.ChatTypePrivate
        if (privateChat == null) {
            nonPrivateChatIds.add(chatId)
            return
        }
        if (privateChat.userId == currentUserId) return
        val user = runCatching { tdClient.send(TdApi.GetUser(privateChat.userId)) }.getOrNull()
        val name = listOfNotNull(user?.firstName, user?.lastName)
            .joinToString(" ")
            .ifBlank { chat.title.ifBlank { "Telegram contact" } }

        synchronized(pendingAlerts) {
            if ((incomingMessageVersions[chatId] ?: 0L) != messageVersion) return
            val previous = pendingAlerts.remove(chatId)
            previous?.job?.cancel()
            val startedAt = previous?.startedAt ?: System.currentTimeMillis()
            val token = UUID.randomUUID().toString()
            val job = engineScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                delay(_delaySeconds.value * 1000L)
                val expired = synchronized(pendingAlerts) {
                    if (pendingAlerts[chatId]?.token == token) pendingAlerts.remove(chatId) else null
                }
                if (expired != null && _monitoring.value) createAlert(name, startedAt)
            }
            pendingAlerts[chatId] = PendingAlert(token, startedAt, job)
            job.start()
        }
    }

    private fun createAlert(contactName: String, timestamp: Long) {
        _history.update { (listOf(AlertEntry(contactName, timestamp)) + it).take(MAX_HISTORY_ENTRIES) }
        saveHistory(_history.value)
        val context = appContext ?: return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED && android.os.Build.VERSION.SDK_INT >= 33
        ) return

        val openApp = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val message = "$contactName started typing at ${formatTime(timestamp)}, then stopped without sending."
        val publicNotification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("TelVanishLog activity")
            .setContentText("TelVanishLog activity")
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Typing alert")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setAutoCancel(true)
            .setContentIntent(openApp)
            .build()
        val notificationId = (System.nanoTime() and 0x7fffffffL).toInt()
        NotificationManagerCompat.from(context).notify(notificationId, notification)
    }

    fun setMonitoring(enabled: Boolean) {
        _monitoring.value = enabled
        preferences?.edit()?.putBoolean(MONITORING_KEY, enabled)?.apply()
        if (!enabled) synchronized(pendingAlerts) {
            pendingAlerts.values.forEach { it.job.cancel() }
            pendingAlerts.clear()
        }
    }

    fun setDelaySeconds(seconds: Int) {
        val value = seconds.coerceIn(10, 60)
        _delaySeconds.value = value
        preferences?.edit()?.putInt(DELAY_KEY, value)?.apply()
    }

    fun clearHistory() {
        _history.update { emptyList() }
        preferences?.edit()?.remove(HISTORY_KEY)?.apply()
    }

    fun setIgnoreAlreadyOpened(enabled: Boolean) {
        _ignoreAlreadyOpened.value = enabled
        preferences?.edit()?.putBoolean(IGNORE_OPENED_KEY, enabled)?.apply()
        if (enabled) {
            val ids = lastReadInboxMessageIds.toMap()
            ids.forEach { (chatId, messageId) -> evictOpenedUnreadCache(chatId, messageId) }
        }
    }

    fun clearDeletedMessages() {
        val removed = _deletedMessages.value
        removed.forEach { entry ->
            entry.mediaPath?.let { deleteMediaFile(it) }
            entry.thumbnailPath?.let { deleteMediaFile(it) }
        }
        _deletedMessages.update { emptyList() }
        preferences?.edit()?.remove(DELETED_HISTORY_KEY)?.apply()
    }

    fun stopDetection() {
        synchronized(pendingAlerts) {
            pendingAlerts.values.forEach { it.job.cancel() }
            pendingAlerts.clear()
        }
        incomingMessageVersions.clear()
    }

    suspend fun submitPhoneNumber(phoneNumber: String) = sendAuthRequest {
        TdApi.SetAuthenticationPhoneNumber(phoneNumber.trim(), null)
    }

    suspend fun submitCode(code: String) = sendAuthRequest { TdApi.CheckAuthenticationCode(code.trim()) }

    suspend fun submitPassword(password: String) = sendAuthRequest {
        TdApi.CheckAuthenticationPassword(password)
    }

    suspend fun logOut() {
        recreateOnClose = true
        sendAuthRequest { TdApi.LogOut() }
        if (_error.value != null) {
            recreateOnClose = false
        }
    }

    private suspend fun sendAuthRequest(request: () -> TdApi.Function<TdApi.Ok>) {
        _error.value = null
        runCatching { client?.send(request()) ?: error("Telegram is not initialized yet.") }
            .onFailure { _error.value = it.message ?: "Telegram request failed." }
    }

    private fun loadHistory(): List<AlertEntry> = runCatching {
        val rawHistory = preferences?.getString(HISTORY_KEY, null) ?: return emptyList()
        val array = JSONArray(rawHistory)
        List(array.length()) { index ->
            val item = array.getJSONObject(index)
            AlertEntry(item.getString("contact"), item.getLong("timestamp"))
        }
    }.getOrDefault(emptyList())

    private fun saveHistory(entries: List<AlertEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().put("contact", entry.contactName).put("timestamp", entry.timestamp))
        }
        preferences?.edit()?.putString(HISTORY_KEY, array.toString())?.apply()
    }

    private fun cachedKey(chatId: Long, messageId: Long): String = "$chatId:$messageId"

    private fun loadDeletedMessages() {
        val prefs = preferences ?: return
        runCatching {
            val raw = prefs.getString(DELETED_HISTORY_KEY, null) ?: return@runCatching
            val array = JSONArray(raw)
            val entries = List(array.length()) { index ->
                DeletedMessageEntry.fromJson(array.getJSONObject(index))
            }.take(100)
            _deletedMessages.update { entries }
        }.onFailure { prefs.edit().remove(DELETED_HISTORY_KEY).apply() }
    }

    private fun saveDeletedMessages() {
        val array = JSONArray()
        _deletedMessages.value.forEach { array.put(it.toJson()) }
        preferences?.edit()?.putString(DELETED_HISTORY_KEY, array.toString())?.apply()
    }

    private fun addDeletedMessage(entry: DeletedMessageEntry) {
        var removed: List<DeletedMessageEntry> = emptyList()
        _deletedMessages.update { currentList ->
            val next = (listOf(entry) + currentList).take(100)
            removed = currentList.filterNot { it in next }
            next
        }
        removed.forEach { removedEntry ->
            removedEntry.mediaPath?.let { deleteMediaFile(it) }
            removedEntry.thumbnailPath?.let { deleteMediaFile(it) }
        }
        saveDeletedMessages()
        enforceDeletedMediaCap()
    }

    @Suppress("unused")
    private fun addDeletedMessageOld(entry: DeletedMessageEntry) {
        var evicted: List<DeletedMessageEntry>
        val removed = synchronized(this) {
            val current = _deletedMessages.value
            evicted = (listOf(entry) + current).take(100)
            val removedEntries = current.filterNot { it in evicted }
            _deletedMessages.update { evicted }
            removedEntries
        }
        removed.forEach { removedEntry ->
            removedEntry.mediaPath?.let { deleteMediaFile(it) }
            removedEntry.thumbnailPath?.let { deleteMediaFile(it) }
        }
        saveDeletedMessages()
        enforceDeletedMediaCap()
    }


    private fun loadCachedUnreadMessages() {
        val prefs = preferences ?: return
        runCatching {
            val raw = prefs.getString(CACHED_MESSAGES_KEY, null) ?: return@runCatching
            val array = JSONArray(raw)
            synchronized(cachedUnreadMessages) {
            cachedUnreadMessages.clear()
            for (index in 0 until array.length()) {
                val entry = CachedUnreadMessage.fromJson(array.getJSONObject(index))
                cachedUnreadMessages[cachedKey(entry.chatId, entry.messageId)] = entry
            }
            enforceCacheBounds()
            }
        }.onFailure { prefs.edit().remove(CACHED_MESSAGES_KEY).apply() }
    }

    private fun saveCachedUnreadMessages() {
        val array = JSONArray()
        synchronized(cachedUnreadMessages) {
            cachedUnreadMessages.values.sortedByDescending { it.sentTimestamp }.forEach { array.put(it.toJson()) }
        }
        preferences?.edit()?.putString(CACHED_MESSAGES_KEY, array.toString())?.apply()
    }

    private fun loadLastReadInboxIds() {
        val prefs = preferences ?: return
        runCatching {
            val raw = prefs.getString(LAST_READ_KEY, null) ?: return@runCatching
            val array = JSONObject(raw)
            array.keys().forEach { chatId ->
                lastReadInboxMessageIds[chatId.toLongOrNull() ?: return@forEach] = array.optLong(chatId)
            }
        }.onFailure { prefs.edit().remove(LAST_READ_KEY).apply() }
    }

    private fun saveLastReadInboxIds() {
        val json = JSONObject()
        lastReadInboxMessageIds.forEach { (chatId, messageId) -> json.put(chatId.toString(), messageId) }
        preferences?.edit()?.putString(LAST_READ_KEY, json.toString())?.apply()
    }

    private fun evictOpenedUnreadCache(chatId: Long, lastReadMessageId: Long) {
        val removed = synchronized(cachedUnreadMessages) {
            cachedUnreadMessages.entries
                .filter { it.value.chatId == chatId && it.value.messageId <= lastReadMessageId }
                .map { it.key to it.value }
                .onEach { cachedUnreadMessages.remove(it.first) }
        }
        removed.forEach { (_, entry) ->
            entry.mediaPath?.let { deleteMediaFile(it) }
            entry.thumbnailPath?.let { deleteMediaFile(it) }
        }
        saveCachedUnreadMessages()
    }

    private fun enforceCacheBounds() {
        while (cachedUnreadMessages.size > MAX_CACHED_MESSAGES) {
            val oldest = cachedUnreadMessages.values.minByOrNull { it.sentTimestamp } ?: break
            cachedUnreadMessages.remove(cachedKey(oldest.chatId, oldest.messageId))
            oldest.mediaPath?.let { deleteMediaFile(it) }
            oldest.thumbnailPath?.let { deleteMediaFile(it) }
        }
        var totalBytes = cachedUnreadMessages.values.sumOf { entry ->
            listOf(entry.mediaPath, entry.thumbnailPath).filterNotNull().sumOf { path ->
                runCatching { File(path).length() }.getOrDefault(0L)
            }
        }
        val ordered = cachedUnreadMessages.values.sortedBy { it.sentTimestamp }
        for (entry in ordered) {
            if (totalBytes <= MAX_VANISH_MEDIA_BYTES) break
            cachedUnreadMessages.remove(cachedKey(entry.chatId, entry.messageId))
            val size = listOf(entry.mediaPath, entry.thumbnailPath).filterNotNull().sumOf { path ->
                runCatching { File(path).length() }.getOrDefault(0L).also { _ -> }
            }
            entry.mediaPath?.let { deleteMediaFile(it) }
            entry.thumbnailPath?.let { deleteMediaFile(it) }
            totalBytes -= size
        }
    }

    private fun loadOutgoingMessageIds() {
        val prefs = preferences ?: return
        runCatching {
            val raw = prefs.getString(OUTGOING_IDS_KEY, null) ?: return@runCatching
            val array = JSONArray(raw)
            outgoingMessageIds.clear()
            for (index in 0 until array.length()) outgoingMessageIds.add(array.optLong(index))
            while (outgoingMessageIds.size > MAX_OUTGOING_IDS) {
                synchronized(outgoingMessageIds) { outgoingMessageIds.firstOrNull()?.let { outgoingMessageIds.remove(it) } }
            }
        }.onFailure { prefs.edit().remove(OUTGOING_IDS_KEY).apply() }
    }

    private fun addOutgoingMessageId(messageId: Long) {
        if (messageId == 0L) return
        outgoingMessageIds.add(messageId)
        while (outgoingMessageIds.size > MAX_OUTGOING_IDS) {
            synchronized(outgoingMessageIds) { outgoingMessageIds.firstOrNull()?.let { outgoingMessageIds.remove(it) } }
        }
        val array = JSONArray()
        synchronized(outgoingMessageIds) { outgoingMessageIds.forEach { array.put(it) } }
        preferences?.edit()?.putString(OUTGOING_IDS_KEY, array.toString())?.apply()
    }

    private fun wipeV2Data() {
        synchronized(cachedUnreadMessages) { cachedUnreadMessages.clear() }
        _deletedMessages.update { emptyList() }
        lastReadInboxMessageIds.clear()
        outgoingMessageIds.clear()
        deletedWhileDownloading.clear()
        _history.update { emptyList() }
        preferences?.edit()
            ?.remove(DELETED_HISTORY_KEY)
            ?.remove(CACHED_MESSAGES_KEY)
            ?.remove(LAST_READ_KEY)
            ?.remove(OUTGOING_IDS_KEY)
            ?.remove(HISTORY_KEY)
            ?.apply()
        val mediaDir = appContext?.filesDir?.let { File(it, "vanish_media") }
        mediaDir?.listFiles()?.forEach { file -> runCatching { file.deleteRecursively() } }
    }

    private fun cleanupOrphanedVanishMedia() {
        val mediaDir = appContext?.filesDir?.let { File(it, "vanish_media") } ?: return
        if (!mediaDir.exists()) return
        val referenced = mutableSetOf<String>()
        cachedUnreadMessages.values.forEach { entry ->
            entry.mediaPath?.let(referenced::add)
            entry.thumbnailPath?.let(referenced::add)
        }
        _deletedMessages.value.forEach { entry ->
            entry.mediaPath?.let(referenced::add)
            entry.thumbnailPath?.let(referenced::add)
        }
        mediaDir.listFiles()?.forEach { file ->
            if (file.absolutePath !in referenced) runCatching { file.deleteRecursively() }
        }
    }

    private fun enforceDeletedMediaCap() {
        var pathsToDelete: List<String> = emptyList()
        _deletedMessages.update { current ->
            fun sizeOf(e: DeletedMessageEntry): Long =
                listOf(e.mediaPath, e.thumbnailPath).filterNotNull().sumOf { p ->
                    runCatching { File(p).length() }.getOrDefault(0L)
                }
            var total = current.sumOf { sizeOf(it) }
            if (total <= MAX_DELETED_MEDIA_BYTES) {
                pathsToDelete = emptyList()
                current
            } else {
                val paths = mutableListOf<String>()
                val result = current.toMutableList()
                for (entry in current.sortedBy { it.deletedTimestamp }) {
                    if (total <= MAX_DELETED_MEDIA_BYTES) break
                    val size = sizeOf(entry)
                    if (size == 0L) continue
                    entry.mediaPath?.let { paths.add(it) }
                    entry.thumbnailPath?.let { paths.add(it) }
                    val index = result.indexOf(entry)
                    if (index >= 0) {
                        result[index] = entry.copy(
                            mediaPath = null,
                            thumbnailPath = null,
                            mediaLabel = "Media removed (storage limit)"
                        )
                    }
                    total -= size
                }
                pathsToDelete = paths
                result
            }
        }
        pathsToDelete.forEach { deleteMediaFile(it) }
        saveDeletedMessages()
    }

    @Suppress("unused")
    private fun enforceDeletedMediaCapOld() {
        var totalBytes = _deletedMessages.value.sumOf { entry ->
            listOf(entry.mediaPath, entry.thumbnailPath).filterNotNull().sumOf { path ->
                runCatching { File(path).length() }.getOrDefault(0L)
            }
        }
        if (totalBytes <= MAX_DELETED_MEDIA_BYTES) return
        val ordered = _deletedMessages.value.sortedBy { it.deletedTimestamp }
        val remaining = _deletedMessages.value.toMutableList()
        for (entry in ordered) {
            if (totalBytes <= MAX_DELETED_MEDIA_BYTES) break
            val size = listOf(entry.mediaPath, entry.thumbnailPath).filterNotNull().sumOf { path ->
                runCatching { File(path).length() }.getOrDefault(0L)
            }
            entry.mediaPath?.let { deleteMediaFile(it) }
            entry.thumbnailPath?.let { deleteMediaFile(it) }
            remaining.remove(entry)
            totalBytes -= size
        }
        _deletedMessages.update { remaining }
        saveDeletedMessages()
    }

    private fun deleteMediaFile(path: String) {
        runCatching { File(path).takeIf { it.exists() }?.delete() }
    }

    private fun postDeletedNotification(contactName: String, timestamp: Long) {
        val context = appContext ?: return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED && android.os.Build.VERSION.SDK_INT >= 33
        ) return
        val openDeleted = Intent(context, MainActivity::class.java).apply {
            putExtra("open_deleted", true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            2,
            openDeleted,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = "$contactName deleted a message at ${formatTime(timestamp)} — open TelVanishLog to view."
        val publicNotification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("TelVanishLog activity")
            .setContentText("TelVanishLog activity")
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Message deleted")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        val notificationId = (System.nanoTime() and 0x7fffffffL).toInt()
        NotificationManagerCompat.from(context).notify(notificationId, notification)
    }

    fun formatTime(timestamp: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestamp))

    private data class PendingAlert(
        val token: String,
        val startedAt: Long,
        val job: Job
    )
}