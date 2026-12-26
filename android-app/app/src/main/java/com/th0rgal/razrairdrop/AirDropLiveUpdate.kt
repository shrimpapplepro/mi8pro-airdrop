package com.th0rgal.razrairdrop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Android 16+ Live Updates: one promoted ongoing notification with ProgressStyle.
 * SystemUI shows it as a status-bar chip (short critical text) and pins it at the
 * top of the shade / lock screen. Replaces the overlay pill on API 36+.
 *
 * Stages map from [AirDropIslandOverlay.IslandData]:
 *  ASK      -> heads-up "<sender> would like to share" with Decline / Accept
 *  TRANSFER -> progress bar (indeterminate when progress < 0), chip shows "42%"
 *  DONE     -> full bar + "Received"/"Sent", auto-dismissed after a few seconds
 *  HIDDEN   -> cancelled
 */
object AirDropLiveUpdate {
    private const val TAG = "AirDropLive"
    const val NOTIF_ID = 8790
    private const val FAILED_ID = 8791
    private const val CH_LIVE = "airdrop_live"
    private const val CH_ASK = "airdrop_live_ask"
    private const val BLUE = 0xFF0A84FF.toInt()
    private const val GREEN = 0xFF30D158.toInt()

    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA

    fun show(context: Context, data: AirDropIslandOverlay.IslandData) {
        if (!supported) return
        val ctx = context.applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (data.stage == AirDropIslandOverlay.Stage.HIDDEN) { hide(ctx); return }
        runCatching { nm.notify(NOTIF_ID, build(ctx, data)) }
            .onFailure { Log.w(TAG, "notify failed", it) }
    }

    /** Replace the Live Update with a plain, dismissable notification, such as "Couldn't send to …". */
    fun failed(context: Context, title: String, reason: String) {
        if (!supported) return
        val ctx = context.applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        ensureChannels(ctx)
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, CH_LIVE)
            .setSmallIcon(Icon.createWithResource(ctx, R.drawable.ic_qs_airdrop))
            .setColor(0xFFFF453A.toInt())
            .setContentTitle(title)
            .setContentText(reason)
            .setStyle(Notification.BigTextStyle().bigText(reason))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_ERROR)
            .build()
        nm.cancel(NOTIF_ID)
        nm.notify(FAILED_ID, n)
    }

    /** Another transfer starts: how the last one failed is old news. */
    fun forgetFailure(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(FAILED_ID)
    }

    fun hide(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    fun build(context: Context, d: AirDropIslandOverlay.IslandData, sending: Boolean = false): Notification {
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        val icon = Icon.createWithResource(context, R.drawable.ic_qs_airdrop)
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val who = d.sender.ifBlank { "Nearby device" }

        val b = Notification.Builder(context, if (d.stage == AirDropIslandOverlay.Stage.ASK) CH_ASK else CH_LIVE)
            .setSmallIcon(icon)
            .setColor(BLUE)
            .setContentIntent(open)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            // Notification.EXTRA_REQUEST_PROMOTED_ONGOING (setter only exists from API 36.1)
            .addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })

        when (d.stage) {
            AirDropIslandOverlay.Stage.ASK -> {
                b.setContentTitle("$who would like to share")
                    .setContentText(d.fileName.ifBlank { "A file" })
                    .setShortCriticalText("AirDrop")
                    .setCategory(Notification.CATEGORY_CALL)
                    .setOnlyAlertOnce(false)
                    .setStyle(Notification.BigTextStyle().bigText(d.fileName.ifBlank { "A file" }))
                    .addAction(
                        Notification.Action.Builder(icon, "Decline", answer(context, d.request, accept = false)).build()
                    )
                    .addAction(
                        Notification.Action.Builder(icon, "Accept", answer(context, d.request, accept = true))
                            .setAuthenticationRequired(true)   // on the lock screen, unlock first
                            .build()
                    )
            }
            AirDropIslandOverlay.Stage.TRANSFER -> {
                val pct = d.progress
                b.setContentTitle(d.detail.ifBlank { if (sending) "Sending to $who" else "Receiving from $who" })
                    .setContentText(d.fileName.ifBlank { who })
                    .setShortCriticalText(if (pct in 0..100) "$pct%" else "AirDrop")
                    .setCategory(Notification.CATEGORY_PROGRESS)
                    .setOnlyAlertOnce(true)
                    .setStyle(progressStyle(icon, pct, BLUE))
            }
            AirDropIslandOverlay.Stage.DONE -> {
                b.setContentTitle(d.detail.ifBlank { if (sending) "Sent to $who" else "Received from $who" })
                    .setContentText(d.fileName.ifBlank { who })
                    .setShortCriticalText("Done")
                    .setCategory(Notification.CATEGORY_PROGRESS)
                    .setOnlyAlertOnce(true)
                    .setStyle(progressStyle(icon, 100, GREEN))
                    .setTimeoutAfter(4000)
            }
            AirDropIslandOverlay.Stage.HIDDEN -> {}
        }
        val n = b.build()
        if (nm != null && !nm.canPostPromotedNotifications()) {
            Log.w(TAG, "Live Updates disabled for this app in settings; posting as a normal notification")
        }
        return n
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun progressStyle(tracker: Icon, pct: Int, color: Int): Notification.ProgressStyle =
        Notification.ProgressStyle()
            .setStyledByProgress(true)   // track after the tracker is dimmed
            .setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(color)))
            .setProgressTrackerIcon(tracker)
            .apply {
                if (pct in 0..100) setProgress(pct) else setProgressIndeterminate(true)
            }

    private fun answer(context: Context, request: Int, accept: Boolean): PendingIntent =
        PendingIntent.getBroadcast(
            context, if (accept) 1 else 2,
            AirDropBroadcastReceiver.answer(context, request, accept),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH_LIVE) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CH_LIVE, "AirDrop transfers", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Live progress while sending or receiving"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
        if (nm.getNotificationChannel(CH_ASK) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CH_ASK, "AirDrop requests", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Accept or decline incoming AirDrop"
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
    }
}
