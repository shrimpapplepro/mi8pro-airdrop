package com.th0rgal.razrairdrop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service (connectedDevice type) that runs the actual AirDrop transfer
 * so the user can close ShareActivity immediately after tapping a peer.
 *
 * Start via [AirDropTransferService.startSend], [AirDropTransferService.startSendText] or
 * [AirDropTransferService.startSendUrl].
 */
class AirDropTransferService : Service() {

    companion object {
        private const val TAG = "AirDropTransfer"
        private const val CHANNEL_ID = "airdrop_transfer"
        private const val NOTIF_ID = 8772

        private const val EXTRA_PEER_ID = "peer_id"
        private const val EXTRA_PEER_NAME = "peer_name"
        private const val EXTRA_PEER_MAC = "peer_mac"
        private const val EXTRA_PEER_RSSI = "peer_rssi"
        private const val EXTRA_PEER_VIA_AIRDROP = "peer_via_airdrop"
        private const val EXTRA_PEER_KIND = "peer_kind"
        private const val EXTRA_NAMES = "names"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_URL = "url"

        fun startSend(context: Context, peer: AirDropPeer, uris: List<Uri>, names: List<String>) {
            val intent = intentFor(context, peer).apply {
                // Lets the service read them after the share sheet is gone
                clipData = ClipData(null, arrayOf("*/*"), ClipData.Item(uris.first())).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                putStringArrayListExtra(EXTRA_NAMES, ArrayList(names))
            }
            try {
                context.startForegroundService(Intent(intent).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (_: SecurityException) {
                // The other app didn't let us read one of them. The service finds out which.
                context.startForegroundService(intent)
            }
        }

        fun startSendText(context: Context, peer: AirDropPeer, text: String) {
            context.startForegroundService(intentFor(context, peer).putExtra(EXTRA_TEXT, text))
        }

        fun startSendUrl(context: Context, peer: AirDropPeer, url: String) {
            context.startForegroundService(intentFor(context, peer).putExtra(EXTRA_URL, url))
        }

        private fun intentFor(context: Context, peer: AirDropPeer) =
            Intent(context, AirDropTransferService::class.java).apply {
                putExtra(EXTRA_PEER_ID, peer.id)
                putExtra(EXTRA_PEER_NAME, peer.name)
                putExtra(EXTRA_PEER_MAC, peer.mac)
                peer.rssi?.let { putExtra(EXTRA_PEER_RSSI, it) }
                putExtra(EXTRA_PEER_VIA_AIRDROP, peer.discoveredViaAirDrop)
                putExtra(EXTRA_PEER_KIND, peer.kind.name)
            }
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** Transfers on their way, and those of them whose receiver hasn't answered yet. */
    private var running = 0
    private var asking = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val peerId = intent.getStringExtra(EXTRA_PEER_ID) ?: ""
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: ""
        val peerMac = intent.getStringExtra(EXTRA_PEER_MAC)
        val peerRssi = if (intent.hasExtra(EXTRA_PEER_RSSI)) intent.getIntExtra(EXTRA_PEER_RSSI, 0) else null
        val peerViaAirDrop = intent.getBooleanExtra(EXTRA_PEER_VIA_AIRDROP, false)
        val peerKind = runCatching {
            DeviceKind.valueOf(intent.getStringExtra(EXTRA_PEER_KIND) ?: "OTHER")
        }.getOrDefault(DeviceKind.OTHER)

        val peer = AirDropPeer(
            id = peerId,
            name = peerName,
            mac = peerMac,
            rssi = peerRssi,
            discoveredViaAirDrop = peerViaAirDrop,
            kind = peerKind,
        )

        val uris = intent.clipData?.run { List(itemCount) { getItemAt(it).uri } }.orEmpty()
        val names = intent.getStringArrayListExtra(EXTRA_NAMES).orEmpty()
        val text = intent.getStringExtra(EXTRA_TEXT)
        val url = intent.getStringExtra(EXTRA_URL)

        val displayName = peerName.ifBlank { peerMac ?: peerId }
        AirDropLiveUpdate.forgetFailure(this)
        startFg("Sending to $displayName\u2026")

        // Show Dynamic Island compact pill if overlay permission is granted
        val island = AirDropIslandOverlay.get(applicationContext)
        if (island.hasOverlayPermission()) {
            island.show(
                AirDropIslandOverlay.IslandData(
                    sender = displayName,
                    stage = AirDropIslandOverlay.Stage.TRANSFER,
                    detail = "Sending to $displayName\u2026",
                    progress = -1,
                )
            )
        }

        running++
        asking++
        AirDropBleWake.setSendActive(this, true)
        val radio = AirDropRadio.lease()
        scope.launch {
            var result = SendEvent.Done(false, "There was nothing to send.")
            var answered = false
            // Once it has our request, the receiver no longer depends on the Bluetooth nudge.
            fun answered() {
                if (answered) return
                answered = true
                if (--asking == 0) AirDropBleWake.setSendActive(applicationContext, false)
            }
            fun show(detail: String, progress: Int) {
                if (island.hasOverlayPermission()) island.show(
                    AirDropIslandOverlay.IslandData(
                        sender = displayName,
                        stage = AirDropIslandOverlay.Stage.TRANSFER,
                        detail = detail,
                        progress = progress,
                    )
                )
            }

            val dir = if (url == null) ShareFiles.newDir(applicationContext) else null
            val files = try {
                when {
                    dir == null -> emptyList()
                    text != null -> ShareFiles.write(text, dir)
                    else -> ShareFiles.copy(applicationContext, uris, names, dir)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {   // no space left, or not ours to read
                Log.w(TAG, "can't prepare the files", e)
                null
            }
            val state = radio.state()
            if (files == null) {
                result = SendEvent.Done(false, "The files couldn't be read or copied.")
            } else if (!state.radioRunning) {
                result = SendEvent.Done(false, state.lastError.ifBlank { "AirDrop isn't available on this phone" })
            } else if (files.isNotEmpty() || url != null) {
                var percent = -1
                AirDropController.send(peer, files, url).collect { event ->
                    when (event) {
                        SendEvent.Asking -> show("Waiting for $displayName\u2026", -1)
                        SendEvent.Accepted -> {
                            answered()
                            show("Sending to $displayName\u2026", -1)
                        }
                        is SendEvent.Progress -> {
                            // 100 % is for when it has said so.
                            val now = if (event.total > 0) (event.bytes * 100 / event.total).toInt().coerceIn(0, 99) else -1
                            if (now != percent) show("Sending to $displayName\u2026", now)
                            percent = now
                        }
                        is SendEvent.Done -> result = event
                    }
                }
            }
            answered()
            radio.close()
            dir?.let(ShareFiles::delete)

            // Update Dynamic Island / Live Update to done/failed
            if (island.hasOverlayPermission()) {
                if (result.ok) {
                    island.show(
                        AirDropIslandOverlay.IslandData(
                            sender = displayName,
                            stage = AirDropIslandOverlay.Stage.DONE,
                            detail = "Sent to $displayName",
                            progress = 100,
                        )
                    )
                } else {
                    island.hide()
                    AirDropLiveUpdate.failed(applicationContext, "Couldn't send to $displayName", result.message)
                }
            }

            if (!AirDropLiveUpdate.supported) updateNotificationDone(displayName, result)
            // The Live Update is the service's and goes with it, so that stays until "Sent" has been
            // seen. Detaching it can bring back what it said before, and it ignores our cancel().
            else if (result.ok) delay(AirDropIslandOverlay.DONE_MS)
            // Not stopSelf(startId): that would end the others when the newest is done first.
            if (--running == 0) stopSelf()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        if (asking > 0) AirDropBleWake.setSendActive(this, false)
        scope.cancel()
    }

    // ── Notification helpers ──────────────────────────────────────────────────

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "AirDrop Transfer Progress",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Live transfer progress for outgoing AirDrop sends"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun startFg(contentText: String) {
        if (AirDropLiveUpdate.supported) {
            // The Live Update itself is the foreground notification (one notification, not two).
            val live = AirDropLiveUpdate.build(
                this,
                AirDropIslandOverlay.IslandData(
                    stage = AirDropIslandOverlay.Stage.TRANSFER,
                    detail = contentText,
                    progress = -1,
                ),
                sending = true,
            )
            startForeground(AirDropLiveUpdate.NOTIF_ID, live, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            return
        }
        val notif = buildProgressNotif(contentText, ongoing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotificationDone(displayName: String, result: SendEvent.Done) {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return
        val text = if (result.ok) "Sent to $displayName" else "Failed: ${result.message.take(80)}"
        val notif = buildProgressNotif(text, ongoing = false)
        NotificationManagerCompat.from(this).notify(NOTIF_ID, notif)
    }

    private fun buildProgressNotif(contentText: String, ongoing: Boolean): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle("AirDrop")
            .setContentText(contentText)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, ongoing)        // indeterminate while in-flight
            .setContentIntent(tapIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }
}
