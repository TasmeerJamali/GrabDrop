package app.grabdrop.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import app.grabdrop.R
import app.grabdrop.core.node.Direction
import app.grabdrop.core.node.TransferState
import app.grabdrop.core.node.TransferView
import app.grabdrop.graph
import app.grabdrop.ui.MainActivity
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

object Notifications {
    const val CHANNEL_TRANSFERS = "transfers"
    const val CHANNEL_RECEIVED = "received"

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TRANSFERS, context.getString(R.string.channel_transfers), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.channel_transfers_description)
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RECEIVED, context.getString(R.string.channel_received), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.channel_received_description)
            },
        )
    }
}

/**
 * Keeps the app alive while files are moving, so a transfer survives the screen turning off or the
 * user switching apps. Stops itself as soon as nothing is in flight.
 */
class TransferService : LifecycleService() {
    private var holding = false

    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_CANCEL) graph.controller.cancelAllTransfers()
        val active = activeTransfers()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, build(active),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (e: Exception) {
            // Android refused a foreground start (app in the background on Android 12+, or the
            // daily data-sync budget is used up). The transfer still runs while the process lives.
            stopSelf()
            return START_NOT_STICKY
        }
        if (!holding) {
            holding = true
            graph.controller.acquire()
            lifecycleScope.launch {
                graph.controller.ui
                    .map { ui -> ui.snapshot.transfers.filter { it.state == TransferState.ACTIVE } }
                    .distinctUntilChanged()
                    .collect { transfers ->
                        if (transfers.isEmpty()) {
                            ServiceCompat.stopForeground(this@TransferService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        } else {
                            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, build(transfers))
                        }
                    }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ enforces a daily 6-hour cap on dataSync foreground services: stop cleanly instead of crashing. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (holding) graph.controller.release()
        holding = false
        super.onDestroy()
    }

    private fun activeTransfers(): List<TransferView> =
        graph.controller.ui.value.snapshot.transfers.filter { it.state == TransferState.ACTIVE }

    private fun build(transfers: List<TransferView>): android.app.Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, TransferService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, Notifications.CHANNEL_TRANSFERS)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notification_cancel), cancel)
        val only = transfers.singleOrNull()
        if (only == null) {
            builder.setContentTitle(getString(R.string.notification_transfers, transfers.size)).setProgress(0, 0, transfers.isNotEmpty())
        } else {
            val title = if (only.direction == Direction.OUTGOING) getString(R.string.notification_sending, only.peer.name)
            else getString(R.string.notification_receiving, only.peer.name)
            builder.setContentTitle(title).setContentText(only.currentItemName ?: only.label)
            if (only.bytesTotal > 0) {
                val pct = ((only.bytesDone * 100) / only.bytesTotal).toInt().coerceIn(0, 100)
                builder.setProgress(100, pct, false)
            } else {
                builder.setProgress(0, 0, true)
            }
        }
        return builder.build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_CANCEL = "app.grabdrop.CANCEL_TRANSFERS"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, TransferService::class.java))
            } catch (e: Exception) {
                // Background start not allowed right now; the transfer continues without it.
            }
        }
    }
}
