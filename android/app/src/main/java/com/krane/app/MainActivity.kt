package com.krane.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/*
 * Krane for Android.
 * One colour scale (near-black to off-white), no accent colour, and the same
 * greys as the Windows app so the two feel like one product.
 * Everything except MainActivity is private to this file.
 */

private object K {
    val Bg = Color(0xFF080808)
    val Card = Color(0xFF141414)
    val Hover = Color(0xFF1C1C1C)
    val Line = Color(0xFF262626)
    val White = Color(0xFFF2F2F2)
    val Grey = Color(0xFF858585)
    val Muted = Color(0xFF686868)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = K.White,
                    onPrimary = K.Bg,
                    background = K.Bg,
                    onBackground = K.White,
                    surface = K.Bg,
                    onSurface = K.White,
                    outline = K.Line
                )
            ) {
                KraneApp()
            }
        }
    }
}

private data class Tab(val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("Home", Icons.Filled.Home),
    Tab("Clipboard", Icons.AutoMirrored.Filled.List),
    Tab("Files", Icons.Filled.Share),
    Tab("Friends", Icons.Filled.Person)
)

private const val KEY_SERVER = "server"
private const val KEY_DEVICE = "device"

private fun defaultServerUrl(): String {
    val fingerprint = Build.FINGERPRINT.orEmpty()
    val model = Build.MODEL.orEmpty()
    val emulator = fingerprint.startsWith("generic") ||
        fingerprint.contains("emulator", ignoreCase = true) ||
        model.contains("Emulator", ignoreCase = true) ||
        model.contains("Android SDK built for", ignoreCase = true)
    return if (emulator) "ws://10.0.2.2:5210" else ""
}

@Composable
private fun KraneApp() {
    var tab by rememberSaveable { mutableIntStateOf(0) }

    val context = LocalContext.current
    val clipboard = remember {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }
    val settings = remember { context.getSharedPreferences("krane_settings", Context.MODE_PRIVATE) }
    val relay = remember { RelayClient() }
    val transferManager = remember { FileTransferManager(context) }
    val account = remember { AccountStore(context) }
    val transfers = remember { mutableStateListOf<TransferRow>() }

    var connected by rememberSaveable { mutableStateOf(false) }
    var room by rememberSaveable { mutableStateOf("") }
    var serverUrl by rememberSaveable {
        mutableStateOf(settings.getString(KEY_SERVER, null) ?: defaultServerUrl())
    }
    var text by rememberSaveable { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var friends by remember { mutableStateOf(FriendsSnapshot()) }
    var showConnect by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        relay.onConnected = {
            connected = it
            if (!it) {
                transferManager.abortAll("Connection lost.")
                friends = friends.copy(
                    friends = friends.friends.map { friend -> friend.copy(online = false) },
                    incoming = emptyList()
                )
            }
        }
        relay.onStatus = { status = it }
        relay.onClipboard = { incoming, from, direct ->
            text = incoming
            clipboard.setPrimaryClip(ClipData.newPlainText("Krane", incoming))
            status = if (direct) {
                "Received from ${from.ifEmpty { "a friend" }} — copied to this phone's clipboard."
            } else {
                "Received from PC — copied to this phone's clipboard."
            }
        }
        relay.onFriends = { friends = it }
        relay.onFriendRequest = { _, name -> status = "$name wants to link with you." }
        relay.onFriendRequested = { _, name -> status = "Friend request sent to $name." }

        transferManager.onUpdate = { update ->
            val row = TransferRow(
                rowId = update.rowId,
                id = update.id,
                name = update.name,
                incoming = update.incoming,
                bytes = update.bytes,
                total = update.total,
                state = update.state,
                channel = update.channel,
                error = update.error
            )
            val index = transfers.indexOfFirst { it.rowId == update.rowId }
            if (index >= 0) transfers[index] = row else transfers.add(row)
        }
        transferManager.onStatus = { status = it }
        transferManager.attach(relay)

        // Reconnect to the last relay on launch so the phone is online for
        // friends right away. The pair code is only needed for a PC room.
        val savedServer = settings.getString(KEY_SERVER, "").orEmpty()
        if (savedServer.isNotBlank()) {
            val device = settings.getString(KEY_DEVICE, "").orEmpty().ifBlank { account.name }
            serverUrl = savedServer
            relay.connect(savedServer, "", device, account.id, account.secret, account.name)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            relay.disconnect()
            transferManager.shutdown()
        }
    }

    Scaffold(
        containerColor = K.Bg,
        bottomBar = {
            Column {
                Hairline()
                NavigationBar(containerColor = K.Bg, tonalElevation = 0.dp) {
                    tabs.forEachIndexed { index, item ->
                        NavigationBarItem(
                            selected = tab == index,
                            onClick = { tab = index },
                            icon = { Icon(item.icon, contentDescription = null) },
                            label = { Text(item.label, fontSize = 12.sp) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = K.White,
                                selectedTextColor = K.White,
                                indicatorColor = K.Hover,
                                unselectedIconColor = K.Grey,
                                unselectedTextColor = K.Grey
                            )
                        )
                    }
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (tab) {
                0 -> HomeScreen(
                    openTab = { tab = it },
                    connected = connected,
                    room = room,
                    serverUrl = serverUrl,
                    account = account,
                    friends = friends,
                    status = status,
                    onConnectClick = { showConnect = true },
                    onDisconnect = {
                        relay.disconnect()
                        status = "Disconnected."
                    }
                )

                1 -> ClipboardScreen(
                    relay = relay,
                    connected = connected,
                    room = room,
                    text = text,
                    onTextChange = { text = it },
                    status = status,
                    onStatusChange = { status = it },
                    friends = friends
                )

                2 -> FilesScreen(
                    connected = connected,
                    status = status,
                    friends = friends.friends,
                    transfers = transfers,
                    onConnectClick = { showConnect = true },
                    onSend = { uris, to, platform ->
                        if (to == null && room.isEmpty()) {
                            status = "No PC room joined. Connect with the pair code from the desktop app, or pick a friend."
                        } else {
                            transferManager.sendFiles(relay, uris, to, platform)
                        }
                    }
                )
                else -> FriendsScreen(
                    relay = relay,
                    connected = connected,
                    serverUrl = serverUrl,
                    status = status,
                    account = account,
                    friends = friends,
                    onConnectClick = { showConnect = true },
                    onSendFiles = { uris, friend ->
                        transferManager.sendFiles(relay, uris, friend.id, friend.platform)
                    },
                    onSendText = { friend ->
                        if (text.isBlank()) {
                            status = "Write the text in Clipboard first, then send it here."
                        } else {
                            relay.sendClipboard(text, friend.id)
                            status = "Sent text to ${friend.name}."
                        }
                    },
                    onStatusChange = { status = it }
                )
            }
        }
    }

    if (showConnect) {
        ConnectDialog(
            initialServer = serverUrl,
            initialDevice = settings.getString(KEY_DEVICE, null)?.takeIf { it.isNotBlank() } ?: account.name,
            onDismiss = { showConnect = false },
            onConnect = { server, code, device ->
                showConnect = false
                val cleanServer = RelayClient.normalizeServerUrl(server)
                serverUrl = cleanServer
                room = code
                settings.edit()
                    .putString(KEY_SERVER, cleanServer)
                    .putString(KEY_DEVICE, device)
                    .apply()
                relay.connect(cleanServer, code, device, account.id, account.secret, account.name)
            }
        )
    }
}

// ───────────── Screens ─────────────

@Composable
private fun HomeScreen(
    openTab: (Int) -> Unit,
    connected: Boolean,
    room: String,
    serverUrl: String,
    account: AccountStore,
    friends: FriendsSnapshot,
    status: String,
    onConnectClick: () -> Unit,
    onDisconnect: () -> Unit
) {
    val context = LocalContext.current
    fun soon(what: String) =
        Toast.makeText(context, "$what is coming next.", Toast.LENGTH_SHORT).show()

    val pairedWithPc = connected && room.isNotEmpty()

    Page {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Wordmark()
            IconButton(onClick = { soon("Settings") }) {
                Icon(Icons.Filled.Settings, contentDescription = "Settings", tint = K.Grey)
            }
        }

        Spacer(Modifier.height(36.dp))
        Text(
            "Your phone and PC, sharing one clipboard.",
            style = TextStyle(fontSize = 30.sp, lineHeight = 37.sp, fontWeight = FontWeight.Normal, color = K.White)
        )
        Spacer(Modifier.height(12.dp))
        Body("Copy on one device and paste on the other. Link a friend and it works with them too, wherever they are.")

        Spacer(Modifier.height(28.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton(if (connected) "Connected" else "Connect") { onConnectClick() }
            GhostButton("Add a friend") { openTab(3) }
        }

        Spacer(Modifier.height(44.dp))
        SectionTitle("Devices")
        Hairline()
        ListRow(
            "This phone",
            "${account.name} · ${account.code}" + if (connected) " · online" else " · offline",
            action = "Friends"
        ) { openTab(3) }
        Hairline()
        ListRow(
            "Windows PC",
            when {
                pairedWithPc -> "Connected — pair code $room"
                connected -> "Online for friends — not paired with a PC"
                else -> "Not connected"
            },
            action = if (pairedWithPc) "Disconnect" else "Connect"
        ) {
            if (pairedWithPc) onDisconnect() else onConnectClick()
        }
        Hairline()

        Spacer(Modifier.height(36.dp))
        SectionTitle("Friends")
        Hairline()
        if (friends.friends.isEmpty()) {
            ListRow("No one yet", "Link a friend to share text and large files.", action = "Add") { openTab(3) }
        } else {
            ListRow(
                friends.friends.joinToString(", ") { it.name },
                "${friends.friends.count { it.online }} online · ${friends.friends.size} linked",
                action = "Manage"
            ) { openTab(3) }
        }
        Hairline()

        Spacer(Modifier.height(24.dp))
        Text(
            when {
                status.isNotEmpty() -> status
                connected -> "Online via $serverUrl."
                else -> "You're offline. Connect to the Krane relay to share."
            },
            fontSize = 13.sp, color = K.Grey
        )

        Spacer(Modifier.height(32.dp))
        Text("Krane 0.3.1, early build", fontSize = 12.sp, color = K.Muted)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ConnectDialog(
    initialServer: String,
    initialDevice: String,
    onDismiss: () -> Unit,
    onConnect: (server: String, code: String, device: String) -> Unit
) {
    var serverField by remember { mutableStateOf(initialServer) }
    var codeField by remember { mutableStateOf("") }
    var deviceField by remember { mutableStateOf(initialDevice) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = K.Card,
        title = { Text("Go online", color = K.White) },
        text = {
            Column {
                Text(
                    "Krane shares through a relay. Start the Krane relay on a PC (or server) that both phones can reach, then enter its address — both phones must enter the same address.\n\nFriends only: leave the pair code empty. To pair with your PC: also enter the pair code shown in the desktop app.",
                    fontSize = 14.sp, color = K.Grey
                )
                Spacer(Modifier.height(14.dp))
                KraneField(serverField, { serverField = it }, "Server", "ws://192.168.1.10:5210")
                Spacer(Modifier.height(10.dp))
                KraneField(codeField, { codeField = it.uppercase() }, "Pair code (optional)", "ABC123")
                Spacer(Modifier.height(10.dp))
                KraneField(deviceField, { deviceField = it }, "This device", Build.MODEL)
            }
        },
        confirmButton = {
            TextButton(
                enabled = serverField.isNotBlank(),
                onClick = {
                    onConnect(
                        serverField.trim(),
                        codeField.trim().uppercase(),
                        deviceField.trim().ifEmpty { Build.MODEL }
                    )
                }
            ) { Text("Connect", color = K.White) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = K.Grey) }
        }
    )
}

@Composable
private fun ClipboardScreen(
    relay: RelayClient,
    connected: Boolean,
    room: String,
    text: String,
    onTextChange: (String) -> Unit,
    status: String,
    onStatusChange: (String) -> Unit,
    friends: FriendsSnapshot
) {
    val context = LocalContext.current
    val manager = remember {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }
    val canSendToPc = connected && room.isNotEmpty()

    Page {
        ScreenHeader("Clipboard", "Write or paste text, then copy it across.")

        OutlinedTextField(
            value = text,
            onValueChange = onTextChange,
            modifier = Modifier.fillMaxWidth(),
            minLines = 8,
            maxLines = 14,
            shape = RoundedCornerShape(12.dp),
            textStyle = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
            placeholder = { Text("Type or paste here.", color = K.Muted) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = K.White,
                unfocusedTextColor = K.White,
                focusedContainerColor = K.Card,
                unfocusedContainerColor = K.Card,
                focusedBorderColor = Color(0xFF5A5A5A),
                unfocusedBorderColor = K.Line,
                cursorColor = K.White
            )
        )

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            PrimaryButton("Copy") {
                if (text.isBlank()) {
                    onStatusChange("Nothing to copy.")
                } else {
                    manager.setPrimaryClip(ClipData.newPlainText("Krane", text))
                    onStatusChange("Copied to this phone's clipboard.")
                }
            }
            GhostButton("Paste") {
                val pasted = manager.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(context)?.toString()
                if (pasted.isNullOrEmpty()) {
                    onStatusChange("The clipboard is empty.")
                } else {
                    onTextChange(pasted)
                    onStatusChange("Loaded from the clipboard.")
                }
            }
            TextButton(onClick = { onTextChange(""); onStatusChange("Cleared.") }) {
                Text("Clear", color = K.Grey)
            }
        }

        Spacer(Modifier.height(14.dp))
        OutlinedButton(
            onClick = {
                if (text.isBlank()) {
                    onStatusChange("Nothing to send.")
                } else {
                    relay.sendClipboard(text)
                    onStatusChange("Sent to PC.")
                }
            },
            enabled = canSendToPc,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Send to PC", color = if (canSendToPc) K.White else K.Muted) }

        if (friends.friends.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text("Send to a friend", fontSize = 12.sp, color = K.Muted)
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                friends.friends.forEach { friend ->
                    Chip(friend.name + if (friend.online) "" else " · offline") {
                        if (text.isBlank()) {
                            onStatusChange("Nothing to send.")
                        } else {
                            relay.sendClipboard(text, friend.id)
                            onStatusChange("Sent to ${friend.name}.")
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            when {
                status.isNotEmpty() -> status
                canSendToPc -> "Connected. Anything you send arrives on your PC."
                connected -> "Online. Send to a friend below, or pair with your PC in Go online."
                else -> "Go online to send this across."
            },
            fontSize = 13.sp, color = K.Grey
        )
    }
}

private data class TransferRow(
    val rowId: String,
    val id: String,
    val name: String,
    val incoming: Boolean,
    val bytes: Long,
    val total: Long,
    val state: FileTransferManager.State,
    val channel: FileTransferManager.Channel,
    val error: String?
)

@Composable
private fun FilesScreen(
    connected: Boolean,
    status: String,
    friends: List<FriendInfo>,
    transfers: List<TransferRow>,
    onConnectClick: () -> Unit,
    onSend: (List<Uri>, String?, String?) -> Unit
) {
    val context = LocalContext.current
    var picked by remember { mutableStateOf<List<Pair<Uri, String>>>(emptyList()) }
    var targetId by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) picked = uris.map { it to displayName(context, it) }
    }

    Page {
        ScreenHeader("Files", "Send photos, videos and big folders to your PC or a friend.")

        if (!connected) {
            Column(
                Modifier.fillMaxWidth()
                    .background(K.Card, RoundedCornerShape(12.dp))
                    .border(1.dp, K.Line, RoundedCornerShape(12.dp))
                    .padding(horizontal = 18.dp, vertical = 16.dp)
            ) {
                Body("You're offline. Go online to the Krane relay to send and receive files.")
                Spacer(Modifier.height(10.dp))
                GhostButton("Go online") { onConnectClick() }
            }
            Spacer(Modifier.height(20.dp))
        }

        if (status.isNotEmpty()) {
            Text(status, fontSize = 13.sp, color = K.Grey)
            Spacer(Modifier.height(16.dp))
        }

        Text("Send to", fontSize = 12.sp, color = K.Muted)
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Chip("My PC", selected = targetId == null) { targetId = null }
            friends.forEach { friend ->
                Chip(friend.name, selected = targetId == friend.id) { targetId = friend.id }
            }
        }
        Spacer(Modifier.height(16.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            PrimaryButton("Choose files") { picker.launch("*/*") }
            if (picked.isNotEmpty()) {
                PrimaryButton(if (connected) "Send ${picked.size}" else "Go online") {
                    if (connected) {
                        val platform = friends.firstOrNull { it.id == targetId }?.platform
                        onSend(picked.map { it.first }, targetId, platform)
                        picked = emptyList()
                    } else {
                        onConnectClick()
                    }
                }
            }
        }

        Spacer(Modifier.height(32.dp))
        SectionTitle(if (picked.isEmpty()) "Ready to send" else "Ready to send (${picked.size})")
        Hairline()
        if (picked.isEmpty()) {
            Spacer(Modifier.height(14.dp))
            Body("Nothing chosen yet.")
        } else {
            picked.forEach { (_, name) ->
                Text(
                    name,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
                    fontSize = 15.sp, color = K.White, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Hairline()
            }
            Spacer(Modifier.height(14.dp))
            val target = friends.firstOrNull { it.id == targetId }
            val targetName = target?.name ?: "your PC"
            Body(
                when {
                    !connected -> "Go online first to send these files."
                    target == null -> "Files stream to $targetName through the relay. Pair with your PC in Go online first."
                    target.platform == "android" ->
                        "Krane tries a direct phone-to-phone link to $targetName first. " +
                            "If that fails, files up to 2 GB go through the relay encrypted."
                    else -> "Files stream to $targetName through the relay."
                }
            )
        }

        Spacer(Modifier.height(36.dp))
        SectionTitle("Transfers")
        Hairline()
        if (transfers.isEmpty()) {
            Spacer(Modifier.height(14.dp))
            Body("Nothing sent or received yet.")
        } else {
            transfers.forEach { row ->
                Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            row.name,
                            fontSize = 15.sp, color = K.White, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(transferDetail(row), fontSize = 12.sp, color = K.Grey)
                    }
                    if (row.state == FileTransferManager.State.RUNNING) {
                        Spacer(Modifier.height(8.dp))
                        if (row.total > 0) {
                            LinearProgressIndicator(
                                progress = { (row.bytes.toFloat() / row.total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(3.dp),
                                color = K.White,
                                trackColor = K.Line
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(3.dp),
                                color = K.White,
                                trackColor = K.Line
                            )
                        }
                    }
                }
                Hairline()
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun channelLabel(channel: FileTransferManager.Channel): String = when (channel) {
    FileTransferManager.Channel.DIRECT -> "direct"
    FileTransferManager.Channel.RELAY_ENCRYPTED -> "relay · encrypted"
    FileTransferManager.Channel.RELAY -> "relay"
}

private fun transferDetail(row: TransferRow): String = when (row.state) {
    FileTransferManager.State.RUNNING -> {
        val prefix = if (row.incoming) "Receiving" else "Sending"
        val progress = if (row.total > 0) "${row.bytes * 100 / row.total}%" else formatBytes(row.bytes)
        "$prefix $progress · ${channelLabel(row.channel)}"
    }
    FileTransferManager.State.COMPLETED ->
        "${if (row.incoming) "Received" else "Sent"} · ${channelLabel(row.channel)}"
    FileTransferManager.State.FAILED -> "Failed" + (row.error?.let { " — $it" } ?: "")
    FileTransferManager.State.CANCELED -> "Canceled"
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format(Locale.US, "%.1f %s", value, units[unit])
}

@Composable
private fun FriendsScreen(
    relay: RelayClient,
    connected: Boolean,
    serverUrl: String,
    status: String,
    account: AccountStore,
    friends: FriendsSnapshot,
    onConnectClick: () -> Unit,
    onSendFiles: (List<Uri>, FriendInfo) -> Unit,
    onSendText: (FriendInfo) -> Unit,
    onStatusChange: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = remember {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }
    var codeInput by remember { mutableStateOf("") }
    var sendTarget by remember { mutableStateOf<FriendInfo?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        val target = sendTarget
        sendTarget = null
        if (uris.isNotEmpty() && target != null) onSendFiles(uris, target)
    }

    Page {
        ScreenHeader("Friends", "Share instantly with people you trust.")
        Body("Link a friend with their friend code. Once you're linked, anything either of you sends arrives on the other's devices straight away. Files try a direct phone-to-phone link first; only the fallback goes through the relay, encrypted.")

        Spacer(Modifier.height(22.dp))
        Column(
            Modifier.fillMaxWidth()
                .background(K.Card, RoundedCornerShape(12.dp))
                .border(1.dp, K.Line, RoundedCornerShape(12.dp))
                .padding(horizontal = 18.dp, vertical = 16.dp)
        ) {
            Text("Your friend code", fontSize = 12.sp, color = K.Grey)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    account.code,
                    fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = K.White,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Krane", account.code))
                    onStatusChange("Friend code copied.")
                }) { Text("Copy", color = K.White) }
            }
        }

        if (!connected) {
            Spacer(Modifier.height(14.dp))
            Column(
                Modifier.fillMaxWidth()
                    .background(K.Card, RoundedCornerShape(12.dp))
                    .border(1.dp, K.Line, RoundedCornerShape(12.dp))
                    .padding(horizontal = 18.dp, vertical = 16.dp)
            ) {
                Body("You're offline. Go online to the Krane relay to add friends and share. Both phones must enter the same relay address.")
                Spacer(Modifier.height(10.dp))
                GhostButton("Go online") { onConnectClick() }
            }
        } else {
            Spacer(Modifier.height(10.dp))
            Text("Online via $serverUrl", fontSize = 13.sp, color = K.Grey)
        }

        Spacer(Modifier.height(22.dp))
        SectionTitle("Link a friend")
        Row(verticalAlignment = Alignment.CenterVertically) {
            KraneField(
                codeInput,
                { codeInput = it.uppercase() },
                "Friend code",
                "XXXX-XXXX-XXXX",
                Modifier.weight(1f)
            )
            Spacer(Modifier.width(10.dp))
            PrimaryButton("Send request") {
                val code = AccountStore.normalizeCode(codeInput)
                when {
                    code.length != 12 -> onStatusChange("Enter a friend code like ABCD-EFGH-JKLM.")
                    !connected -> onStatusChange("Go online first to send friend requests.")
                    else -> {
                        relay.sendFriendRequest(code)
                        codeInput = ""
                        onStatusChange("Sending request...")
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            when {
                status.isNotEmpty() -> status
                connected -> "Online — enter a friend code to send a request."
                else -> "Offline — go online to send friend requests."
            },
            fontSize = 13.sp, color = K.Grey
        )

        if (friends.incoming.isNotEmpty()) {
            Spacer(Modifier.height(28.dp))
            SectionTitle("Requests")
            Hairline()
            friends.incoming.forEach { request ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        request.name,
                        fontSize = 15.sp, color = K.White,
                        modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    GhostButton("Accept") { relay.acceptFriend(request.id) }
                    Spacer(Modifier.width(6.dp))
                    TextButton(onClick = { relay.declineFriend(request.id) }) {
                        Text("Decline", color = K.Grey)
                    }
                }
                Hairline()
            }
        }

        Spacer(Modifier.height(28.dp))
        SectionTitle("Linked friends")
        Hairline()
        if (friends.friends.isEmpty()) {
            Spacer(Modifier.height(14.dp))
            Body("No one yet. Share your friend code, or enter theirs above.")
        } else {
            friends.friends.forEach { friend ->
                Column(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                friend.name,
                                fontSize = 16.sp, fontWeight = FontWeight.Medium, color = K.White,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (friend.online) "Online" else "Offline",
                                fontSize = 13.sp, color = if (friend.online) K.White else K.Grey
                            )
                        }
                        TextButton(onClick = { relay.removeFriend(friend.id) }) {
                            Text("Remove", color = K.Grey)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GhostButton("Send files") {
                            when {
                                !connected -> onStatusChange("Go online first to send files.")
                                !friend.online -> onStatusChange("${friend.name} is offline. Ask them to open Krane and go online.")
                                else -> {
                                    sendTarget = friend
                                    picker.launch("*/*")
                                }
                            }
                        }
                        GhostButton("Send text") { onSendText(friend) }
                    }
                }
                Hairline()
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ───────────── Building blocks ─────────────

@Composable
private fun Page(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp)
    ) { content() }
}

@Composable
private fun ScreenHeader(title: String, subtitle: String) {
    Spacer(Modifier.height(8.dp))
    Text(title, style = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Normal, color = K.White))
    Spacer(Modifier.height(6.dp))
    Body(subtitle)
    Spacer(Modifier.height(26.dp))
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = K.White, modifier = Modifier.padding(bottom = 12.dp))
}

@Composable
private fun Body(text: String) {
    Text(text, fontSize = 15.sp, lineHeight = 22.sp, color = K.Grey)
}

@Composable
private fun Hairline() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(K.Line))
}

@Composable
private fun ListRow(title: String, subtitle: String, action: String, onAction: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = K.White)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, fontSize = 13.sp, color = K.Grey)
        }
        Spacer(Modifier.width(12.dp))
        Text(
            action,
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = K.White,
            modifier = Modifier
                .clickable(onClick = onAction)
                .padding(horizontal = 4.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun PrimaryButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = K.White, contentColor = K.Bg),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 13.dp)
    ) { Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp) }
}

@Composable
private fun GhostButton(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF333333)),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = K.White),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 13.dp)
    ) { Text(label, fontSize = 14.sp) }
}

@Composable
private fun Chip(label: String, selected: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .background(if (selected) K.White else K.Card, RoundedCornerShape(8.dp))
            .border(1.dp, if (selected) K.White else K.Line, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            label,
            fontSize = 13.sp,
            color = if (selected) K.Bg else K.White,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1
        )
    }
}

@Composable
private fun KraneField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        modifier = modifier.fillMaxWidth(),
        label = { Text(label, color = K.Muted) },
        placeholder = { Text(placeholder, color = K.Muted) },
        shape = RoundedCornerShape(10.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = K.White,
            unfocusedTextColor = K.White,
            focusedContainerColor = K.Card,
            unfocusedContainerColor = K.Card,
            focusedBorderColor = Color(0xFF5A5A5A),
            unfocusedBorderColor = K.Line,
            cursorColor = K.White
        )
    )
}

/** The brand mark: a small tower crane. */
@Composable
private fun Wordmark() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CraneMark(26.dp)
        Spacer(Modifier.width(9.dp))
        Text("Krane", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = K.White)
    }
}

@Composable
private fun CraneMark(size: Dp) {
    Canvas(Modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val w = 1.8f * u
        fun p(x: Float, y: Float) = Offset(x * u, y * u)
        drawLine(K.White, p(7f, 21f), p(7f, 3f), w, StrokeCap.Round)
        drawLine(K.White, p(3f, 5f), p(20f, 5f), w, StrokeCap.Round)
        drawLine(K.White, p(7f, 3f), p(17f, 5f), w, StrokeCap.Round)
        drawLine(K.White, p(17f, 5f), p(17f, 12f), w, StrokeCap.Round)
        drawLine(K.White, p(15.5f, 12f), p(18.5f, 12f), w, StrokeCap.Round)
    }
}

private fun displayName(context: Context, uri: Uri): String =
    context.contentResolver
        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        ?: "File"
