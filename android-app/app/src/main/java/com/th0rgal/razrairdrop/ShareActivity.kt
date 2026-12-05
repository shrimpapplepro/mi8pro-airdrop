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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private sealed interface SharePayload {
    data class Files(val uris: List<Uri>, val displayNames: List<String>) : SharePayload
    data class Link(val url: String) : SharePayload
    data object Empty : SharePayload
}

/** Transfer state for a single peer cell in the AirDrop grid. */
private enum class PeerState { IDLE, SENDING, SENT, FAILED }

class ShareActivity : ComponentActivity() {

    /** Set to null once AirDropTransferService has taken ownership (so onDestroy doesn't double-delete). */
    private var stagingDir: File? = null
    /** True while a service-owned transfer is in-flight (don't clean up on destroy). */
    private var transferHandedOff = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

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
                    stageFiles = { uris -> stageContentUris(uris) },
                    onHandOffToService = { peer, filePaths, url ->
                        transferHandedOff = true
                        val dir = stagingDir   // service takes ownership
                        stagingDir = null
                        if (filePaths != null) {
                            AirDropTransferService.startSend(this, peer, filePaths, dir)
                        } else if (url != null) {
                            AirDropTransferService.startSendUrl(this, peer, url, dir)
                        }
                    },
                    onDismiss = { finish() },
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        AirDropController.readCachedState()?.let { state ->
            AirDropBleWake.setDiscoverableActive(this, state.discoverable)
        }
        AirDropBleWake.setShareActive(this, false)
        if (!transferHandedOff) {
            // Service hasn't taken over — clean up ourselves
            val dirToClean = stagingDir
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { dirToClean?.deleteRecursively() }
                AirDropController.releaseRadio()
            }
        }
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
                        // Stage plain text snippet as a .txt file
                        val dir = File(cacheDir, "share-${System.currentTimeMillis()}").apply { mkdirs() }
                        stagingDir = dir
                        val txtFile = File(dir, "shared-note.txt").apply { writeText(text) }
                        SharePayload.Files(listOf(Uri.fromFile(txtFile)), listOf("shared-note.txt"))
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

    private suspend fun stageContentUris(uris: List<Uri>): List<String> = withContext(Dispatchers.IO) {
        val dir = File(cacheDir, "airdrop-stage-${System.currentTimeMillis()}").apply { mkdirs() }
        stagingDir = dir
        val usedNames = hashSetOf<String>()
        buildList {
            for (uri in uris) {
                if (uri.scheme == "file" && uri.path != null) {
                    add(uri.path!!)
                    continue
                }
                val rawName = queryDisplayName(uri)
                    .replace(Regex("[/\\\\\u0000]"), "_")
                    .ifBlank { "file" }
                var safeName = rawName
                var n = 2
                while (!usedNames.add(safeName)) {
                    val dot = rawName.lastIndexOf('.')
                    safeName = if (dot > 0) {
                        "${rawName.substring(0, dot)}_$n${rawName.substring(dot)}"
                    } else {
                        "${rawName}_$n"
                    }
                    n++
                }
                val outFile = File(dir, safeName)
                contentResolver.openInputStream(uri)?.use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
                if (outFile.exists()) {
                    add(outFile.absolutePath)
                }
            }
        }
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
    stageFiles: suspend (List<Uri>) -> List<String>,
    onHandOffToService: (peer: AirDropPeer, filePaths: List<String>?, url: String?) -> Unit,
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

    fun scanPeers() {
        scope.launch {
            scanning = true
            problem = null
            val state = AirDropController.ensureRadio()
            AirDropBleWake.setDiscoverableActive(context, state.discoverable)
            if (!state.moduleInstalled || !state.rootAvailable) {
                problem = state.lastError.ifBlank { "AirDrop isn't available on this phone" }
                scanning = false
                return@launch
            }
            val (found, err) = AirDropController.browse(5)
            peers = found
            peerStates = found.associate { it.id to PeerState.IDLE }
            if (found.isEmpty() && err != null) problem = err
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
                            val canTap = !scanning && !transferStarted &&
                                peerStates.values.none { it == PeerState.SENDING } &&
                                state == PeerState.IDLE && payload !is SharePayload.Empty
                            DeviceCell(
                                peer = peer,
                                state = state,
                                clickable = canTap,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        peerStates = peerStates + (peer.id to PeerState.SENDING)
                                        val filePaths: List<String>?
                                        val url: String?
                                        when (payload) {
                                            is SharePayload.Files -> { filePaths = stageFiles(payload.uris); url = null }
                                            is SharePayload.Link -> { filePaths = null; url = payload.url }
                                            SharePayload.Empty -> { filePaths = null; url = null }
                                        }
                                        onHandOffToService(peer, filePaths, url)
                                        transferStarted = true
                                    }
                                },
                            )
                        }
                        // pad the last row so cells keep the same width
                        repeat((4 - peers.size % 4) % 4) { Spacer(Modifier.weight(1f)) }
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
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    val avatar = 60.dp

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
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
            text = peer.displayTitle,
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
            PeerState.IDLE -> ""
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
