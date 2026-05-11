package com.example.signalwire

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.signalwire.ui.theme.SignalWireTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
) {
    val context = LocalContext.current
    val events by eventLog.events.collectAsState(initial = emptyList())
    val token by tokenStore.token.collectAsState(initial = null)
    var permissionGranted by remember { mutableStateOf(checkSmsPermission(context)) }
    var showTestDialog by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> permissionGranted = granted }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionGranted = checkSmsPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("SMS Relay") }) },
        floatingActionButton = {
            if (permissionGranted) {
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
                permissionGranted = permissionGranted,
                token = token,
                onGrant = { permissionLauncher.launch(Manifest.permission.SEND_SMS) },
                onCopyToken = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("FCM token", token ?: ""))
                },
            )
            Text("Recent activity", style = MaterialTheme.typography.titleSmall)
            HistoryList(events = events, modifier = Modifier.weight(1f).fillMaxWidth())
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
}

@Composable
fun StatusCard(
    permissionGranted: Boolean,
    token: String?,
    onGrant: () -> Unit,
    onCopyToken: () -> Unit,
) {
    Card {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (permissionGranted) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("SMS permission granted", Modifier.weight(1f))
                } else {
                    Icon(
                        Icons.Filled.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("SMS permission missing", Modifier.weight(1f))
                    TextButton(onClick = onGrant) { Text("Grant") }
                }
            }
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
        }
    }
}

@Composable
fun HistoryList(events: List<SmsEvent>, modifier: Modifier = Modifier) {
    if (events.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                "No messages yet. Tap \"Test\" below to verify your phone can send SMS.",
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
    val (icon, tint) = statusIcon(event.status)
    Card(onClick = onToggle) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = tint)
                Spacer(Modifier.width(8.dp))
                Text(formatTime(event.timestamp), style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(12.dp))
                Text(
                    event.to,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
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
private fun statusIcon(status: SmsStatus): Pair<ImageVector, Color> = when (status) {
    SmsStatus.SENT -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
    SmsStatus.PENDING -> Icons.Filled.HourglassTop to MaterialTheme.colorScheme.outline
    SmsStatus.RECEIVED -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
    SmsStatus.FAILED,
    SmsStatus.MALFORMED,
    SmsStatus.PERMISSION_DENIED ->
        Icons.Filled.Error to MaterialTheme.colorScheme.error
}

private fun checkSmsPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
        PackageManager.PERMISSION_GRANTED

private fun shortToken(token: String): String =
    if (token.length <= 12) token else "${token.take(4)}…${token.takeLast(4)}"

private fun formatTime(epochMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
