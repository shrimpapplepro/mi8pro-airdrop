package com.th0rgal.razrairdrop

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.th0rgal.razrairdrop.ui.theme.LocalOrbPalette
import com.th0rgal.razrairdrop.ui.theme.RazrAirDropTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val SEARCH_SECONDS = 10

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.BLUETOOTH_ADVERTISE] == true) {
            AirDropController.readCachedState()?.let { state ->
                AirDropBleWake.setDiscoverableActive(applicationContext, state.discoverable)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val missingPermissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
        }
        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }

        // Prompt for SYSTEM_ALERT_WINDOW (overlay) if not yet granted
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Grant 'Display over other apps' permission for the Dynamic Island AirDrop pill",
                Toast.LENGTH_LONG,
            ).show()
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        setContent {
            val useDark = isSystemInDarkTheme()
            SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                )
            }

            RazrAirDropTheme(darkTheme = useDark) {
                AirDropSettingsScreen(onRequestAddTile = { requestAddQuickSettingsTile() })
            }
        }
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, "Edit Quick Settings shade to add AirDrop tile", Toast.LENGTH_LONG).show()
            return
        }
        val sbm = getSystemService(StatusBarManager::class.java) ?: return
        sbm.requestAddTileService(
            ComponentName(this, AirDropTileService::class.java),
            getString(R.string.tile_label),
            Icon.createWithResource(this, R.drawable.ic_qs_airdrop),
            mainExecutor,
        ) { resultCode ->
            val msg = when (resultCode) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "AirDrop tile added to Quick Settings"
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "AirDrop tile is already in Quick Settings"
                else -> "Tile request dismissed"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }
}

// ---------------------------------------------------------------------------
// Main screen — laid out like Google Quick Share: one big "ready to receive"
// hero, a "Who can share with you" picker, incoming requests, nearby devices.
// Everything technical lives in the Settings sheet behind the gear.
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AirDropSettingsScreen(
    onRequestAddTile: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val initialCached = remember { AirDropController.readCachedState() }
    var state by remember { mutableStateOf(initialCached ?: AirDropState()) }
    var busy by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scannedPeers by remember { mutableStateOf<List<AirDropPeer>>(emptyList()) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }

    fun applyState(s: AirDropState) {
        state = s
        AirDropBleWake.setDiscoverableActive(context, s.discoverable)
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { AirDropController.changes.collect { AirDropController.readCachedState()?.let(::applyState) } }
            applyState(AirDropController.getStatus())
            while (true) {
                delay(3500)
                if (!busy && !scanning) {
                    applyState(AirDropController.readCachedState() ?: AirDropController.getStatus())
                }
            }
        }
    }

    val peers = remember(state.peers, scannedPeers) {
        val byKey = linkedMapOf<String, AirDropPeer>()
        scannedPeers.forEach { byKey[it.id] = it }
        state.peers.forEach { p ->
            byKey.getOrPut(p.id) { PeerNames.get(context, p.mac).let { p.copy(name = it, kind = inferDeviceKind(it)) } }
        }
        // Named devices first; nameless radio-only peers (AirDrop set to Contacts Only) last
        byKey.values.sortedBy { it.name.isBlank() }
    }

    val ready = state.moduleInstalled && state.rootAvailable
    val cardColor = if (palette.isDark) palette.surfaceHover else palette.surface

    fun setMode(mode: ReceiveMode) {
        if (busy || mode == state.mode) return
        scope.launch {
            busy = true
            feedback = null
            applyState(AirDropController.setMode(mode, context))
            busy = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // App bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, start = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "AirDrop",
                    style = MaterialTheme.typography.headlineSmall.copy(fontSize = 24.sp),
                    color = palette.fgStrong,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { showSettings = true }) {
                    Icon(Icons.Rounded.Settings, contentDescription = "Settings", tint = palette.fgMuted)
                }
            }

            // Hero
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ReceiveHero(active = state.discoverable && ready, busy = busy)
                Spacer(Modifier.height(8.dp))
                Text(
                    text = when {
                        !state.rootAvailable -> "Root access needed"
                        !state.moduleInstalled -> "AirDrop module not installed"
                        busy -> "Turning on…".takeIf { state.mode == ReceiveMode.OFF } ?: "Updating…"
                        state.discoverable -> "Ready to receive"
                        else -> "Receiving is off"
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    color = palette.fgStrong,
                )
                Spacer(Modifier.height(4.dp))
                when {
                    !state.rootAvailable -> HeroHint("Grant superuser to AirDrop in Magisk")
                    !state.moduleInstalled -> HeroHint("Flash the AirDrop Magisk module and reboot")
                    else -> Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { showRename = true }
                            .padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Your device: ${state.deviceName}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.fgMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            Icons.Rounded.Edit,
                            contentDescription = "Rename device",
                            tint = palette.fgMuted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                val banner = feedback ?: state.lastError.takeIf { it.isNotBlank() }
                if (banner != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = banner,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.red,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // Incoming request
            state.pending?.let { request ->
                QsCard(color = cardColor) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Avatar(DeviceKind.OTHER, Icons.Rounded.Download, highlighted = true)
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Incoming",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    "${request.sender} would like to share ${request.summary}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgMuted,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        ) {
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        AirDropController.answer(context, request.id, accept = false)
                                        applyState(AirDropController.getStatus())
                                        busy = false
                                    }
                                },
                                enabled = !busy,
                            ) { Text("Decline", color = palette.blue) }
                            Button(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        AirDropController.answer(context, request.id, accept = true)
                                        applyState(AirDropController.getStatus())
                                        busy = false
                                    }
                                },
                                enabled = !busy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.blue,
                                    contentColor = palette.bg,
                                ),
                            ) { Text("Accept") }
                        }
                    }
                }
            }

            // Who can share with you
            QsCard(color = cardColor, padding = PaddingValues(vertical = 8.dp)) {
                Column {
                    Text(
                        text = "Who can share with you",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.fgStrong,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    )
                    VisibilityRow(
                        title = "Everyone",
                        subtitle = "Files are saved automatically",
                        selected = state.mode == ReceiveMode.AUTO,
                        enabled = ready && !busy,
                    ) { setMode(ReceiveMode.AUTO) }
                    VisibilityRow(
                        title = "Everyone, ask first",
                        subtitle = "Accept or decline each transfer",
                        selected = state.mode == ReceiveMode.ASK,
                        enabled = ready && !busy,
                    ) { setMode(ReceiveMode.ASK) }
                    VisibilityRow(
                        title = "No one",
                        subtitle = "Receiving off, Wi-Fi works normally",
                        selected = state.mode == ReceiveMode.OFF,
                        enabled = ready && !busy,
                    ) { setMode(ReceiveMode.OFF) }
                }
            }

            // Nearby devices
            QsCard(color = cardColor) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Nearby devices",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.fgStrong,
                            modifier = Modifier.weight(1f),
                        )
                        if (scanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = palette.blue,
                            )
                        } else {
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        scanning = true
                                        feedback = null
                                        scannedPeers = emptyList()
                                        AirDropBleWake.setShareActive(context, true)
                                        try {
                                            AirDropController.search(context, SEARCH_SECONDS).collect { scannedPeers = it }
                                        } finally {
                                            AirDropBleWake.setShareActive(context, false)
                                            scanning = false
                                        }
                                        applyState(AirDropController.getStatus())
                                    }
                                },
                                enabled = ready && !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp),
                            ) { Text("Search", color = palette.blue) }
                        }
                    }
                    if (peers.isEmpty()) {
                        Text(
                            text = if (scanning) "Looking for Apple devices…"
                            else "No devices found yet. Make sure AirDrop is open on the Mac or iPhone.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.fgMuted,
                        )
                    } else {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            peers.forEach { peer ->
                                val named = peer.name.isNotBlank()
                                Column(
                                    modifier = Modifier
                                        .width(76.dp)
                                        .alpha(if (named) 1f else 0.45f),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Avatar(peer.kind, highlighted = peer.discoveredViaAirDrop)
                                    Text(
                                        text = if (named) peer.name else "Unknown device",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.fgStrong,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (!named) {
                                        Text(
                                            text = "Contacts only",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.fgMuted,
                                        )
                                    }
                                }
                            }
                        }
                        if (peers.any { it.name.isBlank() }) {
                            Text(
                                text = "Unknown devices only accept AirDrop from their contacts. Ask the owner to set AirDrop to Everyone for 10 minutes.",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.fgMuted,
                            )
                        }
                    }
                    Text(
                        text = "To send, share a file from any app and pick AirDrop.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.fgSubtle,
                    )
                }
            }
        }

        if (showRename) {
            RenameDialog(
                current = state.deviceName,
                onDismiss = { showRename = false },
                onSave = { name ->
                    showRename = false
                    scope.launch {
                        busy = true
                        applyState(
                            AirDropController.setConfig(
                                deviceName = name,
                                downloadDir = state.downloadDir,
                                channel = state.channel,
                                autoStart = state.autoStart,
                                context = context,
                            )
                        )
                        busy = false
                    }
                },
            )
        }

        if (showSettings) {
            ModalBottomSheet(
                onDismissRequest = { showSettings = false },
                containerColor = palette.surface,
            ) {
                SettingsSheet(
                    state = state,
                    busy = busy,
                    onSave = { dir, channel, autoStart ->
                        scope.launch {
                            busy = true
                            applyState(
                                AirDropController.setConfig(
                                    deviceName = state.deviceName,
                                    downloadDir = dir,
                                    channel = channel,
                                    autoStart = autoStart,
                                    context = context,
                                )
                            )
                            busy = false
                        }
                    },
                    onReloadDriver = {
                        scope.launch {
                            busy = true
                            applyState(AirDropController.reloadDriver())
                            busy = false
                        }
                    },
                    onRequestAddTile = onRequestAddTile,
                )
            }
        }
    }
}

@Composable
private fun HeroHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = LocalOrbPalette.current.fgMuted,
        textAlign = TextAlign.Center,
    )
}

/** Big circle with expanding rings while discoverable, like Quick Share's receive screen. */
@Composable
private fun ReceiveHero(active: Boolean, busy: Boolean) {
    val palette = LocalOrbPalette.current
    Box(modifier = Modifier.size(220.dp), contentAlignment = Alignment.Center) {
        if (active) PulseRings(palette.blue)
        Box(
            modifier = Modifier
                .size(112.dp)
                .clip(CircleShape)
                .background(if (active) palette.blue else palette.surfaceHover),
            contentAlignment = Alignment.Center,
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(40.dp),
                    strokeWidth = 3.dp,
                    color = if (active) palette.bg else palette.fgMuted,
                )
            } else {
                Icon(
                    imageVector = if (active) Icons.Rounded.WifiTethering else Icons.Rounded.WifiTetheringOff,
                    contentDescription = null,
                    tint = if (active) palette.bg else palette.fgMuted,
                    modifier = Modifier.size(48.dp),
                )
            }
        }
    }
}

@Composable
private fun PulseRings(color: Color) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val t by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2600, easing = LinearEasing)),
        label = "t",
    )
    Canvas(modifier = Modifier.fillMaxSize()) {
        val maxR = size.minDimension / 2f
        for (i in 0 until 3) {
            val p = (t + i / 3f) % 1f
            drawCircle(
                color = color.copy(alpha = (1f - p) * 0.28f),
                radius = maxR * (0.5f + 0.5f * p),
            )
        }
    }
}

@Composable
private fun QsCard(
    color: Color,
    padding: PaddingValues = PaddingValues(20.dp),
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = color,
    ) {
        Box(modifier = Modifier.padding(padding)) { content() }
    }
}

@Composable
private fun VisibilityRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = palette.fgStrong)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = palette.fgMuted)
        }
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled,
            colors = RadioButtonDefaults.colors(selectedColor = palette.blue),
        )
    }
}

@Composable
private fun Avatar(
    kind: DeviceKind,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    highlighted: Boolean = false,
) {
    val palette = LocalOrbPalette.current
    Box(
        modifier = Modifier
            .size(56.dp)
            .clip(CircleShape)
            .background(if (highlighted) palette.blue.copy(alpha = 0.18f) else palette.border),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon ?: when (kind) {
                DeviceKind.PHONE -> Icons.Rounded.Smartphone
                DeviceKind.LAPTOP -> Icons.Rounded.LaptopMac
                DeviceKind.TABLET -> Icons.Rounded.TabletMac
                DeviceKind.OTHER -> Icons.Rounded.Devices
            },
            contentDescription = null,
            tint = if (highlighted) palette.blue else palette.fgMuted,
            modifier = Modifier.size(26.dp),
        )
    }
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Device name") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "This is the name Macs and iPhones see.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(text.trim()) },
                enabled = text.isNotBlank() && text.trim() != current,
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsSheet(
    state: AirDropState,
    busy: Boolean,
    onSave: (dir: String, channel: Int, autoStart: Boolean) -> Unit,
    onReloadDriver: () -> Unit,
    onRequestAddTile: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var dir by remember { mutableStateOf(state.downloadDir) }
    var channel by remember { mutableIntStateOf(state.channel) }
    var autoStart by remember { mutableStateOf(state.autoStart) }
    var showLogs by remember { mutableStateOf(false) }
    var logsText by remember { mutableStateOf("") }
    val hasOverlay = remember { Settings.canDrawOverlays(context) }
    val dirty = dir != state.downloadDir || channel != state.channel || autoStart != state.autoStart

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
            .padding(bottom = 24.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall, color = palette.fgStrong)

        SettingGroup("Save files to") {
            val normalized = dir.replace(Regex("^/storage/emulated/0"), "/sdcard").trimEnd('/')
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "/sdcard/Download/AirDrop" to "Downloads/AirDrop",
                    "/sdcard/Download" to "Downloads",
                ).forEach { (path, label) ->
                    FilterChip(
                        selected = normalized == path,
                        onClick = { dir = path },
                        label = { Text(label) },
                    )
                }
            }
            if (normalized != "/sdcard/Download/AirDrop" && normalized != "/sdcard/Download") {
                Text(formatFriendlyStoragePath(dir), style = MaterialTheme.typography.bodySmall, color = palette.fgMuted)
            }
        }

        SettingGroup("Wi-Fi channel") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(149 to "149 · 5 GHz", 44 to "44 · 5 GHz", 6 to "6 · 2.4 GHz").forEach { (ch, label) ->
                    FilterChip(selected = channel == ch, onClick = { channel = ch }, label = { Text(label) })
                }
            }
            Text(
                "Apple devices use 149 in most countries.",
                style = MaterialTheme.typography.bodySmall,
                color = palette.fgMuted,
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Turn on at startup", style = MaterialTheme.typography.bodyLarge, color = palette.fgStrong)
                Text(
                    "Restore who can share with you after a reboot",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.fgMuted,
                )
            }
            Switch(
                checked = autoStart,
                onCheckedChange = { autoStart = it },
                colors = SwitchDefaults.colors(checkedTrackColor = palette.blue),
            )
        }

        if (dirty) {
            Button(
                onClick = { onSave(dir, channel, autoStart) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.bg),
            ) { Text("Save") }
        }

        HorizontalDivider(color = palette.border)

        SettingAction("Add Quick Settings tile", Icons.Rounded.GridView, onClick = onRequestAddTile)
        if (!hasOverlay) {
            SettingAction("Allow transfer pill over other apps", Icons.Rounded.Layers) {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
        SettingAction("Reload AWDL driver", Icons.Rounded.Memory, enabled = !busy && state.moduleInstalled, onClick = onReloadDriver)
        SettingAction("Diagnostics", Icons.Rounded.Terminal) {
            showLogs = !showLogs
            if (showLogs) scope.launch {
                logsText = "Loading…"
                logsText = AirDropController.readLogs()
            }
        }

        if (showLogs) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "${state.deviceName} · ch ${state.channel} (${state.freq} MHz) · ${if (state.driverLoaded) "AWDL kernel" else "stock kernel"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.fgMuted,
                )
                if (state.link.isNotBlank()) {
                    Text("Link: ${state.link}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = palette.fgMuted)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 340.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.bg)
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                ) {
                    Text(
                        text = logsText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = palette.fgMuted,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = LocalOrbPalette.current.fgStrong)
        content()
    }
}

@Composable
private fun SettingAction(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = palette.fgMuted, modifier = Modifier.size(22.dp))
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) palette.fgStrong else palette.fgSubtle,
        )
    }
}

private fun formatFriendlyStoragePath(realPath: String): String {
    val normalized = realPath.trim().trimEnd('/')
    val rel = when {
        normalized == "/sdcard" || normalized == "/storage/emulated/0" -> ""
        normalized.startsWith("/sdcard/") -> normalized.removePrefix("/sdcard/")
        normalized.startsWith("/storage/emulated/0/") -> normalized.removePrefix("/storage/emulated/0/")
        else -> return normalized
    }
    return when {
        rel.isEmpty() -> "Internal storage"
        rel == "Download" -> "Downloads"
        rel.startsWith("Download/") -> "Downloads/${rel.removePrefix("Download/")}"
        else -> "Internal storage/$rel"
    }
}
