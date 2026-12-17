package com.example.typingalert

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

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingAlerts = ConcurrentHashMap<Long, PendingAlert>()
    private val incomingMessageVersions = ConcurrentHashMap<Long, Long>()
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
        _history.value = loadHistory()
        _monitoring.value = prefs.getBoolean(MONITORING_KEY, true)
        _delaySeconds.value = prefs.getInt(DELAY_KEY, 15).coerceIn(10, 60)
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
                if (!update.message.isOutgoing) {
                    synchronized(pendingAlerts) {
                        val chatId = update.message.chatId
                        incomingMessageVersions[chatId] = (incomingMessageVersions[chatId] ?: 0L) + 1L
                        pendingAlerts.remove(chatId)?.job?.cancel()
                    }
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
            recreateOnClose = false
            app = appContext
            scope = collectorScope
            if (!_hasApiCredentials.value) {
                _authorizationState.value = null
            }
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
        _history.value = (listOf(AlertEntry(contactName, timestamp)) + _history.value)
            .take(MAX_HISTORY_ENTRIES)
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
        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Typing alert")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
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
        _history.value = emptyList()
        preferences?.edit()?.remove(HISTORY_KEY)?.apply()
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

    fun formatTime(timestamp: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestamp))

    private data class PendingAlert(
        val token: String,
        val startedAt: Long,
        val job: Job
    )
}