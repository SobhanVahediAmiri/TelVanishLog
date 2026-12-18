package com.example.typingalert

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.content.ClipData
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import java.io.File
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.typingalert.ui.theme.TypingAlertTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import kotlin.math.roundToInt
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import android.content.ActivityNotFoundException

class MainActivity : ComponentActivity() {
    private val openDeletedTab = MutableStateFlow(false)
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startDetectorService() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TelegramClientManager.preload(applicationContext)
        setIntent(intent)
        if (savedInstanceState == null) {
            openDeletedTab.value = intent?.getBooleanExtra("open_deleted", false) == true
            if (openDeletedTab.value) intent.removeExtra("open_deleted")
        } else {
            openDeletedTab.value = false
        }
        setContent {
            TypingAlertTheme {
                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        startDetectorService()
                    }
                }
                TypingAlertScreen(openDeletedTab)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openDeletedTab.value = intent.getBooleanExtra("open_deleted", false)
        if (intent.getBooleanExtra("open_deleted", false)) {
            intent.removeExtra("open_deleted")
        }
    }

    private fun startDetectorService() {
        ContextCompat.startForegroundService(this, Intent(this, TypingDetectorService::class.java))
    }
}

@Composable
private fun TypingAlertScreen(openDeletedTab: MutableStateFlow<Boolean>) {
    val context = LocalContext.current
    val hasApiCredentials by TelegramClientManager.hasApiCredentials.collectAsState()
    val authState by TelegramClientManager.authorizationState.collectAsState()
    val history by TelegramClientManager.history.collectAsState()
    val monitoring by TelegramClientManager.monitoring.collectAsState()
    val delaySeconds by TelegramClientManager.delaySeconds.collectAsState()
    val error by TelegramClientManager.error.collectAsState()
    val deletedMessages by TelegramClientManager.deletedMessages.collectAsState()
    val ignoreAlreadyOpened by TelegramClientManager.ignoreAlreadyOpened.collectAsState()
    val deletedRequested by openDeletedTab.collectAsState()
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(deletedRequested) {
        if (deletedRequested) {
            selectedTab = 1
            openDeletedTab.value = false
        }
    }
    val scope = rememberCoroutineScope()
    var apiIdInput by remember(hasApiCredentials) { mutableStateOf("") }
    var apiHashInput by remember(hasApiCredentials) { mutableStateOf("") }
    var authInput by remember(authState?.javaClass?.name) { mutableStateOf("") }

    Scaffold { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("TelVanishLog", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text(
                    "Private chat activity alerts",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (!hasApiCredentials) {
                ApiCredentialsForm(
                    apiId = apiIdInput,
                    apiHash = apiHashInput,
                    onApiIdChange = { apiIdInput = it },
                    onApiHashChange = { apiHashInput = it },
                    onSubmit = {
                        TelegramClientManager.submitApiCredentials(context, apiIdInput, apiHashInput)
                        apiHashInput = ""
                    }
                )
            } else {
                when (authState) {
                    is TdApi.AuthorizationStateReady -> {
                        TabRow(selectedTabIndex = selectedTab) {
                            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Typing") })
                            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Deleted") })
                        }
                        if (selectedTab == 0) {
                            TypingTab(
                                modifier = Modifier.weight(1f),
                                monitoring = monitoring,
                                delaySeconds = delaySeconds,
                                history = history,
                                onMonitoringChange = TelegramClientManager::setMonitoring,
                                onDelayChange = TelegramClientManager::setDelaySeconds,
                                onLogout = { scope.launch { TelegramClientManager.logOut() } }
                            )
                        } else {
                            DeletedTab(
                                modifier = Modifier.weight(1f),
                                entries = deletedMessages,
                                ignoreAlreadyOpened = ignoreAlreadyOpened,
                                onIgnoreChange = TelegramClientManager::setIgnoreAlreadyOpened,
                                onClear = TelegramClientManager::clearDeletedMessages
                            )
                        }
                    }

                    is TdApi.AuthorizationStateWaitPhoneNumber -> AuthForm(
                        title = "Connect Telegram",
                        message = "Enter the phone number associated with your account.",
                        value = authInput,
                        label = "Phone number",
                        keyboardType = KeyboardType.Phone,
                        onValueChange = { authInput = it },
                        onSubmit = {
                            val typed = authInput; scope.launch { TelegramClientManager.submitPhoneNumber(typed) }
                            authInput = ""
                        }
                    )

                    is TdApi.AuthorizationStateWaitCode -> AuthForm(
                        title = "Verification code",
                        message = "Enter the code Telegram sent you.",
                        value = authInput,
                        label = "Code",
                        keyboardType = KeyboardType.Number,
                        onValueChange = { authInput = it },
                        onSubmit = {
                            val typed = authInput; scope.launch { TelegramClientManager.submitCode(typed) }
                            authInput = ""
                        }
                    )

                    is TdApi.AuthorizationStateWaitPassword -> AuthForm(
                        title = "Two-step verification",
                        message = "Enter your Telegram 2FA password.",
                        value = authInput,
                        label = "Password",
                        keyboardType = KeyboardType.Password,
                        password = true,
                        onValueChange = { authInput = it },
                        onSubmit = {
                            val typed = authInput; scope.launch { TelegramClientManager.submitPassword(typed) }
                            authInput = ""
                        }
                    )

                    is TdApi.AuthorizationStateWaitTdlibParameters -> AuthStatus("Preparing secure Telegram storage...")
                    null -> AuthStatus("Starting Telegram connection...")
                    else -> AuthStatus(
                        "Telegram authorization: ${authState?.javaClass?.simpleName?.removePrefix("AuthorizationState") ?: "Connecting"}"
                    )
                }

                if (authState !is TdApi.AuthorizationStateReady) {
                    OutlinedButton(onClick = { scope.launch { TelegramClientManager.clearApiCredentials() } }) {
                        Text("Change API credentials")
                    }
                }
            }

            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text(
                "TelVanishLog v2.0 • Made by Sobhan Vahedi",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TypingTab(
    modifier: Modifier = Modifier,
    monitoring: Boolean,
    delaySeconds: Int,
    history: List<AlertEntry>,
    onMonitoringChange: (Boolean) -> Unit,
    onDelayChange: (Int) -> Unit,
    onLogout: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        MonitoringControls(
            monitoring = monitoring,
            delaySeconds = delaySeconds,
            onMonitoringChange = onMonitoringChange,
            onDelayChange = onDelayChange,
            onLogout = onLogout
        )
        HorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Alert history", style = MaterialTheme.typography.titleLarge)
            if (history.isNotEmpty()) {
                OutlinedButton(onClick = TelegramClientManager::clearHistory) { Text("Clear history") }
            }
        }
        if (history.isEmpty()) {
            Text("No alerts yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            history.forEachIndexed { index, entry ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(entry.contactName, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Started typing at ${TelegramClientManager.formatTime(entry.timestamp)}, then stopped without sending.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (index != history.lastIndex) HorizontalDivider()
            }
        }
    }
}

@Composable
private fun DeletedTab(
    modifier: Modifier = Modifier,
    entries: List<DeletedMessageEntry>,
    ignoreAlreadyOpened: Boolean,
    onIgnoreChange: (Boolean) -> Unit,
    onClear: () -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var currentlyPlayingPath by remember { mutableStateOf<String?>(null) }
    var isPlaying by remember { mutableStateOf(false) }

    fun releasePlayer() {
        player?.runCatching { stop() }
        player?.release()
        player = null
        currentlyPlayingPath = null
        isPlaying = false
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                player?.pause()
                isPlaying = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            releasePlayer()
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Ignore already-opened messages", style = MaterialTheme.typography.titleMedium)
            Switch(checked = ignoreAlreadyOpened, onCheckedChange = onIgnoreChange)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Deleted messages", style = MaterialTheme.typography.titleLarge)
            if (entries.isNotEmpty()) {
                OutlinedButton(onClick = onClear) { Text("Clear deleted") }
            }
        }
        if (entries.isEmpty()) {
            Text("No deleted messages yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                itemsIndexed(entries) { index, entry ->
                    DeletedMessageCard(
                        entry = entry,
                        currentlyPlayingPath = currentlyPlayingPath,
                        isPlaying = isPlaying,
                        onTogglePlayback = { path ->
                            if (currentlyPlayingPath == path && isPlaying) {
                                player?.pause()
                                isPlaying = false
                            } else {
                                if (currentlyPlayingPath != path) {
                                    player?.release()
                                    player = null
                                    val newPlayer = MediaPlayer()
                                    player = newPlayer
                                    currentlyPlayingPath = path
                                    newPlayer.setOnCompletionListener {
                                        isPlaying = false
                                        currentlyPlayingPath = null
                                    }
                                    newPlayer.setOnErrorListener { _, _, _ ->
                                        newPlayer.release()
                                        if (player === newPlayer) player = null
                                        currentlyPlayingPath = null
                                        isPlaying = false
                                        true
                                    }
                                    try {
                                        newPlayer.setDataSource(path)
                                        newPlayer.setOnPreparedListener { prepared ->
                                            prepared.start()
                                            isPlaying = true
                                        }
                                        newPlayer.prepareAsync()
                                    } catch (_: Throwable) {
                                        newPlayer.release()
                                        if (player === newPlayer) player = null
                                        currentlyPlayingPath = null
                                        isPlaying = false
                                    }
                                } else {
                                    try {
                                        player?.start()
                                        isPlaying = true
                                    } catch (_: Throwable) {
                                        releasePlayer()
                                    }
                                }
                            }
                        }
                    )
                    if (index != entries.lastIndex) HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun DeletedMessageCard(
    entry: DeletedMessageEntry,
    currentlyPlayingPath: String?,
    isPlaying: Boolean,
    onTogglePlayback: (String) -> Unit
) {
    val context = LocalContext.current
    val previewPath = when (entry.mediaKind) {
        MediaKind.PHOTO -> entry.mediaPath
        MediaKind.STICKER -> {
            val mediaExtension = entry.mediaPath?.substringAfterLast('.', "")?.lowercase()
            if (mediaExtension == "webp") entry.mediaPath else entry.thumbnailPath
        }
        MediaKind.VIDEO,
        MediaKind.VIDEO_NOTE,
        MediaKind.ANIMATION,
        MediaKind.AUDIO,
        MediaKind.DOCUMENT -> entry.thumbnailPath
        else -> null
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(entry.senderName, fontWeight = FontWeight.SemiBold)
            Text(TelegramClientManager.formatTime(entry.deletedTimestamp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(entry.text.ifBlank { entry.mediaLabel.ifBlank { entry.contentType } })
        Text(entry.contentType, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        if (entry.mediaLabel.isNotBlank()) {
            Text(entry.mediaLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (previewPath != null) {
            val bitmap by produceState<Bitmap?>(null, previewPath) {
                value = withContext(Dispatchers.IO) { decodePreview(previewPath) }
            }
            bitmap?.let { decoded ->
                Image(
                    bitmap = decoded.asImageBitmap(),
                    contentDescription = entry.contentType,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .clickable { openSavedMedia(context, previewPath) },
                    contentScale = ContentScale.Crop
                )
            }
        }

        when (entry.mediaKind) {
            MediaKind.VOICE,
            MediaKind.AUDIO -> {
                entry.mediaPath?.let { path ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { onTogglePlayback(path) }) {
                            Text(if (currentlyPlayingPath == path && isPlaying) "Pause" else "Play")
                        }
                        Text(formatDuration(entry.durationSeconds))
                    }
                }
            }
            MediaKind.PHOTO,
            MediaKind.VIDEO,
            MediaKind.VIDEO_NOTE,
            MediaKind.ANIMATION,
            MediaKind.DOCUMENT -> {
                entry.mediaPath?.let { path ->
                    OutlinedButton(onClick = { openSavedMedia(context, path) }) { Text("Open media") }
                }
            }
            else -> Unit
        }
    }
}

private fun decodePreview(path: String): Bitmap? {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sample = 1
        while (longest / sample > 480) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeFile(path, options)
    } catch (_: Throwable) {
        null
    }
}

private fun openSavedMedia(context: android.content.Context, path: String) {
    val file = File(path)
    if (!file.exists()) return
    val extension = file.extension.lowercase()
    if (extension in setOf("apk", "exe", "dex", "jar", "bat", "sh")) {
        Toast.makeText(context, "This file type cannot be opened", Toast.LENGTH_SHORT).show()
        return
    }
    val uri: Uri = runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }.getOrNull() ?: return
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "*/*"
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newRawUri(file.name, uri)
    }
    try {
        context.startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        Toast.makeText(context, "No app available to open this media", Toast.LENGTH_SHORT).show()
    }
}

private fun formatDuration(seconds: Int): String {
    val minutes = seconds / 60
    val remainder = seconds % 60
    return "$minutes:${remainder.toString().padStart(2, '0')}"
}

@Composable
private fun ApiCredentialsForm(
    apiId: String,
    apiHash: String,
    onApiIdChange: (String) -> Unit,
    onApiHashChange: (String) -> Unit,
    onSubmit: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Telegram API setup", style = MaterialTheme.typography.titleLarge)
        Text(
            "Get your own free API ID and API Hash at my.telegram.org under \"API development tools\". They stay stored only on your device.",
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = apiId,
            onValueChange = onApiIdChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("API ID") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        OutlinedTextField(
            value = apiHash,
            onValueChange = onApiHashChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("API Hash") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii)
        )
        Button(
            onClick = onSubmit,
            enabled = apiId.isNotBlank() && apiHash.isNotBlank()
        ) {
            Text("Continue")
        }
    }
}

@Composable
private fun MonitoringControls(
    monitoring: Boolean,
    delaySeconds: Int,
    onMonitoringChange: (Boolean) -> Unit,
    onDelayChange: (Int) -> Unit,
    onLogout: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Monitoring", style = MaterialTheme.typography.titleMedium)
                Text(if (monitoring) "Active" else "Paused", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = monitoring, onCheckedChange = onMonitoringChange)
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Stop detection after")
                Text("$delaySeconds sec", fontWeight = FontWeight.SemiBold)
            }
            Slider(
                value = delaySeconds.toFloat(),
                onValueChange = { onDelayChange(it.roundToInt()) },
                valueRange = 10f..60f,
                steps = 9
            )
        }
        OutlinedButton(onClick = onLogout) { Text("Log out") }
    }
}

@Composable
private fun AuthForm(
    title: String,
    message: String,
    value: String,
    label: String,
    keyboardType: KeyboardType,
    password: Boolean = false,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(label) },
            singleLine = true,
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType)
        )
        Button(onClick = onSubmit, enabled = value.isNotBlank()) { Text("Continue") }
    }
}

@Composable
private fun AuthStatus(message: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Telegram", style = MaterialTheme.typography.titleLarge)
        Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}