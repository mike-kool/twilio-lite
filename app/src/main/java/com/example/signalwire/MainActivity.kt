package com.example.signalwire

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallReceived
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.signalwire.ui.theme.SignalWireTheme
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class RelayTab { SENT, RECEIVED }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = applicationContext as SmsApp
        setContent {
            SignalWireTheme {
                SmsRelayScreen(
                    eventLog = app.eventLog,
                    tokenStore = app.tokenStore,
                    smsSender = app.smsSender,
                    configStore = app.relayConfig,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmsRelayScreen(
    eventLog: EventLogStore,
    tokenStore: TokenStore,
    smsSender: SmsSender,
    configStore: RelayConfigStore,
) {
    val context = LocalContext.current
    val events by eventLog.events.collectAsState(initial = emptyList())
    val totals by eventLog.totals.collectAsState(initial = RelayTotals())
    val token by tokenStore.token.collectAsState(initial = null)
    var sendPermissionGranted by remember {
        mutableStateOf(checkPermission(context, Manifest.permission.SEND_SMS))
    }
    var receivePermissionGranted by remember {
        mutableStateOf(checkPermission(context, Manifest.permission.RECEIVE_SMS))
    }
    var showTestDialog by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(RelayTab.SENT) }
    var menuExpanded by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    // Saveable: the soft keyboard can trigger a config change, and plain
    // remember would close the panel and discard what was being typed.
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val relayConfig by configStore.config.collectAsState(
        initial = RelayConfig(BuildConfig.RELAY_INBOUND_URL, BuildConfig.RELAY_SECRET),
    )
    val coroutineScope = rememberCoroutineScope()

    val sendPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> sendPermissionGranted = granted }

    val receivePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> receivePermissionGranted = granted }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                sendPermissionGranted = checkPermission(context, Manifest.permission.SEND_SMS)
                receivePermissionGranted = checkPermission(context, Manifest.permission.RECEIVE_SMS)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val filteredEvents = remember(events, selectedTab) {
        val wanted = when (selectedTab) {
            RelayTab.SENT -> SmsDirection.OUTBOUND
            RelayTab.RECEIVED -> SmsDirection.INBOUND
        }
        events.filter { it.direction == wanted }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("SMS Relay") },
                actions = {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (showSettings) "Back to messages" else "Relay settings") },
                            onClick = {
                                menuExpanded = false
                                showSettings = !showSettings
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Clear history") },
                            enabled = events.isNotEmpty(),
                            onClick = {
                                menuExpanded = false
                                showClearConfirm = true
                            },
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            if (sendPermissionGranted && selectedTab == RelayTab.SENT) {
                ExtendedFloatingActionButton(
                    onClick = { showTestDialog = true },
                    icon = { Icon(Icons.Filled.Send, contentDescription = null) },
                    text = { Text("Test") },
                )
            }
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusCard(
                sendPermissionGranted = sendPermissionGranted,
                receivePermissionGranted = receivePermissionGranted,
                token = token,
                totals = totals,
                onGrantSend = { sendPermissionLauncher.launch(Manifest.permission.SEND_SMS) },
                onGrantReceive = { receivePermissionLauncher.launch(Manifest.permission.RECEIVE_SMS) },
                onCopyToken = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("FCM token", token ?: ""))
                },
            )
            if (showSettings) {
                RelaySettingsPanel(
                    config = relayConfig,
                    onSave = { url, secret ->
                        coroutineScope.launch { configStore.set(url, secret) }
                        showSettings = false
                    },
                    onCancel = { showSettings = false },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            } else {
                RelayTabs(selectedTab = selectedTab, onTabSelected = { selectedTab = it })
                HistoryList(
                    events = filteredEvents,
                    tab = selectedTab,
                    receivePermissionGranted = receivePermissionGranted,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }

    if (showTestDialog) {
        TestSendDialog(
            onSend = { to, body ->
                smsSender.send(to, body)
                showTestDialog = false
            },
            onDismiss = { showTestDialog = false },
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Delete ${events.size} messages?") },
            text = { Text("This clears Sent and Received history on the phone. The action cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    coroutineScope.launch { eventLog.clear() }
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
fun StatusCard(
    sendPermissionGranted: Boolean,
    receivePermissionGranted: Boolean,
    token: String?,
    totals: RelayTotals,
    onGrantSend: () -> Unit,
    onGrantReceive: () -> Unit,
    onCopyToken: () -> Unit,
) {
    Card {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PermissionRow(
                granted = sendPermissionGranted,
                grantedLabel = "Send SMS permission granted",
                missingLabel = "Send SMS permission missing",
                onGrant = onGrantSend,
            )
            PermissionRow(
                granted = receivePermissionGranted,
                grantedLabel = "Receive SMS permission granted",
                missingLabel = "Receive SMS permission missing",
                onGrant = onGrantReceive,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (token != null) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("FCM token  ${shortToken(token)}", Modifier.weight(1f))
                    IconButton(onClick = onCopyToken) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy token")
                    }
                } else {
                    Icon(
                        Icons.Filled.HourglassTop,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("FCM token loading…")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Send,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "${totals.sent} sent · ${totals.failed} failed all time",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                "Messages are kept for 7 days; totals above are not reset.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

@Composable
private fun PermissionRow(
    granted: Boolean,
    grantedLabel: String,
    missingLabel: String,
    onGrant: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (granted) {
            Icon(
                Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(8.dp))
            Text(grantedLabel, Modifier.weight(1f))
        } else {
            Icon(
                Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.width(8.dp))
            Text(missingLabel, Modifier.weight(1f))
            TextButton(onClick = onGrant) { Text("Grant") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelayTabs(selectedTab: RelayTab, onTabSelected: (RelayTab) -> Unit) {
    TabRow(selectedTabIndex = selectedTab.ordinal) {
        Tab(
            selected = selectedTab == RelayTab.SENT,
            onClick = { onTabSelected(RelayTab.SENT) },
            text = { Text("Sent") },
        )
        Tab(
            selected = selectedTab == RelayTab.RECEIVED,
            onClick = { onTabSelected(RelayTab.RECEIVED) },
            text = { Text("Received") },
        )
    }
}

@Composable
fun HistoryList(
    events: List<SmsEvent>,
    tab: RelayTab,
    receivePermissionGranted: Boolean,
    modifier: Modifier = Modifier,
) {
    if (events.isEmpty()) {
        val message = when {
            tab == RelayTab.SENT ->
                "No messages yet. Tap \"Test\" below to verify your phone can send SMS."
            tab == RelayTab.RECEIVED && !receivePermissionGranted ->
                "Grant Receive SMS permission to see inbound messages."
            else -> "No inbound messages yet."
        }
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.outline,
            )
        }
        return
    }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(events.asReversed(), key = { it.id }) { event ->
            EventRow(
                event = event,
                expanded = expanded[event.id] == true,
                onToggle = { expanded[event.id] = !(expanded[event.id] == true) },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventRow(event: SmsEvent, expanded: Boolean, onToggle: () -> Unit) {
    val (icon, tint) = statusIcon(event.direction, event.status)
    Card(onClick = onToggle) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = tint)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(event.to, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        formatTime(event.timestamp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                event.body,
                style = MaterialTheme.typography.bodySmall,
                maxLines = if (expanded) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (expanded && event.error != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Error: ${event.error}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * Inline settings view rather than an overlay: the endpoint and secret are
 * long strings that want room, and editing them shouldn't cover the log.
 */
@Composable
fun RelaySettingsPanel(
    config: RelayConfig,
    onSave: (String, String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var url by rememberSaveable(config) { mutableStateOf(config.inboundUrl) }
    var secret by rememberSaveable(config) { mutableStateOf(config.secret) }
    var secretVisible by rememberSaveable { mutableStateOf(false) }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Relay settings", style = MaterialTheme.typography.titleMedium)
        Text(
            "Where received messages are forwarded. Saved on this device and " +
                "kept across restarts — no reinstall needed to change them.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("Inbound webhook URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = secret,
            onValueChange = { secret = it },
            label = { Text("Shared secret (X-Relay-Secret)") },
            singleLine = true,
            visualTransformation = if (secretVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(onClick = { secretVisible = !secretVisible }) {
                    Icon(
                        if (secretVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (secretVisible) "Hide secret" else "Show secret",
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "Currently in use: ${maskSecret(config.secret)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            TextButton(
                onClick = { onSave(url, secret) },
                enabled = url.isNotBlank() && secret.isNotBlank(),
            ) { Text("Save") }
        }
    }
}

@Composable
fun TestSendDialog(onSend: (String, String) -> Unit, onDismiss: () -> Unit) {
    var to by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Test send") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = to,
                    onValueChange = { to = it },
                    label = { Text("To (e.g. +15551234567)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text("Body") },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSend(to, body) },
                enabled = to.isNotBlank() && body.isNotBlank(),
            ) { Text("Send") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun statusIcon(
    direction: SmsDirection,
    status: SmsStatus,
): Pair<ImageVector, Color> = when {
    direction == SmsDirection.INBOUND ->
        Icons.Filled.CallReceived to MaterialTheme.colorScheme.primary
    status == SmsStatus.SENT ->
        Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
    status == SmsStatus.PENDING ->
        Icons.Filled.HourglassTop to MaterialTheme.colorScheme.outline
    else ->
        Icons.Filled.Error to MaterialTheme.colorScheme.error
}

private fun checkPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) ==
        PackageManager.PERMISSION_GRANTED

private fun shortToken(token: String): String =
    if (token.length <= 12) token else "${token.take(4)}…${token.takeLast(4)}"

/**
 * Full date and time, e.g. "Fri, Aug 7, 4:32 PM". Built from a skeleton so the
 * device's locale decides field order and 12- vs 24-hour clock, rather than
 * hard-coding a US shape.
 */
private fun formatTime(epochMs: Long): String {
    val locale = Locale.getDefault()
    val pattern = DateFormat.getBestDateTimePattern(locale, "EEEMMMdjmm")
    return SimpleDateFormat(pattern, locale).format(Date(epochMs))
}
