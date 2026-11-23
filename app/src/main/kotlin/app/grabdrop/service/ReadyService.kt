package app.grabdrop.service

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.grabdrop.R
import app.grabdrop.camera.HAND_GESTURES_SUPPORTED
import app.grabdrop.camera.HandGesture
import app.grabdrop.camera.HandTracker
import app.grabdrop.core.gesture.GestureEvent
import app.grabdrop.core.node.CatchEvidence
import app.grabdrop.core.node.IncomingOfferState
import app.grabdrop.core.node.IncomingOfferView
import app.grabdrop.graph
import app.grabdrop.ui.Haptics
import app.grabdrop.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Ready mode (see [ReadyRules]): a foreground service that keeps GrabDrop reachable with the app
 * closed, and catches by hand. Started only from GrabDrop on screen (Settings, or the Quick Settings
 * tile, which opens GrabDrop for a moment), because Android lets a service use the camera only if it
 * was started while its app was in front. The camera runs only while a grab is waiting.
 */
class ReadyService : LifecycleService() {
    private var holding = false
    private var tracker: HandTracker? = null
    private var gestures: Job? = null
    private val visible = MutableStateFlow(false)
    private val screenOn = MutableStateFlow(true)
    private val unlocked = MutableStateFlow(true)
    private lateinit var haptics: Haptics

    private val visibility = LifecycleEventObserver { _, _ -> visible.value = appVisible() }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn.value = false
                    unlocked.value = isUnlocked()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn.value = true
                    unlocked.value = isUnlocked()
                }
                Intent.ACTION_USER_PRESENT -> {
                    screenOn.value = true
                    unlocked.value = true
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        haptics = Haptics(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                graph.settings.setReadyMode(false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CATCH -> graph.controller.claimLatest()
            ACTION_NOT_NOW -> waiting()?.let { graph.controller.ignore(it.localId) }
        }
        // A phone without a front camera (or without the permission) is still ready: it catches by the notification's button.
        val camera = cameraGranted() && HAND_GESTURES_SUPPORTED && packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, ongoing(null, watching = false), types(camera))
        } catch (e: Exception) {
            // Android refused (started while GrabDrop was not in front, or no camera permission for a
            // camera service): Ready mode cannot run now. GrabDrop on screen starts it again.
            stopSelf()
            return START_NOT_STICKY
        }
        if (!holding) {
            holding = true
            graph.controller.acquire()
            visible.value = appVisible()
            screenOn.value = getSystemService(PowerManager::class.java)?.isInteractive ?: true
            unlocked.value = isUnlocked()
            ProcessLifecycleOwner.get().lifecycle.addObserver(visibility)
            ContextCompat.registerReceiver(this, screen, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            watch(camera)
        }
        return START_NOT_STICKY
    }

    /** Android 15+ enforces a daily 6-hour cap on dataSync foreground services: stop cleanly instead of crashing. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopCamera()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun watch(camera: Boolean) {
        lifecycleScope.launch {
            // Keyed by the waiting offer's id: the snapshot changes often, the offer seldom.
            combine(graph.controller.ui.map { waitingIn(it.snapshot.incomingOffers)?.localId }.distinctUntilChanged(), visible, screenOn, unlocked) { id, vis, scr, unl ->
                Triple(id, vis, ReadyRules.watches(true, vis, id != null, camera && cameraGranted(), scr, HAND_GESTURES_SUPPORTED, unl))
            }.distinctUntilChanged().collect { (id, vis, want) ->
                val offer = id?.let { waiting()?.takeIf { o -> o.localId == it } }
                if (want) startCamera() else stopCamera()
                val nm = getSystemService(NotificationManager::class.java) ?: return@collect
                nm.notify(NOTIFICATION_ID, ongoing(offer, want))
                if (offer != null && ReadyRules.announces(true, vis, true)) {
                    try {
                        nm.notify(CATCH_NOTIFICATION_ID, announce(offer, want))
                    } catch (e: SecurityException) {
                        // Notifications not allowed: the ongoing one still says it.
                    }
                } else {
                    nm.cancel(CATCH_NOTIFICATION_ID)
                }
            }
        }
    }

    private fun startCamera() {
        val t = tracker ?: HandTracker(this).also { t ->
            tracker = t
            gestures = lifecycleScope.launch { t.events.collect { onGesture(it) } }
        }
        t.setMinHandSize(graph.settings.sensitivity.value.minHandSize)
        t.start(this)
    }

    private fun stopCamera() {
        tracker?.stop()
    }

    private fun onGesture(g: HandGesture) {
        if (g.event != GestureEvent.Release || waiting() == null) return
        if (graph.controller.claimLatest(CatchEvidence(g.sighting.print, g.sighting.reach, g.sighting.look))) haptics.drop()
    }

    private fun waiting(): IncomingOfferView? = waitingIn(graph.controller.ui.value.snapshot.incomingOffers)

    private fun waitingIn(offers: List<IncomingOfferView>) = offers.lastOrNull { it.state == IncomingOfferState.ARMED }

    override fun onDestroy() {
        gestures?.cancel()
        tracker?.close()
        tracker = null
        if (holding) {
            holding = false
            ProcessLifecycleOwner.get().lifecycle.removeObserver(visibility)
            try {
                unregisterReceiver(screen)
            } catch (e: IllegalArgumentException) {
                // Never registered.
            }
            graph.controller.release()
        }
        getSystemService(NotificationManager::class.java)?.cancel(CATCH_NOTIFICATION_ID)
        super.onDestroy()
    }

    private fun appVisible(): Boolean = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun isUnlocked(): Boolean = !(getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: false)

    private fun cameraGranted(): Boolean = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun types(camera: Boolean): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && camera -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        else -> 0
    }

    private fun open(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun action(name: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, ReadyService::class.java).setAction(name), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ongoing(offer: IncomingOfferView?, watching: Boolean) = NotificationCompat.Builder(this, CHANNEL_READY)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.ready_title))
        .setContentText(ReadyRules.status(offer?.from?.name, watching, cameraGranted()))
        .setStyle(NotificationCompat.BigTextStyle().bigText(ReadyRules.status(offer?.from?.name, watching, cameraGranted())))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(open())
        .addAction(0, getString(R.string.ready_stop), action(ACTION_STOP, 1))
        .build()

    private fun announce(offer: IncomingOfferView, watching: Boolean) = NotificationCompat.Builder(this, CHANNEL_CATCH)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.ready_offer_title, offer.from.name))
        .setContentText(if (watching) getString(R.string.ready_offer_hand) else offer.label)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setTimeoutAfter((offer.expiresAtMs - offer.receivedAtMs).coerceAtLeast(1_000))
        .setOnlyAlertOnce(true)
        .setContentIntent(open())
        .setAutoCancel(true)
        .addAction(0, getString(R.string.ready_catch), action(ACTION_CATCH, 2))
        .addAction(0, getString(R.string.ready_not_now), action(ACTION_NOT_NOW, 3))
        .build()

    companion object {
        const val CHANNEL_READY = "ready"
        const val CHANNEL_CATCH = "catch"
        private const val NOTIFICATION_ID = 7
        private const val CATCH_NOTIFICATION_ID = 8
        private const val ACTION_STOP = "app.grabdrop.READY_STOP"
        private const val ACTION_CATCH = "app.grabdrop.READY_CATCH"
        private const val ACTION_NOT_NOW = "app.grabdrop.READY_NOT_NOW"

        /** Starts Ready mode. Call only while GrabDrop is on screen (see the class comment). */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, ReadyService::class.java))
            } catch (e: Exception) {
                // Not allowed right now (GrabDrop not in front): it starts the next time it is.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ReadyService::class.java))
        }

        fun ensureChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_READY, context.getString(R.string.channel_ready), NotificationManager.IMPORTANCE_LOW).apply {
                    description = context.getString(R.string.channel_ready_description)
                    setShowBadge(false)
                },
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_CATCH, context.getString(R.string.channel_catch), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.channel_catch_description)
                },
            )
        }
    }
}
