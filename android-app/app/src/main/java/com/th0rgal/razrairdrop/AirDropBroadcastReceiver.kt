package com.th0rgal.razrairdrop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaScannerConnection
import android.net.Uri
import java.io.File
import android.media.RingtoneManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume

class AirDropBroadcastReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AirDropReceiver"
        const val ACTION_STATE_CHANGED = "com.th0rgal.razrairdrop.ACTION_STATE_CHANGED"
        /** Something happened to an incoming transfer: what Owly said, as JSON (see its docs/cli-json.md). */
        const val ACTION_EVENT = "com.th0rgal.razrairdrop.ACTION_EVENT"
        const val ACTION_ACCEPT_REQUEST = "com.th0rgal.razrairdrop.ACTION_ACCEPT_REQUEST"
        const val ACTION_DECLINE_REQUEST = "com.th0rgal.razrairdrop.ACTION_DECLINE_REQUEST"
        const val ACTION_DEMO_ISLAND = "com.th0rgal.razrairdrop.ACTION_DEMO_ISLAND"
        private const val EXTRA_REQUEST_ID = "request_id"
        /** A broadcast has to be done within 10 s. */
        private const val SCAN_LIMIT_MS = 8_000L

        /** What the Accept and Decline buttons send. */
        fun answer(context: Context, request: Int, accept: Boolean): Intent =
            Intent(context, AirDropBroadcastReceiver::class.java)
                .setAction(if (accept) ACTION_ACCEPT_REQUEST else ACTION_DECLINE_REQUEST)
                .putExtra(EXTRA_REQUEST_ID, request)

        private const val RECEIVED_CHANNEL_ID = "airdrop_received"
        private const val CHANNEL_ID = "airdrop_incoming"
        private const val NOTIF_ID = 8771
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        when (intent.action) {
            ACTION_EVENT -> {
                fun json(extra: String) = intent.getStringExtra(extra)?.let { runCatching { JSONObject(it) }.getOrNull() }
                val event = json("event") ?: return
                onEvent(appCtx, event, json("request")?.let(IncomingRequest::parse), ask = intent.getStringExtra("mode") == "ask")
                AirDropController.changed()
            }
            ACTION_STATE_CHANGED -> {
                AirDropController.readCachedState()?.let { state ->
                    AirDropBleWake.setDiscoverableActive(appCtx, state.discoverable)
                    if (state.pending == null) NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                    AirDropIslandOverlay.get(appCtx).receiverChanged(state.pending?.id)
                }
                AirDropController.changed()
                AirDropController.requestTileSync(appCtx)
            }
            ACTION_DEMO_ISLAND -> {
                val stage = when (intent.getStringExtra("stage")?.lowercase()) {
                    "ask"      -> AirDropIslandOverlay.Stage.ASK
                    "transfer" -> AirDropIslandOverlay.Stage.TRANSFER
                    "done"     -> AirDropIslandOverlay.Stage.DONE
                    "hide"     -> AirDropIslandOverlay.Stage.HIDDEN
                    else       -> AirDropIslandOverlay.Stage.HIDDEN
                }
                val demoProgress = intent.getIntExtra("progress", -1)
                val demoDetail   = intent.getStringExtra("detail").orEmpty()
                Log.i(TAG, "Demo island stage=$stage progress=$demoProgress detail=$demoDetail")
                val island = AirDropIslandOverlay.get(appCtx)
                if (stage == AirDropIslandOverlay.Stage.HIDDEN) {
                    island.hide()
                } else {
                    island.show(
                        AirDropIslandOverlay.IslandData(
                            sender   = "Thomas's iPhone",
                            fileName = "photo.jpg",
                            stage    = stage,
                            detail   = demoDetail.ifBlank {
                                if (stage == AirDropIslandOverlay.Stage.TRANSFER) "Receiving…" else ""
                            },
                            progress = demoProgress,
                        )
                    )
                }
            }
            ACTION_ACCEPT_REQUEST, ACTION_DECLINE_REQUEST -> {
                val accept = intent.action == ACTION_ACCEPT_REQUEST
                val request = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
                NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                inBackground {
                    val ok = AirDropController.answer(appCtx, request, accept)
                    Log.i(TAG, "answered request $request with accept=$accept: $ok")
                }
            }
        }
    }

    /** Runs what takes longer than a broadcast may block. */
    private fun inBackground(work: suspend () -> Unit) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                work()
            } finally {
                pending.finish()
            }
        }
    }

    private fun onEvent(context: Context, event: JSONObject, request: IncomingRequest?, ask: Boolean) {
        val id = event.optInt("id", -1)
        val sender = request?.sender.orEmpty().ifBlank { "An Apple device" }
        val island = AirDropIslandOverlay.get(context)

        fun show(stage: AirDropIslandOverlay.Stage, detail: String = "", progress: Int = -1) {
            if (!island.hasOverlayPermission()) return
            island.show(
                AirDropIslandOverlay.IslandData(
                    sender = sender,
                    fileName = request?.summary.orEmpty(),
                    stage = stage,
                    detail = detail,
                    progress = progress,
                    request = id,
                )
            )
        }

        when (event.optString("event")) {
            "request" -> {
                PeerNames.put(context, request?.mac, request?.sender.orEmpty())
                AirDropLiveUpdate.forgetFailure(context)
                when {
                    !ask -> show(AirDropIslandOverlay.Stage.TRANSFER, "Receiving…")
                    island.hasOverlayPermission() -> show(AirDropIslandOverlay.Stage.ASK)
                    request != null -> showIncomingNotification(context, request)
                }
            }
            // The sender gave up, or nobody answered.
            "withdrawn" -> {
                island.hideRequest(id)
                NotificationManagerCompat.from(context).cancel(NOTIF_ID)
            }
            "progress" -> {
                val bytes = event.optLong("bytes")
                val total = request?.bytes
                if (total == null) {
                    show(AirDropIslandOverlay.Stage.TRANSFER, megabytes(bytes))
                } else {
                    show(
                        AirDropIslandOverlay.Stage.TRANSFER,
                        "${megabytes(minOf(bytes, total))} / ${megabytes(total)}",
                        // 100 % is for when it's saved.
                        (bytes * 100 / total).toInt().coerceIn(1, 99),
                    )
                }
            }
            "received" -> {
                val paths = event.optJSONArray("paths").strings()
                show(AirDropIslandOverlay.Stage.DONE, progress = 100)
                if (paths.isNotEmpty()) inBackground {
                    showReceivedNotification(context, sender, paths, scan(context, paths))
                }
            }
            "urls" -> {
                val urls = event.optJSONArray("urls").strings()
                show(AirDropIslandOverlay.Stage.DONE, progress = 100)
                urls.forEach { showLinkNotification(context, sender, it) }
                inBackground { urls.forEach { AirDropController.saveLink(sender, it) } }
            }
            "failed" -> {
                val reason = event.optString("reason")
                Log.w(TAG, "receiving from $sender failed: $reason")
                island.hideRequest(id)
                AirDropLiveUpdate.failed(
                    context,
                    "Couldn't receive from $sender",
                    if ("sender left" in reason) "The connection ended before everything had arrived."
                    else reason.replaceFirstChar { it.uppercase() },
                )
            }
        }
    }

    private fun megabytes(bytes: Long): String = when {
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1048576.0)
        bytes >= 1L shl 10 -> "%.1f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    /** Has the gallery and other apps know about new files. The result is the first one's address for them. */
    private suspend fun scan(context: Context, paths: List<String>): Uri? = withTimeoutOrNull(SCAN_LIMIT_MS) {
        suspendCancellableCoroutine { done ->
            var left = paths.size
            var first: Uri? = null
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { path, uri ->
                synchronized(paths) {
                    if (path == paths[0]) first = uri
                    left -= 1
                    if (left == 0 && done.isActive) done.resume(first)
                }
            }
        }
    }

    private fun showIncomingNotification(context: Context, request: IncomingRequest) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Incoming AirDrop Transfers",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Prompts to accept or decline incoming AirDrop transfers in Ask mode"
            enableVibration(true)
            setSound(soundUri, audioAttrs)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "POST_NOTIFICATIONS permission not granted; cannot show incoming request popup")
            return
        }

        val notifTitle = "\u201c${request.sender}\u201d would like to share"
        val notifBody = request.summary

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val acceptIntent = PendingIntent.getBroadcast(
            context,
            1,
            answer(context, request.id, accept = true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val declineIntent = PendingIntent.getBroadcast(
            context,
            2,
            answer(context, request.id, accept = false),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle(notifTitle)
            .setContentText(notifBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notifBody))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(false)
            .setAutoCancel(false)   // keep alive until user acts
            .setContentIntent(openIntent)
            // Decline first (destructive), Accept second (affirmative) — mirrors Apple HIG order
            .addAction(0, "Decline", declineIntent)
            .addAction(0, "Accept", acceptIntent)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIF_ID, notif)
    }

    private fun ensureReceivedChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(RECEIVED_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(RECEIVED_CHANNEL_ID, "Received via AirDrop",
                    NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Files and links received from Apple devices"
                }
            )
        }
    }

    private fun canNotify(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /** One for each transfer. It opens the file, or the list of downloads when there are several. */
    private fun showReceivedNotification(context: Context, sender: String, paths: List<String>, uri: Uri?) {
        if (!canNotify(context)) return
        ensureReceivedChannel(context)
        val names = paths.map { File(it).name }
        val view = if (uri != null && paths.size == 1) {
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, context.contentResolver.getType(uri) ?: "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val tag = paths.first().hashCode()
        val pi = PendingIntent.getActivity(context, tag, view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, RECEIVED_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("AirDrop from $sender")
            .setContentText(names.singleOrNull() ?: "${names.size} files")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (names.size > 1) n.setStyle(NotificationCompat.BigTextStyle().bigText(names.joinToString("\n")))
        NotificationManagerCompat.from(context).notify(tag, n.build())
    }

    private fun showLinkNotification(context: Context, sender: String, url: String) {
        if (!canNotify(context)) return
        ensureReceivedChannel(context)
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(context, url.hashCode(), view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, RECEIVED_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("AirDrop link from $sender")
            .setContentText(url)
            .setStyle(NotificationCompat.BigTextStyle().bigText(url))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        NotificationManagerCompat.from(context).notify(("l" + url).hashCode(), n)
    }
}
