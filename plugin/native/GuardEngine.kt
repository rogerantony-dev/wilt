package com.rogerantony.wilt

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import expo.modules.wiltnative.Closet
import expo.modules.wiltnative.Surfaces
import org.json.JSONObject

/**
 * The half of guarding that needs only a Context, shared by both ways Wilt
 * watches: the accessibility service (Precise mode) and the usage-events
 * foreground service (Standard mode). It owns the day's accounting and its
 * rollover, the time ticker, the pill, the nudge and limit sheets, the widget
 * push, and keeping out of a wholly guarded app. The host service decides what
 * is on screen and drives it; [Host] is the little it must do for the engine.
 *
 * Moved out of ReelAccessibilityService; every overlay here is a
 * TYPE_APPLICATION_OVERLAY window, so it works from any Context.
 */
class GuardEngine(private val ctx: Context, private val host: Host) {

    interface Host {
        /** Leave the app in front for the home screen. */
        fun goHome()
        /** Step back out of a full-screen player. Standard mode goes home instead. */
        fun goBack()
        /**
         * The pill's watchdog, run on the engine's clock while the pill is up:
         * true while it should stay (keep polling), false once it was pulled.
         * Standard mode's own poll does this job, so it stops at once there.
         */
        fun refreshPill(): Boolean = false
    }

    companion object {
        /** Sparse logcat tag: window switches, payment apps, filter changes. */
        const val TAG = "Wilt"
        const val INSTAGRAM = "com.instagram.android"
        const val YOUTUBE = "com.google.android.youtube"

        // When true the pill always shows while Instagram is foreground and prints
        // what the detector sees (in-reels flag, sampled view-ids, signature). Flip
        // to true only for a tuning build — it's noisy and not for real use.
        const val DEBUG = false
    }

    private val instagramPackage = INSTAGRAM
    private val youtubePackage = YOUTUBE
    private val debug = DEBUG

    /** Daily limit in minutes — user-set, read live from prefs (mirrors dashboard + widget). */
    /** Daily limit in effect today; a raise queued for today counts even before rollover. */
    fun limitMinutes(): Int {
        val pending = prefs.getInt("pendingLimit", 0)
        val pendingDate = prefs.getString("pendingLimitDate", null)
        if (pending in 5..240 && pendingDate != null && today() >= pendingDate) return pending
        return prefs.getInt("limitMinutes", 30).coerceIn(5, 240)
    }

    internal val windowManager: WindowManager? by lazy {
        ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    }
    private var pill: View? = null
    private var catView: FrameLayout? = null
    private var pillLabel: TextView? = null
    internal var overlayShown = false
        private set

    // Nudge state. nudgeModalShown freezes the time ticker while a modal is up;
    // sittingSeconds measures one unbroken reel sitting; wasOnReel tracks the
    // not-on-reel → on-reel transition so entry triggers fire once per entry.
    internal var nudgeModalShown = false
        private set
    internal var sittingSeconds = 0
        private set
    internal var wasOnReel = false
    private val nudgeCooldownMs = 20 * 60 * 1000L
    private var nudgeModal: View? = null
    private var nudgeCountdown: Runnable? = null
    private val nudgeHardKeys = setOf("latenight", "morning", "workhours")

    // Per-platform counting de-dup. Each distinct full-screen reel/short is keyed
    // by its on-screen text; keys are compared by word-overlap (not equality) so a
    // caption finishing loading a frame later still reads as the same item and
    // counts once, and a bounded list of keys seen today stops a recount when you
    // scroll back. Reels and shorts keep separate counts; the timer is shared.
    internal class Counter(val countPref: String) {
        var lastKey: String? = null
        val recent = ArrayDeque<String>() // newest first, capped at 50
    }
    internal val reelCounter = Counter("count")
    internal val shortCounter = Counter("shortsCount")
    private var seenKeysDate: String? = null
    // Block mode: throttle the auto-back so one item isn't backed out repeatedly.
    private var lastBackAt = 0L
    // Throttle home-screen widget pushes so the 1s time ticker doesn't spam
    // RemoteViews updates; a changed count still forces an immediate refresh.
    private var lastWidgetUpdateAt = 0L

    // Time-on-reels meter: a 1s ticker accrues real wall-clock seconds while a reel is
    // up, so the pill shows measured minutes. Tears down when the screen is off; stopped
    // by the event handler the moment you leave a reel.
    private var reelTimerRunning = false
    private val reelTimeTicker = object : Runnable {
        override fun run() {
            // Screen off → pull the pill, don't just pause. The pill's watchdog
            // (pillTicker) also stops on screen-off, and no accessibility event fires
            // outside Instagram/YouTube (the service is package-filtered) — so if this
            // ticker kept re-rendering instead, the pill would survive the lock and
            // reappear over the home screen / another app on unlock, with nothing left
            // to clear it. If still on a reel after unlock, the next IG/YT event rebuilds.
            if (!isScreenOn()) { hideOverlay(); return }
            addSeconds(1)
            render()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    // Pill upkeep on our OWN clock (same pattern as the cover): once the pill is up,
    // this polls and pulls it the instant you're no longer on a reel — switching tabs
    // or leaving IG/YT — without waiting on IG's events (which go silent at rest).
    private var pillTickerRunning = false
    private val pillTickMs = 250L
    private val pillTicker = object : Runnable {
        override fun run() {
            if (!isScreenOn()) { pillTickerRunning = false; return }
            val keep = runCatching { host.refreshPill() }.getOrDefault(true)
            if (keep) mainHandler.postDelayed(this, pillTickMs)
            else pillTickerRunning = false
        }
    }


    val prefs: SharedPreferences by lazy {
        ctx.getSharedPreferences("wilt_reels", Context.MODE_PRIVATE)
    }

    internal val mainHandler = Handler(Looper.getMainLooper())

    // An app installed or removed may be a payment app; detect again lazily.
    private var installsReceiver: android.content.BroadcastReceiver? = null

    internal fun watchInstalls() {
        if (installsReceiver != null) return
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: android.content.Intent?) {
                PaymentPause.forget(ctx)
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_PACKAGE_ADDED)
            addAction(android.content.Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(receiver, filter)
            }
            installsReceiver = receiver
        }.onFailure { Log.w(TAG, "could not watch installs", it) }
    }

    /**
     * A wholly guarded app is in front: bounce it home when blocking, else count
     * it with the pill up. An app the user added to the Apps sheet is guarded
     * whole: Block keeps you out, Guilt counts all of it with the pill up, like
     * a reel. In Precise mode this is driven by window-switch events alone (plus
     * the pill ticker), so an added app never turns on the content-event stream
     * Instagram/YouTube need.
     */
    fun onWholeApp(pkg: String) {
        lastTrackedPkg = pkg
        if (isBlockingNow()) { bounceHome(pkg); return }
        wasOnReel = true
        startReelTimer()
        render()
        startPillTicker()
    }

    /** Nothing guarded is in front: drop every overlay, stop the timer, refresh the widget. */
    fun onLeft() {
        stopReelTimer()
        hideOverlay()
        hideNudgeModal()
        reelCounter.lastKey = null
        shortCounter.lastKey = null
        // Likely heading back to the home screen — make the widget current.
        updateWidget(force = true)
    }

    /** Any window of the engine's is attached, or its timer is running. */
    internal fun isActive(): Boolean = overlayShown || nudgeModalShown || reelTimerRunning

    /** Remove every window and callback; called from onUnbind / onDestroy. */
    fun release() {
        stopReelTimer()
        stopPillTicker()
        hideOverlay()
        hideNudgeModal()
        installsReceiver?.let { runCatching { ctx.unregisterReceiver(it) } }
        installsReceiver = null
        mainHandler.removeCallbacksAndMessages(null)
    }

    internal fun startPillTicker() {
        if (pillTickerRunning) return
        pillTickerRunning = true
        mainHandler.postDelayed(pillTicker, pillTickMs)
    }

    private fun stopPillTicker() {
        pillTickerRunning = false
        mainHandler.removeCallbacks(pillTicker)
    }

    // Last surface written to logcat, so the log shows changes rather than every event.
    private var lastSurfaceLog: String? = null

    /**
     * Log a change of surface (a guarded one, a block, or none). [detail] is
     * only built when the label changed (it may walk the node tree).
     */
    internal fun logSurface(label: String, detail: () -> String = { "" }) {
        if (label == lastSurfaceLog) return
        lastSurfaceLog = label
        Log.d(TAG, "surface $label${detail()}")
    }

    fun currentMode(): String = prefs.getString("mode", "guilt") ?: "guilt"

    /** An app's name for copy: "Instagram", "YouTube", or an added app's label. */
    fun appLabel(pkg: String?): String = when (pkg) {
        instagramPackage, null -> "Instagram"
        youtubePackage -> "YouTube"
        else -> runCatching {
            ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault("this app")
    }

    private var lastHomeAt = 0L

    /**
     * Keep out of a wholly guarded app: straight to the home screen, with a
     * short system note rather than an overlay (nothing of ours may stay drawn
     * outside a guarded app). Throttled so one launch bounces once.
     */
    fun bounceHome(pkg: String) {
        val now = System.currentTimeMillis()
        if (now - lastHomeAt < 1500L) return
        lastHomeAt = now
        logSurface("blocked whole $pkg")
        hideOverlay()
        // The host drops any covers of its own before it goes.
        host.goHome()
        val app = appLabel(pkg)
        val note = if (currentMode() == "block") "$app is blocked." else "$app is walled off till midnight."
        runCatching { Toast.makeText(ctx, note, Toast.LENGTH_SHORT).show() }
    }

    // --- Auto-block at the daily limit ----------------------------------------
    /** Extra minutes granted today via the "1 more minute" button (on the dashboard). */
    private fun extraMinutes(): Int = prefs.getInt("extraMinutes", 0)

    /** Guilt user is over the daily limit (plus any granted grace): reels are bounced. */
    private fun autoBlocking(): Boolean {
        if (currentMode() != "guilt") return false
        return currentSeconds() >= (limitMinutes() + extraMinutes()) * 60
    }

    /** Reels should be bounced right now: manual Block, or auto-block at the limit. */
    fun isBlockingNow(): Boolean = currentMode() == "block" || autoBlocking()

    /** Throttled Back-press used to bounce the user out of a full-screen reel/short. */
    /** A Back bounce would fire now (not throttled). */
    internal fun backDue(): Boolean = System.currentTimeMillis() - lastBackAt > 1200L

    /** Pause whatever is playing, via the media-session pause key. */
    internal fun pauseMedia() {
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
        val t = android.os.SystemClock.uptimeMillis()
        runCatching {
            audio.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            audio.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        }
        Log.d(TAG, "paused media before bouncing a video")
    }

    internal fun backThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastBackAt > 1200L) {
            lastBackAt = now
            host.goBack()
            bounceFeltPending = true
        }
    }

    // Set by a real Back bounce; the "Blocked" pill plays it once it is up, so
    // each bounce is felt once however many events re-render the pill.
    private var bounceFeltPending = false

    /**
     * Count this item (reel or short, identified by [key]) into [counter] unless
     * we've already counted it today. A null key means labels haven't loaded yet,
     * so we wait for a later event. Keys are matched by word-overlap so a
     * still-loading caption doesn't double-count, and scrolling back doesn't recount.
     */
    internal fun countItem(counter: Counter, key: String?) {
        val today = today()
        if (seenKeysDate != today) {
            seenKeysDate = today
            reelCounter.recent.clear(); reelCounter.lastKey = null
            shortCounter.recent.clear(); shortCounter.lastKey = null
        }
        if (key == null) return
        // Same item as the last event (its caption may have just finished loading,
        // growing the key) — adopt the fuller key but don't recount.
        counter.lastKey?.let { if (overlap(key, it) >= 0.9f) { counter.lastKey = key; return } }
        counter.lastKey = key
        // Scrolled back to an item already counted today.
        if (counter.recent.any { overlap(key, it) >= 0.9f }) return
        counter.recent.addFirst(key)
        while (counter.recent.size > 50) counter.recent.removeLast()
        incrementPref(counter.countPref)
    }

    /** Fraction of the smaller key's words shared with the other (0f..1f). */
    private fun overlap(a: String, b: String): Float {
        val wa = a.lowercase(Locale.US).split(' ', '|').filterTo(HashSet()) { it.isNotBlank() }
        val wb = b.lowercase(Locale.US).split(' ', '|').filterTo(HashSet()) { it.isNotBlank() }
        if (wa.isEmpty() || wb.isEmpty()) return if (a == b) 1f else 0f
        val shared = wa.count { it in wb }
        return shared.toFloat() / minOf(wa.size, wb.size)
    }

    // --- Counting + daily reset ------------------------------------------------

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** Roll the reel count, the short count, and the shared timer over at midnight. */
    fun ensureToday() {
        val today = today()
        val storedDate = prefs.getString("date", null)
        if (storedDate != today) {
            // Archive the finishing day into history before we zero it, so the
            // graph keeps it. Every day the service ran is stored, empty ones
            // too: a day with no scrolling is the best day and pays 50 coins.
            // Use the raw stored limit so a raise queued for the new day
            // doesn't retroactively raise yesterday's.
            if (storedDate != null) {
                val seconds = prefs.getInt("seconds", 0)
                val count = prefs.getInt("count", 0)
                val shorts = prefs.getInt("shortsCount", 0)
                val finishingLimit = prefs.getInt("limitMinutes", 30).coerceIn(5, 240)
                archiveDay(storedDate, seconds, count, shorts, finishingLimit)
            }
            val editor = prefs.edit()
                .putString("date", today)
                .putInt("count", 0)
                .putInt("shortsCount", 0)
                .putInt("seconds", 0)
                .remove("nudgeFiredToday")
                .remove("extraMinutes") // grace resets each day
            // Promote a queued limit raise now that its day has arrived.
            val pending = prefs.getInt("pendingLimit", 0)
            val pendingDate = prefs.getString("pendingLimitDate", null)
            if (pending in 5..240 && pendingDate != null && today >= pendingDate) {
                editor.putInt("limitMinutes", pending)
                    .remove("pendingLimit")
                    .remove("pendingLimitDate")
            }
            editor.apply()
            // Toggles switched off yesterday stop being guarded from today.
            Surfaces.promote(prefs)
        }
    }

    /** Fold one finished day's totals into the persisted history JSON map. */
    private fun archiveDay(date: String, seconds: Int, count: Int, shorts: Int, limitMinutes: Int) {
        val history = runCatching {
            JSONObject(prefs.getString("history", "{}") ?: "{}")
        }.getOrElse { JSONObject() }
        history.put(
            date,
            JSONObject()
                .put("seconds", seconds)
                .put("count", count)
                .put("shorts", shorts)
                .put("limitMinutes", limitMinutes),
        )
        prefs.edit().putString("history", history.toString()).apply()
    }

    // --- Nudge selection -------------------------------------------------------

    /** "yyyy-MM-dd" for today minus [offsetDays], device-local — matches today(). */
    private fun dayKey(offsetDays: Int): String {
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.DAY_OF_YEAR, -offsetDays)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    private fun archivedSeconds(date: String): Int {
        val json = runCatching {
            JSONObject(prefs.getString("history", "{}") ?: "{}")
        }.getOrElse { JSONObject() }
        return json.optJSONObject(date)?.optInt("seconds") ?: 0
    }

    /** Yesterday's archived reel/short seconds (0 if none recorded). */
    private fun yesterdaySeconds(): Int = archivedSeconds(dayKey(1))

    /** Rolling 7-day seconds: today's live counter + the last 6 archived days. */
    private fun weekSeconds(): Int {
        var total = currentSeconds()
        for (i in 1..6) total += archivedSeconds(dayKey(i))
        return total
    }

    private fun nudgeFiredToday(): MutableSet<String> =
        prefs.getStringSet("nudgeFiredToday", emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun markNudgeFired(key: String) {
        val set = nudgeFiredToday()
        set.add(key)
        prefs.edit()
            .putStringSet("nudgeFiredToday", set)
            .putLong("lastNudgeAt", System.currentTimeMillis())
            .apply()
    }

    private fun cooldownActive(): Boolean =
        System.currentTimeMillis() - prefs.getLong("lastNudgeAt", 0L) < nudgeCooldownMs

    // Reel-time milestones every 3 minutes, 99 down to 3 (highest first for
    // priority). HARD (countdown) and cooldown-exempt — see pickNudgeKey/showNudge.
    private val timeThresholds = (33 downTo 1).map { "time${it * 3}" to it * 3 * 60 }
    private val countThresholds = listOf("count100" to 100, "count50" to 50, "count25" to 25)

    private fun crossed(prev: Int, cur: Int, at: Int): Boolean = prev < at && cur >= at

    /**
     * Highest-priority eligible trigger key, or null. Mirrors components/nudges.ts
     * (kept in sync as an executable spec of these rules).
     */
    internal fun pickNudgeKey(
        event: String, prevSeconds: Int, seconds: Int,
        prevCount: Int, count: Int, prevSitting: Int, sitting: Int,
    ): String? {
        if (currentMode() != "guilt") return null
        // Reel-time milestones (time*) bypass the cooldown so each 3-min mark fires;
        // everything else respects it.
        val cooling = cooldownActive()

        val cal = java.util.Calendar.getInstance()
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK) // 1=Sun..7=Sat
        val isWeekday = dow in java.util.Calendar.MONDAY..java.util.Calendar.FRIDAY
        val yest = yesterdaySeconds()
        val fired = nudgeFiredToday()

        val candidates = mutableListOf<String>()
        if (event == "entry") {
            when {
                hour < 5 -> candidates.add("latenight")
                hour < 10 -> candidates.add("morning")
                isWeekday && hour < 17 -> candidates.add("workhours")
            }
        } else {
            if (crossed(prevSitting, sitting, 900)) candidates.add("sitting")
            for ((key, at) in timeThresholds) if (crossed(prevSeconds, seconds, at)) candidates.add(key)
            for ((key, at) in countThresholds) if (crossed(prevCount, count, at)) candidates.add(key)
            if (yest > 0 && crossed(prevSeconds, seconds, yest + 1)) candidates.add("vsyesterday")
        }
        if (event == "entry") {
            if (yest in 1..899) candidates.add("cleanday")
            candidates.add("weekly")
        }

        return candidates.firstOrNull { it !in fired && (it.startsWith("time") || !cooling) }
    }

    internal fun currentCount(): Int {
        ensureToday()
        return prefs.getInt("count", 0)
    }

    private fun incrementPref(name: String) {
        ensureToday()
        val before = prefs.getInt(name, 0)
        prefs.edit().putInt(name, before + 1).apply()
        updateWidget(force = true)
        if (!nudgeModalShown) {
            val total = prefs.getInt("count", 0) + prefs.getInt("shortsCount", 0)
            val s = currentSeconds()
            pickNudgeKey("tick", s, s, total - 1, total, sittingSeconds, sittingSeconds)
                ?.let { showNudge(it) }
        }
    }

    /** Seconds spent on the full-screen Reels player today. */
    fun currentSeconds(): Int {
        ensureToday()
        return prefs.getInt("seconds", 0)
    }

    private fun addSeconds(delta: Int) {
        ensureToday()
        val prev = prefs.getInt("seconds", 0)
        val cur = prev + delta
        prefs.edit().putInt("seconds", cur).apply()
        val prevSitting = sittingSeconds
        sittingSeconds += delta
        updateWidget()
        if (!nudgeModalShown) {
            val total = prefs.getInt("count", 0) + prefs.getInt("shortsCount", 0)
            pickNudgeKey("tick", prev, cur, total, total, prevSitting, sittingSeconds)
                ?.let { showNudge(it) }
        }
    }

    /**
     * Push the current counts to any placed home-screen widget. Throttled to once
     * per 10s so the per-second time ticker doesn't churn RemoteViews; [force]
     * bypasses the throttle for count changes and when leaving a tracked app.
     */
    internal fun updateWidget(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastWidgetUpdateAt < 10_000L) return
        lastWidgetUpdateAt = now
        runCatching { WiltWidgetProvider.updateAll(ctx) }
    }

    // --- Time-on-reels ticker --------------------------------------------------

    internal fun startReelTimer() {
        if (reelTimerRunning) return
        reelTimerRunning = true
        mainHandler.postDelayed(reelTimeTicker, 1000L)
    }

    internal fun stopReelTimer() {
        if (!reelTimerRunning) return
        reelTimerRunning = false
        mainHandler.removeCallbacks(reelTimeTicker)
    }

    internal fun isScreenOn(): Boolean =
        (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true

    // --- Floating pill overlay -------------------------------------------------

    /**
     * Show the pill (building it on first call) and update it for the time spent
     * on reels today. The stopwatch reddens as the minutes climb; [debugText]
     * overrides the label when set.
     */
    internal fun render(debugText: String? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!Settings.canDrawOverlays(ctx)) return

        if (!overlayShown) buildPill()
        // Prefs are read on every render, so wearing something in the Closet
        // while Instagram is open shows on the next tick.
        catView?.let { val o = Closet.outfit(prefs); CatFigureLayers.bindPill(it, catStage(), o["top"], o["fur"]) }
        pillLabel?.setTextColor(CatDecay.textColor(currentSeconds() / 60, limitMinutes()))
        pillLabel?.text = debugText ?: pillText(currentSeconds())
    }

    /** Block-mode pill shown the instant we bounce the user out of reels. */
    internal fun renderBlocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!Settings.canDrawOverlays(ctx)) return
        if (!overlayShown) buildPill()
        catView?.let { val o = Closet.outfit(prefs); CatFigureLayers.bindPill(it, 6, o["top"], o["fur"]) } // gone
        pillLabel?.setTextColor(Color.parseColor("#38C786"))
        pillLabel?.text = "Blocked"
        if (bounceFeltPending) {
            bounceFeltPending = false
            pill?.let { v -> v.post { feel(v, "reject") } }
        }
    }

    /**
     * One of the system's own haptic clicks on [view]: short, device-tuned,
     * and silenced by the user's touch-feedback setting. Mirrors the app's
     * vocabulary in lib/haptics.ts ("tick", "tap", "confirm", "reject").
     */
    internal fun feel(view: View, kind: String) {
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val constant = when (kind) {
            "confirm" -> if (modern) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
            "reject" -> if (modern) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
            "tick" -> HapticFeedbackConstants.CLOCK_TICK
            else -> HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(constant)
    }

    /** How far the cat has wilted, by how close today's time is to the limit. */
    internal fun catStage(): Int = CatDecay.stage(currentSeconds() / 60, limitMinutes())

    private fun buildPill() {
        val cat = CatFigureLayers.pillHead(ctx)
        val label = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (debug) 11f else 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.01f
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(18), dp(10))
            background = pillBackground()
            elevation = dp(6).toFloat()
            addView(
                cat,
                LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(10) }
            )
            addView(label)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(52)
        }

        runCatching {
            windowManager?.addView(container, params)
            pill = container
            catView = cat
            pillLabel = label
            overlayShown = true
        }
    }

    internal fun hideOverlay() {
        if (!overlayShown) return
        stopReelTimer()
        stopPillTicker()
        pill?.let { view -> runCatching { windowManager?.removeView(view) } }
        pill = null
        catView = null
        pillLabel = null
        overlayShown = false
        // Left the reel/app (debounced by hideRunnable): end this sitting and arm
        // the next entry trigger.
        sittingSeconds = 0
        wasOnReel = false
    }

    // --- Nudge modal -----------------------------------------------------------

    /** Build + show the nudge sheet for [key], if still eligible. */
    internal fun showNudge(key: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!Settings.canDrawOverlays(ctx)) return
        if (nudgeModalShown) return

        val (tag, headline, body) = nudgeCopy(key)
        val hard = key in nudgeHardKeys || key.startsWith("time")

        val sheet = sheetBody()
        // The dressed cat, wilted to match today, where the app's sheets put
        // their icon.
        sheet.addView(
            CatFigureLayers.figure(ctx).also { CatFigureLayers.bind(it, catStage(), Closet.outfit(prefs)) },
            LinearLayout.LayoutParams(dp(86), dp(140))
        )
        if (tag != null) sheet.addView(sheetKicker(tag.removePrefix("// "), WASTE), gapTop(16))
        sheet.addView(sheetHeadline(headline), gapTop(if (tag != null) 8 else 16))
        sheet.addView(sheetText(body), gapTop(8))

        val quitBtn = sheetAccentButton("Quit ${trackedAppName()}").apply {
            setOnClickListener { feel(it, "confirm"); hideNudgeModal(); host.goHome() }
        }
        sheet.addView(quitBtn, gapTop(20))
        val keepBtn = sheetGhostButton("Keep scrolling")
        sheet.addView(keepBtn, gapTop(10))

        // HARD: gate "Keep scrolling" behind a 3-2-1 countdown; SOFT: instant.
        if (hard) {
            var remaining = 3
            keepBtn.isEnabled = false
            keepBtn.alpha = 0.4f
            keepBtn.text = "Keep scrolling ($remaining)"
            val tick = object : Runnable {
                override fun run() {
                    remaining -= 1
                    // A soft clock tick per count, so the wait is felt, not just read.
                    feel(keepBtn, "tick")
                    if (remaining <= 0) {
                        keepBtn.text = "Keep scrolling"
                        keepBtn.isEnabled = true
                        keepBtn.alpha = 1f
                        keepBtn.setOnClickListener { feel(it, "reject"); hideNudgeModal() }
                        nudgeCountdown = null
                    } else {
                        keepBtn.text = "Keep scrolling ($remaining)"
                        mainHandler.postDelayed(this, 1000L)
                    }
                }
            }
            nudgeCountdown = tick
            mainHandler.postDelayed(tick, 1000L)
        } else {
            keepBtn.setOnClickListener { feel(it, "reject"); hideNudgeModal() }
        }

        if (presentSheet(sheet)) markNudgeFired(key)
    }

    internal fun hideNudgeModal() {
        nudgeCountdown?.let { mainHandler.removeCallbacks(it) }
        nudgeCountdown = null
        nudgeModal?.let { view -> runCatching { windowManager?.removeView(view) } }
        nudgeModal = null
        nudgeModalShown = false
    }

    // The tracked app we last heard from, so a nudge can name the app it is over.
    internal var lastTrackedPkg: String? = null

    /** The app the nudge is over, by name, for "Quit Instagram" / "Quit YouTube". */
    private fun trackedAppName(): String = appLabel(lastTrackedPkg)

    /** Announce auto-block once per day when it first engages (guilt only). */
    internal fun maybeShowLimitAlert(): Boolean {
        if (currentMode() != "guilt") return false
        if (nudgeModalShown) return false
        if (prefs.getString("limitAlertDate", "") == today()) return false
        prefs.edit().putString("limitAlertDate", today()).apply()
        showLimitReached()
        return nudgeModalShown
    }

    /** "You hit your limit" sheet. Reels stay blocked until the next daily reset. */
    private fun showLimitReached() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!Settings.canDrawOverlays(ctx)) return
        if (nudgeModalShown) return

        val sheet = sheetBody()
        sheet.addView(sheetKicker("${currentSeconds() / 60} min today", OVER))
        sheet.addView(sheetHeadline("That's your limit."), gapTop(8))
        sheet.addView(
            sheetText("You've spent ${fmtDurationLong(currentSeconds())} on reels today. Wilt's blocking them until midnight."),
            gapTop(8),
        )
        sheet.addView(sheetAccentButton("Okay").apply {
            setOnClickListener { feel(it, "confirm"); hideNudgeModal() }
        }, gapTop(20))
        presentSheet(sheet)
    }

    // --- Sheets over Instagram/YouTube ----------------------------------------
    //
    // The same sheet the app uses (components/Sheet.tsx and components/kit.tsx),
    // drawn natively: SHEET_BG body with a 28dp top radius and a hairline top
    // edge over the app's scrim; a Kicker, an h3 headline and muted body text;
    // then an Accent button (green, ink type, 56dp, 16dp radius) and a Ghost one
    // (dim text, no surface). Change these together with the app's tokens.

    private val INK = Color.parseColor("#0D0D0C")
    private val BONE = Color.parseColor("#F2F1EC")
    private val ASH = Color.parseColor("#9A9A92")
    private val DIM = Color.parseColor("#62625B")
    private val GREEN = Color.parseColor("#38C786")
    private val WASTE = Color.parseColor("#E0913C")
    private val OVER = Color.parseColor("#D2542F")
    private val SHEET_BG = Color.parseColor("#161615")
    private val HAIRLINE = Color.parseColor("#1AF2F1EC") // bone at 10%
    private val SCRIM = Color.parseColor("#9E000000") // black at 62%

    private fun weight(w: Int): Typeface =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Typeface.create(Typeface.DEFAULT, w, false)
        else if (w >= 600) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

    private fun gapTop(dpValue: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(dpValue) }

    /** The sheet's body: bottom-anchored, 24dp sides, room for the nav bar below. */
    private fun sheetBody(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(28), dp(24), dp(24) + navBarInset())
        background = android.graphics.drawable.LayerDrawable(arrayOf(
            GradientDrawable().apply { setColor(HAIRLINE); cornerRadii = topRadii() },
            GradientDrawable().apply { setColor(SHEET_BG); cornerRadii = topRadii() },
        )).apply { setLayerInset(1, 0, dp(1), 0, 0) } // the hairline shows along the top edge
        isClickable = true // taps on the sheet never reach the scrim
    }

    private fun topRadii(): FloatArray {
        val r = dp(28).toFloat()
        return floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    }

    private fun navBarInset(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager?.currentWindowMetrics ?: return 0
            return metrics.windowInsets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
        }
        val id = ctx.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id != 0) ctx.resources.getDimensionPixelSize(id) else 0
    }

    /** Kicker: small uppercase caption with wide tracking. */
    private fun sheetKicker(text: String, color: Int = DIM) = TextView(ctx).apply {
        this.text = text.uppercase(Locale.getDefault())
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = weight(600)
        letterSpacing = 0.09f
    }

    /** Headline: the app's h3. */
    private fun sheetHeadline(text: String) = TextView(ctx).apply {
        this.text = text
        setTextColor(BONE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
        typeface = weight(600)
        letterSpacing = -0.02f
    }

    /** Body: the app's muted body-sm at a 24dp line. */
    private fun sheetText(text: String) = TextView(ctx).apply {
        this.text = text
        setTextColor(ASH)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        // An exact 24dp line, like the app's leading-6.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) lineHeight = dp(24)
        else setLineSpacing(dp(24) - paint.fontSpacing, 1f)
    }

    /** Accent: the choice the app wants. Green, ink type, 56dp, 16dp radius. */
    private fun sheetAccentButton(label: String) = TextView(ctx).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(INK)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = weight(600)
        minHeight = dp(56)
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(Color.parseColor("#33000000")),
            GradientDrawable().apply { setColor(GREEN); cornerRadius = dp(16).toFloat() },
            null,
        )
        isClickable = true
    }

    /** Ghost: the quiet way out. Dim text, no surface, 44dp. */
    private fun sheetGhostButton(label: String) = TextView(ctx).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(DIM)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = weight(500)
        minHeight = dp(44)
        isClickable = true
    }

    /**
     * Put [sheet] up over the scrim and slide it in the way the app's sheets
     * arrive. The scrim eats every touch so the reel underneath can't be used.
     * True once the window is attached.
     */
    private fun presentSheet(sheet: LinearLayout): Boolean {
        val scrim = FrameLayout(ctx).apply {
            setBackgroundColor(SCRIM)
            isClickable = true
            setOnClickListener { /* eat */ }
            addView(sheet, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ))
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Edge to edge: the scrim covers the status bar and the sheet runs
            // under the nav bar (its padding already makes room), like the app's.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val shown = runCatching { windowManager?.addView(scrim, params) }.isSuccess
        if (!shown) return false
        nudgeModal = scrim
        nudgeModalShown = true
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(220).start()
        sheet.translationY = ctx.resources.displayMetrics.heightPixels.toFloat()
        sheet.animate()
            .translationY(0f)
            .setDuration(340)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2.2f))
            .start()
        return true
    }

    private fun pillText(seconds: Int): String {
        val minutes = seconds / 60
        return when {
            minutes < 1 -> "under a min scrolling"
            minutes == 1 -> "1 min scrolling"
            else -> "$minutes min scrolling"
        }
    }

    // Rotating bodies for the 3-minute reel-time milestones (templated, not 33 lines).
    private val timeBodies = listOf(
        "Still scrolling. The cat's keeping count.",
        "That's time you won't get back.",
        "The cat napped. You scrolled.",
        "Deep in the feed. Worth it?",
    )

    /** (tag, headline, body) for a nudge trigger; tag is null when there's no // label. */
    private fun nudgeCopy(key: String): Triple<String?, String, String> {
        if (key.startsWith("time")) {
            val mins = key.removePrefix("time").toIntOrNull() ?: 0
            val body = timeBodies[(mins / 3) % timeBodies.size]
            return Triple("Reel time", "$mins minutes today.", body)
        }
        return nudgeCopyFixed(key)
    }

    private fun nudgeCopyFixed(key: String): Triple<String?, String, String> = when (key) {
        "latenight" -> Triple("Late night", "It's late. Put it down.", "Nothing good happens in the reels at this hour. Go to sleep.")
        "morning" -> Triple("Morning", "Reels before 10am?", "You could be doing something better than ruining your morning with this.")
        "workhours" -> Triple("Work hours", "Mid-workday scroll.", "The deadline didn't move. The cat's judging you.")
        "sitting" -> Triple("// 15 MIN STRAIGHT", "Come up for air.", "Fifteen minutes in the feed without stopping.")
        "count100" -> Triple("// 100 REELS TODAY", "A hundred reels.", "You've thumbed past 100 today. Triple digits.")
        "count50" -> Triple("// 50 REELS TODAY", "Fifty reels deep.", "Fifty swipes today. The cat lost count.")
        "count25" -> Triple("// 25 REELS TODAY", "Twenty-five reels.", "Twenty-five down. Notice you're doing it?")
        "vsyesterday" -> Triple("Past yesterday", "Past yesterday already.", "You've out-scrolled your whole yesterday, and it's not over.")
        "cleanday" -> Triple("Clean yesterday", "Yesterday was clean.", "Barely scrolled. Keep it going today.")
        "weekly" -> Triple("// THIS WEEK", "This week so far", "${fmtDurationLong(weekSeconds())} in the feed this week.")
        else -> Triple("Wilt", "Enough scrolling.", "The cat would rather you stopped.")
    }

    /** "1h 5m" / "45m" from seconds, for nudge copy. */
    private fun fmtDurationLong(seconds: Int): String {
        val m = seconds / 60
        return if (m < 60) "${m}m" else "${m / 60}h ${m % 60}m"
    }

    private fun pillBackground(): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#F21A1A18"), Color.parseColor("#F2141413"))
        ).apply {
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1), Color.parseColor("#1AF2F1EC"))
        }

    internal fun dp(value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()
}
