package com.example.typingalert

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.typingalert.ui.theme.TypingAlertTheme
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startDetectorService() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TelegramClientManager.preload(applicationContext)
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
                TypingAlertScreen()
            }
        }
    }

    private fun startDetectorService() {
        ContextCompat.startForegroundService(this, Intent(this, TypingDetectorService::class.java))
    }
}

@Composable
private fun TypingAlertScreen() {
    val context = LocalContext.current
    val hasApiCredentials by TelegramClientManager.hasApiCredentials.collectAsState()
    val authState by TelegramClientManager.authorizationState.collectAsState()
    val history by TelegramClientManager.history.collectAsState()
    val monitoring by TelegramClientManager.monitoring.collectAsState()
    val delaySeconds by TelegramClientManager.delaySeconds.collectAsState()
    val error by TelegramClientManager.error.collectAsState()
    val scope = rememberCoroutineScope()
    var apiIdInput by rememberSaveable(hasApiCredentials) { mutableStateOf("") }
    var apiHashInput by rememberSaveable(hasApiCredentials) { mutableStateOf("") }
    var authInput by rememberSaveable(authState?.javaClass?.name) { mutableStateOf("") }

    Scaffold { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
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
                    }
                )
            } else {
                when (authState) {
                    is TdApi.AuthorizationStateReady -> {
                        MonitoringControls(
                            monitoring = monitoring,
                            delaySeconds = delaySeconds,
                            onMonitoringChange = TelegramClientManager::setMonitoring,
                            onDelayChange = TelegramClientManager::setDelaySeconds,
                            onLogout = { scope.launch { TelegramClientManager.logOut() } }
                        )
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Alert history", style = MaterialTheme.typography.titleLarge)
                            if (history.isNotEmpty()) {
                                OutlinedButton(onClick = TelegramClientManager::clearHistory) {
                                    Text("Clear history")
                                }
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

                    is TdApi.AuthorizationStateWaitPhoneNumber -> AuthForm(
                        title = "Connect Telegram",
                        message = "Enter the phone number associated with your account.",
                        value = authInput,
                        label = "Phone number",
                        keyboardType = KeyboardType.Phone,
                        onValueChange = { authInput = it },
                        onSubmit = { scope.launch { TelegramClientManager.submitPhoneNumber(authInput) } }
                    )

                    is TdApi.AuthorizationStateWaitCode -> AuthForm(
                        title = "Verification code",
                        message = "Enter the code Telegram sent you.",
                        value = authInput,
                        label = "Code",
                        keyboardType = KeyboardType.Number,
                        onValueChange = { authInput = it },
                        onSubmit = { scope.launch { TelegramClientManager.submitCode(authInput) } }
                    )

                    is TdApi.AuthorizationStateWaitPassword -> AuthForm(
                        title = "Two-step verification",
                        message = "Enter your Telegram 2FA password.",
                        value = authInput,
                        label = "Password",
                        keyboardType = KeyboardType.Password,
                        password = true,
                        onValueChange = { authInput = it },
                        onSubmit = { scope.launch { TelegramClientManager.submitPassword(authInput) } }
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
        }
    }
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