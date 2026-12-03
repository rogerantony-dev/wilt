package com.rogerantony.wilt

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import expo.modules.wiltnative.Surfaces
import expo.modules.wiltnative.UsageGuard

/**
 * Standard mode: guards whole apps without the Accessibility service, so
 * payment apps that refuse to work beside one (Google Pay) keep working.
 *
 * It reads the system's usage-events log once a second for the app in front
 * (the latest ACTIVITY_RESUMED) and drives the shared [GuardEngine] with it:
 * a guarded app in front counts with the pill up, or goes to the home screen
 * when blocking; anything else drops every overlay. Instagram and YouTube are
 * guarded whole when any of their parts is (it can't see which part is up),
 * and Reel and Short counts are not collected.
 *
 * Runs only while [UsageGuard.shouldRun]: Usage access and the overlay
 * permission granted, and Wilt's accessibility service (Precise mode) off.
 * Each tick checks that again and stops when it no longer holds. A foreground
 * service (type specialUse), so Samsung's background freezer and Android's
 * background limits leave the poll alone; its notification sits silent at
 * the bottom of the shade.
 */
class UsageGuardService : Service() {

    private companion object {
        const val TAG = GuardEngine.TAG
        const val CHANNEL_ID = "wilt_guard"
        const val NOTIFICATION_ID = 7041
        const val POLL_MS = 1000L
        /** How far back the first look goes for the app already in front. */
        const val SEED_MS = 60 * 60 * 1000L
        /** Each look overlaps the last a little so an event on the boundary is never missed. */
        const val OVERLAP_MS = 2000L
    }

    private val engine by lazy {
        GuardEngine(this, object : GuardEngine.Host {
            override fun goHome() = goHomeScreen()
            // No Back without Accessibility: out of the app instead.
            override fun goBack() = goHomeScreen()
        })
    }
    private val handler get() = engine.mainHandler

    // The usage-events query and the permission checks run off the main
    // thread, which is also Wilt's UI thread while the app is open; only the
    // decision comes back to the main thread, where the engine lives.
    private val pollThread = HandlerThread("wilt-usage-poll").apply { start() }
    private val pollHandler = Handler(pollThread.looper)

    /** The package most recently brought to the front, from usage events. Poll thread only. */
    private var front: String? = null
    /** The guarded app the engine was last told is in front, or null. Main thread only. */
    private var inside: String? = null
    private var lastPollAt = 0L
    @Volatile private var polling = false

    // Each start gets its own number, so a look still running from before a
    // quick screen off and on cannot carry on beside the new chain.
    @Volatile private var pollRun = 0

    private fun tick(run: Int) {
        if (!polling || run != pollRun) return
        runCatching { look() }.onFailure { Log.w(TAG, "usage poll failed", it) }
        if (polling && run == pollRun) pollHandler.postDelayed({ tick(run) }, POLL_MS)
    }

    // Screen off: pull everything and stop polling. Screen on: look again.
    // Only a registered receiver hears these, so it lives as long as the service.
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> { stopPolling(); leave() }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> startPolling()
            }
        }
    }
    private var screenReceiverOn = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        UsageGuard.running = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, filter)
            }
            screenReceiverOn = true
        }.onFailure { Log.w(TAG, "could not watch the screen", it) }
        engine.watchInstalls()
        // Work out the payment apps now so the first look already has the full list.
        PaymentPause.detectInBackground(this)
        engine.ensureToday()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService must be answered with startForeground, even
        // when the service is about to stop again.
        if (!goForeground()) { stopSelf(); return START_NOT_STICKY }
        if (!UsageGuard.shouldRun(this)) {
            Log.d(TAG, "usage guard not needed; stopping")
            stopSelf()
            return START_NOT_STICKY
        }
        startPolling()
        return START_STICKY
    }

    override fun onDestroy() {
        stopPolling()
        pollThread.quitSafely()
        leave()
        // No window may outlive the service.
        engine.release()
        if (screenReceiverOn) runCatching { unregisterReceiver(screenReceiver) }
        screenReceiverOn = false
        UsageGuard.running = false
        Log.d(TAG, "usage guard stopped")
        super.onDestroy()
    }

    private fun goForeground(): Boolean = runCatching {
        val notification = notification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    }.onFailure { Log.w(TAG, "could not start the usage guard in the foreground", it) }
        .getOrDefault(false)

    private fun notification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Wilt is on", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Shown while Wilt watches the apps you picked."
                    setShowBadge(false)
                }
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        }
        builder
            .setSmallIcon(R.drawable.wilt_stat)
            .setContentTitle("Wilt is on.")
            .setContentText("Watching the apps you picked.")
            .setOngoing(true)
            .setShowWhen(false)
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this, NOTIFICATION_ID, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        }
        return builder.build()
    }

    // --- Polling ----------------------------------------------------------------

    private fun startPolling() {
        if (polling) return
        if (!engine.isScreenOn()) return
        polling = true
        val run = ++pollRun
        pollHandler.removeCallbacksAndMessages(null)
        pollHandler.post {
            val now = System.currentTimeMillis()
            // The app already in front when we start (a boot, a restart, the
            // screen coming on): where the last hour of events leaves off.
            replayEvents(now - SEED_MS, now)
            lastPollAt = now
            tick(run)
        }
    }

    private fun stopPolling() {
        polling = false
        pollHandler.removeCallbacksAndMessages(null)
    }

    /** Poll thread: what is in front, and may Standard mode still run. */
    private fun look() {
        val should = UsageGuard.shouldRun(this)
        val now = System.currentTimeMillis()
        if (should) {
            replayEvents(lastPollAt - OVERLAP_MS, now)
            lastPollAt = now
        }
        val pkg = front
        // On the lock screen nothing is being used, whatever was last in front.
        val locked = (getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        val payment = pkg != null && PaymentPause.isPaymentApp(this, pkg)
        handler.post { if (polling) decide(should, if (locked) null else pkg, payment) }
    }

    /** Main thread: drive the engine with what [look] found. */
    private fun decide(should: Boolean, pkg: String?, payment: Boolean) {
        // Roll the day over every tick, so a day with no guarded app still archives.
        engine.ensureToday()
        // Precise mode switched on, or Usage access or the overlay taken away.
        if (!should) {
            Log.i(TAG, "usage guard no longer needed; stopping")
            stopPolling()
            leave()
            stopSelf()
            return
        }
        when {
            pkg == null -> leave()
            // A payment app: never counted, never blocked, nothing drawn over it.
            payment -> leave()
            guardedWhole(pkg) -> {
                // On entry, and again while blocking (so crossing the limit
                // inside sends you home) or if the pill went missing.
                if (pkg != inside || engine.isBlockingNow() || !engine.overlayShown) {
                    if (pkg != inside) Log.d(TAG, "usage guard: $pkg in front")
                    inside = pkg
                    engine.onWholeApp(pkg)
                }
            }
            else -> leave()
        }
    }

    /** Nothing guarded in front: drop the overlays once, not every tick. */
    private fun leave() {
        if (inside == null && !engine.isActive()) return
        inside?.let { Log.d(TAG, "usage guard: left $it") }
        inside = null
        engine.onLeft()
    }

    /**
     * Standard mode guards an app whole: Instagram or YouTube when any of its
     * parts is guarded, an added app when it is guarded.
     */
    private fun guardedWhole(pkg: String): Boolean = when (pkg) {
        GuardEngine.INSTAGRAM -> Surfaces.isAnyGuarded(engine.prefs, Surfaces.INSTAGRAM)
        GuardEngine.YOUTUBE -> Surfaces.isAnyGuarded(engine.prefs, Surfaces.YOUTUBE)
        else -> Surfaces.isCustomGuarded(engine.prefs, pkg)
    }

    /**
     * Replay the usage events in [from, to] onto [front]: an activity brought
     * forward makes its app the one in front, and the front app's activity
     * going to the back with nothing following means nothing we can see is in
     * front. That second half matters when the next app is one whose events
     * this user is not shown (another profile, a secure folder): without it
     * the pill would stay up over that app. Moving between two screens of one
     * app pauses the old before resuming the new, so it ends on the app again.
     */
    private fun replayEvents(from: Long, to: Long) {
        val usage = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
        val events = runCatching { usage.queryEvents(from.coerceAtLeast(0L), to) }.getOrNull() ?: return
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            // ACTIVITY_RESUMED / ACTIVITY_PAUSED on Android 10+, the same values
            // as MOVE_TO_FOREGROUND / MOVE_TO_BACKGROUND before it.
            @Suppress("DEPRECATION")
            when (event.eventType) {
                UsageEvents.Event.MOVE_TO_FOREGROUND -> front = event.packageName
                UsageEvents.Event.MOVE_TO_BACKGROUND -> if (event.packageName == front) front = null
            }
        }
    }

    /**
     * The home screen, as an activity start: Standard mode has no global
     * actions. Allowed from the background because the overlay permission is
     * granted (and Standard mode needs it anyway).
     */
    private fun goHomeScreen() {
        val home = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(home) }.onFailure { Log.w(TAG, "could not go home", it) }
    }
}
