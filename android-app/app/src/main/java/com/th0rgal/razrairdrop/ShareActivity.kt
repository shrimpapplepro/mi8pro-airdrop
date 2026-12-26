package com.th0rgal.razrairdrop

import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.th0rgal.razrairdrop.ui.theme.LocalOrbPalette
import com.th0rgal.razrairdrop.ui.theme.RazrAirDropTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface SharePayload {
    data class Files(val uris: List<Uri>, val displayNames: List<String>) : SharePayload
    data class Text(val text: String) : SharePayload
    data class Link(val url: String) : SharePayload
    data object Empty : SharePayload
}

/** Devices can be tapped as soon as they turn up; this is when we stop looking for more. */
private const val SEARCH_SECONDS = 30

/** Transfer state for a single peer cell in the AirDrop grid. */
private enum class PeerState { IDLE, SENDING, SENT, FAILED }

class ShareActivity : ComponentActivity() {

    private var radio: AirDropRadio.Lease? = null

    /** Puts the phone in AirDrop mode, if it isn't already. */
    private suspend fun connect(): AirDropState {
        val lease = AirDropRadio.lease()
        radio?.close()
        radio = lease
        return lease.state()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        ShareFiles.deleteStale(this)
        val payload = extractPayload(intent)
        AirDropBleWake.setShareActive(this, true)
        AirDropController.readCachedState()?.let { state ->
            AirDropBleWake.setDiscoverableActive(this, state.discoverable)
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
                ShareSheetScreen(
                    payload = payload,
                    connect = ::connect,
                    onSend = { peer -> send(peer, payload) },
                    onDismiss = { finish() },
                )
            }
        }
    }

    /** Hands it all to the service, so this can close at once. */
    private fun send(peer: AirDropPeer, payload: SharePayload) {
        when (payload) {
            is SharePayload.Files -> AirDropTransferService.startSend(this, peer, payload.uris, payload.displayNames)
            is SharePayload.Text -> AirDropTransferService.startSendText(this, peer, payload.text)
            is SharePayload.Link -> AirDropTransferService.startSendUrl(this, peer, payload.url)
            SharePayload.Empty -> {}
        }
    }

    /** The phone has no Wi-Fi while this is open, so it doesn't stay in the background. */
    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        // onDestroy may take its time. The service has its own lease.
        radio?.close()
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        AirDropController.readCachedState()?.let { state ->
            AirDropBleWake.setDiscoverableActive(this, state.discoverable)
        }
        AirDropBleWake.setShareActive(this, false)
        radio?.close()
    }

    private fun extractPayload(intent: Intent?): SharePayload {
        if (intent == null) return SharePayload.Empty
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = getParcelableUri(intent, Intent.EXTRA_STREAM)
                if (streamUri != null) {
                    SharePayload.Files(listOf(streamUri), listOf(queryDisplayName(streamUri)))
                } else {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                    if (text.startsWith("http://") || text.startsWith("https://")) {
                        SharePayload.Link(text)
                    } else if (text.isNotBlank()) {
                        SharePayload.Text(text)
                    } else {
                        SharePayload.Empty
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = getParcelableUriList(intent, Intent.EXTRA_STREAM)
                if (uris.isNotEmpty()) {
                    SharePayload.Files(uris, uris.map { queryDisplayName(it) })
                } else {
                    SharePayload.Empty
                }
            }
            else -> SharePayload.Empty
        }
    }

    @Suppress("DEPRECATION")
    private fun getParcelableUri(intent: Intent, key: String): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            intent.getParcelableExtra(key)
        }

    @Suppress("DEPRECATION")
    private fun getParcelableUriList(intent: Intent, key: String): List<Uri> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(key, Uri::class.java).orEmpty()
        } else {
            intent.getParcelableArrayListExtra<Uri>(key).orEmpty()
        }

    private fun queryDisplayName(uri: Uri): String {
        if (uri.scheme == "file") {
            return uri.lastPathSegment ?: "file"
        }
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "shared-file" } ?: "shared-file"
    }
}

// ---------------------------------------------------------------------------
// Share sheet — laid out like Google Quick Share's send sheet: what you're
// sending on top, "Looking for nearby devices…", then a grid of devices.
// ---------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShareSheetScreen(
    payload: SharePayload,
    connect: suspend () -> AirDropState,
    onSend: (AirDropPeer) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var peers by remember { mutableStateOf<List<AirDropPeer>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<String?>(null) }
    var peerStates by remember { mutableStateOf<Map<String, PeerState>>(emptyMap()) }
    var transferStarted by remember { mutableStateOf(false) }

    var search by remember { mutableStateOf<Job?>(null) }

    fun scanPeers() {
        search?.cancel()
        search = scope.launch {
            scanning = true
            problem = null
            peers = emptyList()
            peerStates = emptyMap()
            val state = connect()
            if (state.radioRunning) {
                AirDropController.search(context, SEARCH_SECONDS).collect { peers = it }
            } else {
                problem = state.lastError.ifBlank { "AirDrop isn't available on this phone" }
            }
            scanning = false
        }
    }

    LaunchedEffect(Unit) {
        if (payload is SharePayload.Empty) {
            scanning = false
            problem = "Nothing to share"
        } else {
            scanPeers()
        }
    }

    LaunchedEffect(transferStarted) {
        if (transferStarted) {
            kotlinx.coroutines.delay(900)
            onDismiss()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.32f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = palette.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(top = 10.dp, bottom = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 32.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(palette.fgSubtle.copy(alpha = 0.5f)),
                )

                // Title row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 24.dp, end = 12.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "AirDrop",
                        style = MaterialTheme.typography.headlineSmall,
                        color = palette.fgStrong,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = palette.fgMuted)
                    }
                }

                // What you're sending
                PayloadPreview(payload)

                Spacer(Modifier.height(20.dp))

                // Status
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = when {
                                transferStarted -> "Sending…"
                                scanning -> "Looking for nearby devices…"
                                peers.isEmpty() -> "No devices found"
                                else -> "Nearby devices"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.fgStrong,
                            modifier = Modifier.weight(1f),
                        )
                        if (!scanning && !transferStarted && payload !is SharePayload.Empty) {
                            TextButton(
                                onClick = { scanPeers() },
                                contentPadding = PaddingValues(horizontal = 10.dp),
                            ) { Text("Search again", color = palette.blue) }
                        }
                    }
                    if (scanning) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(CircleShape),
                            color = palette.blue,
                            trackColor = palette.blue.copy(alpha = 0.15f),
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                if (peers.isEmpty()) {
                    Text(
                        text = problem
                            ?: if (scanning) "Keep the Mac or iPhone awake with AirDrop open."
                            else "Open AirDrop on the Mac or iPhone, set it to Everyone, then search again.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (problem != null) palette.red else palette.fgMuted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp, vertical = 20.dp),
                    )
                } else {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        maxItemsInEachRow = 4,
                    ) {
                        peers.forEach { peer ->
                            val state = peerStates[peer.id] ?: PeerState.IDLE
                            val available = peer.discoveredViaAirDrop
                            val canTap = available && !transferStarted &&
                                peerStates.values.none { it == PeerState.SENDING } &&
                                state == PeerState.IDLE && payload !is SharePayload.Empty
                            DeviceCell(
                                peer = peer,
                                state = state,
                                clickable = canTap,
                                available = available,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    search?.cancel()
                                    scanning = false
                                    peerStates = peerStates + (peer.id to PeerState.SENDING)
                                    onSend(peer)
                                    transferStarted = true
                                },
                            )
                        }
                        // pad the last row so cells keep the same width
                        repeat((4 - peers.size % 4) % 4) { Spacer(Modifier.weight(1f)) }
                    }
                    if (peers.any { !it.discoveredViaAirDrop }) {
                        Text(
                            text = "Dimmed devices only accept AirDrop from their contacts. Ask the owner to set AirDrop to Everyone for 10 minutes, then search again.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.fgMuted,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 32.dp, end = 32.dp, top = 16.dp),
                        )
                    }
                }
            }
        }
    }
}

/** Thumbnail / icon + name + count, like the item strip at the top of Quick Share. */
@Composable
private fun PayloadPreview(payload: SharePayload) {
    val palette = LocalOrbPalette.current
    val context = LocalContext.current
    val firstUri = (payload as? SharePayload.Files)?.uris?.firstOrNull()

    val thumb by produceState<ImageBitmap?>(initialValue = null, firstUri) {
        value = firstUri?.let { uri ->
            withContext(Dispatchers.IO) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.scheme == "content") {
                        context.contentResolver.loadThumbnail(uri, android.util.Size(192, 192), null).asImageBitmap()
                    } else null
                }.getOrNull()
            }
        }
    }

    val (title, subtitle, icon) = when (payload) {
        is SharePayload.Files -> Triple(
            payload.displayNames.first(),
            if (payload.displayNames.size == 1) "1 file" else "${payload.displayNames.size} files",
            Icons.Rounded.InsertDriveFile,
        )
        is SharePayload.Text -> Triple(ShareFiles.TEXT_NAME, payload.text, Icons.Rounded.InsertDriveFile)
        is SharePayload.Link -> Triple(
            Uri.parse(payload.url).host ?: payload.url,
            payload.url,
            Icons.Rounded.Link,
        )
        SharePayload.Empty -> Triple("Nothing to share", "", Icons.Rounded.Block)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(palette.surfaceHover)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(palette.blue.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = thumb
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(icon, contentDescription = null, tint = palette.blue, modifier = Modifier.size(26.dp))
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = palette.fgStrong,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.fgMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** One device in the grid: round icon, name, and Sending… / Sent / Failed under it. */
@Composable
private fun DeviceCell(
    peer: AirDropPeer,
    state: PeerState,
    clickable: Boolean,
    available: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    val avatar = 60.dp

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .alpha(if (available) 1f else 0.45f)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = clickable, onClick = onClick)
            .padding(vertical = 6.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(avatar + 8.dp)) {
            if (state == PeerState.SENDING) {
                CircularProgressIndicator(
                    modifier = Modifier.matchParentSize(),
                    strokeWidth = 3.dp,
                    color = palette.blue,
                )
            }
            Box(
                modifier = Modifier
                    .size(avatar)
                    .clip(CircleShape)
                    .background(
                        when (state) {
                            PeerState.SENT -> palette.green.copy(alpha = 0.18f)
                            PeerState.FAILED -> palette.red.copy(alpha = 0.18f)
                            else -> palette.blue.copy(alpha = 0.15f)
                        }
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = when (state) {
                        PeerState.SENT -> Icons.Rounded.Check
                        PeerState.FAILED -> Icons.Rounded.PriorityHigh
                        else -> peer.kind.toIcon()
                    },
                    contentDescription = peer.displayTitle,
                    tint = when (state) {
                        PeerState.SENT -> palette.green
                        PeerState.FAILED -> palette.red
                        else -> palette.blue
                    },
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Text(
            text = if (available) peer.displayTitle else peer.name.ifBlank { "Unknown device" },
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = palette.fgStrong,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        val caption = when (state) {
            PeerState.SENDING -> "Sending…"
            PeerState.SENT -> "Sent"
            PeerState.FAILED -> "Failed"
            PeerState.IDLE -> if (available) "" else "Contacts only"
        }
        if (caption.isNotEmpty()) {
            Text(
                text = caption,
                style = MaterialTheme.typography.labelSmall,
                color = when (state) {
                    PeerState.SENT -> palette.green
                    PeerState.FAILED -> palette.red
                    else -> palette.fgMuted
                },
            )
        }
    }
}

private fun DeviceKind.toIcon(): ImageVector = when (this) {
    DeviceKind.PHONE -> Icons.Rounded.Smartphone
    DeviceKind.LAPTOP -> Icons.Rounded.LaptopMac
    DeviceKind.TABLET -> Icons.Rounded.TabletMac
    DeviceKind.OTHER -> Icons.Rounded.Devices
}
