package com.rogerantony.wilt

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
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
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import expo.modules.wiltnative.Closet
import expo.modules.wiltnative.Surfaces
import expo.modules.wiltnative.UsageGuard

/**
 * Watches the Instagram app and counts how many Reels the user scrolls through
 * each day, drawing a small floating "pill" with the running total on top of
 * the Reels feed. The count resets automatically when the calendar day changes.
 *
 * Detection here is heuristic — there is no DOM/public API for IG's UI, so we
 * read the accessibility node tree. All reel-related actions route through one
 * detector, [detectReel], which both decides "is this a full-screen reel" and
 * extracts the per-reel identity key. The parts most likely to need tuning against
 * a specific Instagram version are [detectReel] (which ids mark the full-screen
 * player) and [coversScreen] (the full-screen bounds thresholds).
 */
class ReelAccessibilityService : AccessibilityService() {

    private companion object {
        /** Sparse logcat tag: window switches, payment apps, filter changes. */
        const val TAG = GuardEngine.TAG
    }

    private val instagramPackage = GuardEngine.INSTAGRAM
    private val youtubePackage = GuardEngine.YOUTUBE

    // See GuardEngine.DEBUG: a noisy tuning overlay, never for real use.
    private val debug = GuardEngine.DEBUG

    /**
     * Precise mode's half of the work is here: reading the node tree to tell
     * which part of Instagram/YouTube is up, and the covers drawn over the feed.
     * The day's accounting, the timer, the pill and the sheets are the shared
     * [GuardEngine], which Standard mode's UsageGuardService drives too.
     */
    private val engine by lazy {
        GuardEngine(this, object : GuardEngine.Host {
            override fun goHome() {
                removeCatCover()
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            override fun goBack() {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            override fun refreshPill(): Boolean = this@ReelAccessibilityService.refreshPill()
        })
    }
    private val prefs get() = engine.prefs
    private val windowManager get() = engine.windowManager
    private val mainHandler get() = engine.mainHandler
    private fun dp(value: Int): Int = engine.dp(value)

    // Block mode: when you're on the Instagram home feed, this cover blanks the whole
    // feed behind the dressed cat + a cheeky line and EATS touches over it, so the feed
    // can't be scrolled at all. The bottom nav is left uncovered so you can still
    // leave. Distinct from the pill so the two never fight.
    //
    // Touches are consumed (no FLAG_NOT_TOUCHABLE) which both blocks scrolling and
    // sidesteps Android's 0.8 opacity cap on pass-through overlays; we still stack a
    // few identical layers so it's reliably opaque either way. Within an Instagram
    // session, showing/hiding just toggles window alpha + touchability — no
    // addView/removeView churn. But the windows MUST be fully removed the moment we
    // are not in a tracked app: UPI/banking apps (Paytm etc.) run tapjacking checks
    // and refuse payments while ANY foreign window overlays them, even a fully
    // transparent one. removeCatCover() is therefore called on every leave-app /
    // screen-off / block-mode-off path, and the layers rebuild lazily on next show.
    private val catLayers = mutableListOf<View>()
    private var catFigureView: FrameLayout? = null
    private var catTextView: TextView? = null
    private var catCoverVisible = false
    private val catCoverShown get() = catCoverVisible
    private var blockShowSeq = 0 // rotates the line each time the block re-appears
    private var lastCoverBounds: Rect? = null
    private val catCoverLayerCount = 3

    // A transparent interceptor over the stories tray: the tray stays visible and usable
    // (tap a circle, swipe the row sideways) but vertical drags are swallowed so you
    // can't SCROLL the blocked feed from up here. A tap is forwarded to the story circle
    // as an accessibility click; a horizontal swipe scrolls the tray's own row.
    private var trayCover: View? = null
    private var trayCoverActive = false
    // True only for the brief window of a forwarded synthetic tap, during which the
    // tray cover is set pass-through so the tap can land on Instagram. Guards the
    // 180ms cover ticker from re-arming touch-eating mid-tap.
    private var trayForwarding = false
    private var trayDownX = 0f
    private var trayDownY = 0f
    private var trayDownAt = 0L

    // Every scan below hits the accessibility node tree (rootInActiveWindow — an
    // expensive IPC fetch — plus id lookups). A *playing* reel fires content-changed
    // events continuously, so scans were running at ~16-27Hz and pegged the CPU
    // (~45-60%) — the battery drain. Fix: cap scan frequency by wall-clock. The event
    // handler throttles its scan ([eventScanMinMs]); the two self-pollers run on a
    // modest fixed cadence and stop entirely when the screen is off (a screen-on event
    // restarts them). A flat poll still catches "you left the reel" within ~250ms.
    private var lastEventScanAt = 0L
    private val eventScanMinMs = 200L

    // The block is shown/hidden on our OWN clock, not IG's sparse accessibility events
    // (which go silent at rest and during tab transitions). Hides the block within
    // ~1-2 ticks of leaving the feed.
    private var coverTickerRunning = false
    private val coverTickMs = 180L
    private val coverTicker = object : Runnable {
        override fun run() {
            // Screen off → really remove the windows: no event will fire outside
            // IG/YT (package-filtered service) to clean them up after unlock.
            if (!engine.isScreenOn()) { coverTickerRunning = false; removeCatCover(); return }
            if (refreshCover()) mainHandler.postDelayed(this, coverTickMs)
            else coverTickerRunning = false
        }
    }
    private val coverLines = listOf(
        "Feed's closed.\nYour cat took the hit.",
        "No scrolling today.\nSay hi to your cat.",
        "Nope.\nGo do something else.",
        "This is better for you,\npromise."
    )

    // Hide hysteresis: a single mis-detected event shouldn't blink the pill out.
    // Hides the PILL only. The cat cover has its own ticker-driven lifecycle
    // ([refreshCover]/[hideCatCover]) so the two never fight over the same timer.
    private val hideRunnable = Runnable { engine.hideOverlay() }
    private val hideDelayMs = 250L

    override fun onServiceConnected() {
        // Heartbeat so the app can confirm the service is actually running.
        prefs.edit().putLong("lastConnectedAt", System.currentTimeMillis()).apply()
        // Precise mode is on: Standard mode's watcher steps aside, so the two
        // never count the same second or draw two pills.
        UsageGuard.accessibilityConnected = true
        UsageGuard.ensure(this)
        // Archive a day that ended while we were off (prefs only, safe here).
        engine.ensureToday()
        // Clears what an older version's payment pause left behind.
        PaymentPause.clearPaused(this)
        setTrackedEvents(false)
        engine.watchInstalls()
        // Work out the payment apps now so the first window switch already
        // has the full list rather than only the known one.
        PaymentPause.detectInBackground(this)
    }

    // The config XML deliberately has no android:packageNames filter: to notice
    // leaving Instagram/YouTube, an added app, or a payment app coming to the
    // front we must hear window-state changes from EVERY package. Everything else (content-changed, scrolled) is only wanted inside
    // Instagram/YouTube, and a playing reel floods those, so the subscribed event
    // set is switched at runtime: window-state only while idle, the full set while
    // in a tracked app.
    // Null until first applied: the XML declares the full set, so the first
    // narrowing must not be skipped as a no-op.
    private var trackedEventsOn: Boolean? = null

    private fun setTrackedEvents(on: Boolean) {
        if (on == trackedEventsOn) return
        trackedEventsOn = on
        val info = serviceInfo ?: return
        val switchEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED
        info.eventTypes = if (on) {
            switchEvents or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED
        } else {
            switchEvents
        }
        info.packageNames = null
        runCatching { serviceInfo = info }
            .onFailure { Log.w(TAG, "setServiceInfo failed", it) }
        Log.d(TAG, "tracked events ${if (on) "on" else "off"}")
    }

    /**
     * The package of the window that currently holds focus. rootInActiveWindow
     * can be null mid-transition, or hidden on purpose, so fall back to the
     * windows list.
     */
    private fun activeWindowPackage(): String? {
        rootInActiveWindow?.packageName?.let { return it.toString() }
        val win = runCatching { windows }.getOrNull()
            ?.let { list -> list.firstOrNull { it.isActive } ?: list.firstOrNull { it.isFocused } }
            ?: return null
        win.root?.packageName?.let { return it.toString() }
        // The root is hidden from us: Android 14 lets an app mark its content
        // accessibilityDataSensitive, which banking apps do, and the system then
        // shows a non-accessibility-tool service no nodes at all. The window
        // title is still reported and is the app's label, so a payment app can
        // be recognised by it. Any other hidden window (a permission dialog, a
        // password manager) stays unknown and is left alone.
        val title = win.title?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        Log.d(TAG, "active window root hidden; type=${win.type} title='$title'")
        return PaymentPause.packageForTitle(this, title)
    }

    /**
     * Decide what a window switch means. The active window can be unresolvable
     * for a few hundred ms while the system finishes the switch, so an
     * undecidable switch is looked at again shortly rather than judged from the
     * event alone.
     */
    private fun handleWindowSwitch(eventPkg: String?, source: String, retriesLeft: Int) {
        // Roll the day over here too, not only from Instagram/YouTube events:
        // a day they are never opened must still be archived (0 seconds, 50 coins).
        engine.ensureToday()
        val activePkg = activeWindowPackage()
        Log.d(TAG, "$source: event=$eventPkg active=$activePkg")
        if (activePkg == instagramPackage || activePkg == youtubePackage) {
            engine.lastTrackedPkg = activePkg
            // Back in IG/YT after something covered it without changing its
            // window state (the notification shade, a system dialog). Covering
            // it counted as leaving, which took the pill and cover down and
            // turned the content stream off, and IG/YT send no window-state
            // change of their own on the way back. So nothing would bring the
            // pill back: re-arm the stream and look at the screen now.
            if (trackedEventsOn != true) {
                mainHandler.removeCallbacks(settleCheck)
                setTrackedEvents(true)
                lastEventScanAt = System.currentTimeMillis()
                rootInActiveWindow?.let { scanTracked(activePkg, it) }
            }
            return
        }
        val paymentPkg = when {
            PaymentPause.isPaymentApp(this, activePkg) -> activePkg
            PaymentPause.isPaymentApp(this, eventPkg) -> eventPkg
            else -> null
        }
        // A payment app: stay on (see PaymentPause), drop every overlay, and
        // never treat it as an added app to block, even if one was added.
        if (paymentPkg != null) { onLeftTrackedApp(); return }
        if (activePkg != null && Surfaces.isCustomGuarded(prefs, activePkg)) { onCustomApp(activePkg); return }
        // An added app's window event can arrive before the system has made it
        // the active window. It sends no stream of events to catch it later
        // (unlike Instagram/YouTube), so look again once the switch settles.
        if (eventPkg != null && eventPkg != activePkg && retriesLeft > 0 &&
            Surfaces.isCustomGuarded(prefs, eventPkg)
        ) {
            mainHandler.removeCallbacks(settleCheck)
            settleRetries = retriesLeft - 1
            mainHandler.postDelayed(settleCheck, 300L)
            return
        }
        if (activePkg == null) {
            if (retriesLeft > 0) {
                mainHandler.removeCallbacks(settleCheck)
                settleRetries = retriesLeft - 1
                mainHandler.postDelayed(settleCheck, settleDelayMs)
                return
            }
        }
        // Left a tracked app: tear the pill + cat cover down immediately and reset.
        onLeftTrackedApp()
    }

    private val settleDelayMs = 600L
    private var settleRetries = 0
    private val settleCheck = Runnable { handleWindowSwitch(null, "settle", settleRetries) }

    /** Tear down every overlay and reset per-app state: we are no longer in IG/YT. */
    private fun onLeftTrackedApp() {
        mainHandler.removeCallbacks(hideRunnable)
        stopCoverTicker()
        removeCatCover()
        setTrackedEvents(false)
        // The pill, the timer, the sheets, the counters' last keys and the widget.
        engine.onLeft()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString()
        if (pkg != instagramPackage && pkg != youtubePackage) {
            // Only a window switch can mean we left a tracked app; anything else
            // from a foreign package (keyboard content, system UI) is noise. Two
            // events signal a switch: an app's own window-state change, and the
            // system's windows-changed notice (package null), which is the one
            // that reliably fires when an app is merely resumed from Recents.
            val type = event.eventType
            if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                type != AccessibilityEvent.TYPE_WINDOWS_CHANGED
            ) return
            // The keyboard or a system dialog opening over Instagram also reports a
            // foreign package. Trust the active window, not the event's sender.
            // (Never throttled: leaving must be instant.)
            handleWindowSwitch(pkg, AccessibilityEvent.eventTypeToString(type), retriesLeft = 2)
            return
        }
        mainHandler.removeCallbacks(settleCheck)
        setTrackedEvents(true)
        engine.lastTrackedPkg = pkg

        // A playing reel floods content-changed events; cap the expensive node scan
        // to ~5Hz. The self-pollers (cover/pill) still catch anything between events.
        val now = System.currentTimeMillis()
        if (!debug && now - lastEventScanAt < eventScanMinMs) return
        lastEventScanAt = now

        val root = rootInActiveWindow ?: return
        scanTracked(pkg, root)
    }

    /** One detection pass over Instagram/YouTube: block it, or count it and show the pill. */
    private fun scanTracked(pkg: String, root: AccessibilityNodeInfo) {
        // Block mode is latency-sensitive — the cat cover has to track the reel and
        // react the instant you change tabs — so it runs ONE fast detection pass per
        // platform (not the broader guilt detectors) and reacts to the event type.
        if (engine.isBlockingNow() && !debug) {
            engine.stopReelTimer()
            // Auto-block (guilt at limit): announce it once, and hold while the
            // alert is up rather than also bouncing underneath it.
            if (engine.currentMode() == "guilt") {
                if (engine.maybeShowLimitAlert()) return
                if (engine.nudgeModalShown) return
            }
            // Every part of this app guarded: keep out of the app entirely.
            if (appGuarded(pkg)) { engine.bounceHome(pkg); return }
            if (pkg == youtubePackage) {
                val onShort = guarded(Surfaces.YT_SHORTS) && detectShort(root) != null
                val videoGuarded = guarded(Surfaces.YT_VIDEO)
                val onVideo = !onShort && videoGuarded && onWatchVideo(root)
                if (onShort || onVideo) logSurface(if (onShort) "blocked ytShorts" else "blocked ytVideo")
                // Back only shrinks a video into the miniplayer, where it keeps
                // playing. So pause it first (a media key reaches whatever is
                // playing, whatever YouTube's ids are), then bounce, and close
                // the miniplayer whenever its button can be found.
                if (onVideo && engine.backDue()) engine.pauseMedia()
                handleBlockFullScreen(onShort || onVideo)
                if (videoGuarded && !onVideo) closeMiniPlayer(root)
            } else {
                handleBlockInstagram()
            }
            return
        }

        // Guilt mode (and the debug overlay): one detection pass per package. Block
        // mode uses STRICT full-screen detection so it never bounces you out of the
        // feed; guilt uses BROADER detection that also counts reels/shorts watched
        // inline in the feed — there we only measure, so anything you watch counts.
        // Unguarded surfaces are skipped, so they neither count nor show the pill.
        val counter = if (pkg == youtubePackage) engine.shortCounter else engine.reelCounter
        val hit = if (pkg == youtubePackage) {
            if (guarded(Surfaces.YT_SHORTS)) detectShortGuilt(root) else null
        } else {
            detectReelGuilt(root)
        }

        if (debug) {
            mainHandler.removeCallbacks(hideRunnable)
            engine.render(debugText(root, hit))
            return
        }

        // Guilt mode: show + accrue only when actually viewing a reel ON-SCREEN (so the
        // pill doesn't latch onto an off-screen Reels-tab pager neighbour). Counting
        // still keys off the broader detector's identity.
        val surface = when {
            // The whole app is guarded, so every screen of it counts.
            appGuarded(pkg) -> if (pkg == youtubePackage) "ytApp" else "igApp"
            pkg == youtubePackage -> if (hit != null) Surfaces.YT_SHORTS else ytVideoSurface(root)
            else -> igSurface(root)
        }
        logSurface(surface ?: "none ($pkg)", root.takeIf { surface == null })
        val onReel = surface != null
        if (onReel) {
            val justEntered = !engine.wasOnReel
            engine.wasOnReel = true
            if (hit != null) engine.countItem(counter, hit.key)
            engine.startReelTimer()
            engine.render()
            engine.startPillTicker() // owns the pill's hide: pulls it the instant you leave a reel
            if (justEntered && !engine.nudgeModalShown) {
                val s = engine.currentSeconds()
                val c = engine.currentCount() + prefs.getInt("shortsCount", 0)
                engine.pickNudgeKey("entry", s, s, c, c, engine.sittingSeconds, engine.sittingSeconds)
                    ?.let { engine.showNudge(it) }
            }
        }
        // No else: the pill ticker takes it down on its own clock.
    }

    /**
     * Returns true while the pill should stay (still on a reel) so the ticker keeps
     * polling; false once it's pulled (you left the reel / the app), which stops it.
     */
    private fun refreshPill(): Boolean {
        if (debug) return false
        if (!engine.overlayShown) return false
        val root = rootInActiveWindow ?: return true // transient; keep checking
        val pkg = root.packageName?.toString()
        if (pkg != instagramPackage && pkg != youtubePackage && !Surfaces.isCustomGuarded(prefs, pkg)) {
            engine.stopReelTimer(); engine.hideOverlay(); return false // left the app
        }
        if (engine.isBlockingNow()) {
            // Crossed the limit while in an added app: out of it now.
            if (pkg != null && pkg != instagramPackage && pkg != youtubePackage) {
                engine.stopReelTimer(); engine.hideOverlay(); engine.bounceHome(pkg); return false
            }
            // Blocking now: on Instagram the cat cover is the feedback, so pull the
            // scroll pill so it doesn't linger on top of the blocked feed. (YouTube
            // shows its own "Blocked" pill via renderBlocked from the event path.)
            if (pkg == instagramPackage) { engine.stopReelTimer(); engine.hideOverlay() }
            return false
        }
        val onReel = when {
            appGuarded(pkg) -> true
            pkg == youtubePackage ->
                (guarded(Surfaces.YT_SHORTS) && detectShortGuilt(root) != null) || ytVideoSurface(root) != null
            else -> igSurface(root) != null
        }
        if (onReel) return true
        engine.stopReelTimer(); engine.hideOverlay(); return false // off a reel → gone
    }

    /**
     * Which guarded Instagram surface is on screen right now, or null. Used by the
     * guilt event path and the pill ticker, so it leans on direct view-id lookups
     * rather than a tree walk; only the DM check walks, and only when DMs are guarded.
     *  - Stories: the story player (`reel_viewer_root`) is up.
     *  - Reels: the Reels player (`clips_viewer_view_pager`) ON-SCREEN, covering the
     *    window, which rejects the Reels tab parked off-screen as a bottom-nav pager
     *    neighbour (that off-screen reel once kept the pill stuck on Profile/Search).
     *  - Feed: a large, on-screen inline video.
     *  - DMs: see [onDms].
     * A surface that is up but unguarded returns null rather than falling through,
     * so a reel's own video never reads as a feed video.
     */
    private fun igSurface(root: AccessibilityNodeInfo): String? {
        val win = Rect().also { root.getBoundsInScreen(it) }
        if (win.width() <= 0) return null
        if (anyVisible(root, "$instagramPackage:id/reel_viewer_root")) {
            return Surfaces.IG_STORIES.takeIf { guarded(it) }
        }
        if (isFullScreenReel(root, win)) return Surfaces.IG_REELS.takeIf { guarded(it) }
        if (guarded(Surfaces.IG_FEED)) {
            runCatching {
                root.findAccessibilityNodeInfosByViewId("$instagramPackage:id/video_container")
            }.getOrNull()?.forEach {
                if (it.isVisibleToUser) {
                    val b = Rect().also { r -> it.getBoundsInScreen(r) }
                    if (onScreenLargeVideo(b, win)) return Surfaces.IG_FEED
                }
            }
        }
        if (guarded(Surfaces.IG_DMS) && onDms(root)) return Surfaces.IG_DMS
        return null
    }

    // Id fragments of the DM inbox and a DM thread. Unverified against every IG
    // build: if DMs go undetected, `adb logcat -s Wilt` prints the ids seen on
    // the screen ("surface none ... ids=") to add here.
    private val dmIdHints = listOf("thread_composer", "direct_inbox", "inbox_refreshable", "direct_thread")

    /**
     * In Instagram's messages: the bottom-nav Messages tab is selected (newer
     * builds), or the inbox or a thread is open. Never true on the feed, whose
     * app bar carries a DM shortcut of its own.
     */
    private fun onDms(root: AccessibilityNodeInfo): Boolean {
        runCatching {
            root.findAccessibilityNodeInfosByViewId("$instagramPackage:id/direct_tab")
        }.getOrNull()?.forEach { if (it.isVisibleToUser && it.isSelected) return true }
        var hint = false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++
            val id = node.viewIdResourceName?.substringAfterLast('/')
            if (id != null && node.isVisibleToUser) {
                if (id.startsWith("row_feed")) return false
                if (dmIdHints.any { id.contains(it) }) hint = true
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return hint
    }

    /** [Surfaces.YT_VIDEO] while a regular video is up in the full player and guarded, else null. */
    private fun ytVideoSurface(root: AccessibilityNodeInfo): String? =
        Surfaces.YT_VIDEO.takeIf { guarded(it) && onWatchVideo(root) }

    /**
     * A regular YouTube video in the watch player, expanded or full screen. The
     * player (`watch_player`) must span the window's width, which rejects the
     * miniplayer it shrinks into, and the Shorts player must not be up.
     */
    private fun onWatchVideo(root: AccessibilityNodeInfo): Boolean {
        val win = Rect().also { root.getBoundsInScreen(it) }
        if (win.width() <= 0) return false
        if (anyVisible(root, "$youtubePackage:id/reel_recycler")) return false
        runCatching {
            root.findAccessibilityNodeInfosByViewId("$youtubePackage:id/watch_player")
        }.getOrNull()?.forEach {
            if (it.isVisibleToUser) {
                val b = Rect().also { r -> it.getBoundsInScreen(r) }
                if (onScreenLargeVideo(b, win)) return true
            }
        }
        return false
    }

    /** Tap the miniplayer's close button if one is showing, so a blocked video stops playing. */
    private fun closeMiniPlayer(root: AccessibilityNodeInfo) {
        val byId = runCatching {
            root.findAccessibilityNodeInfosByViewId("$youtubePackage:id/floaty_close_button")
        }.getOrNull().orEmpty()
        val byLabel = runCatching {
            root.findAccessibilityNodeInfosByText("Close miniplayer")
        }.getOrNull().orEmpty()
        val button = (byId + byLabel).firstOrNull { it.isVisibleToUser } ?: return
        if (runCatching { button.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
            Log.d(TAG, "closed the YouTube miniplayer")
        }
    }

    private fun anyVisible(root: AccessibilityNodeInfo, viewId: String): Boolean =
        runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull()
            ?.any { it.isVisibleToUser } == true

    /**
     * Log a change of surface (a guarded one, a block, or none). On "none", the
     * screen's first view ids are included: that is how an undetected surface
     * (a new IG build's DM screen, say) gets tuned on a real phone.
     */
    private fun logSurface(label: String, root: AccessibilityNodeInfo? = null) =
        engine.logSurface(label) { root?.let { " ids=" + collectViewIdFragments(it, 15).joinToString(",") } ?: "" }

    /** Is this part of IG/YT guarded (counted in Guilt, blocked in Block)? See [Surfaces]. */
    private fun guarded(key: String): Boolean = Surfaces.isGuarded(prefs, key)

    /** Every part of [pkg] is guarded, so the whole app is. */
    private fun appGuarded(pkg: String?): Boolean = when (pkg) {
        instagramPackage -> Surfaces.isAppGuarded(prefs, Surfaces.INSTAGRAM)
        youtubePackage -> Surfaces.isAppGuarded(prefs, Surfaces.YOUTUBE)
        else -> Surfaces.isCustomGuarded(prefs, pkg)
    }

    /**
     * An app the user added to the Apps sheet is in front. It is guarded whole:
     * Block keeps you out, Guilt counts all of it with the pill up, like a reel.
     * Driven by window-switch events alone (plus the pill ticker), so an added
     * app never turns on the content-event stream Instagram/YouTube need.
     */
    private fun onCustomApp(pkg: String) {
        mainHandler.removeCallbacks(settleCheck)
        engine.onWholeApp(pkg)
    }

    /**
     * Block mode for a full-screen-only platform (YouTube Shorts): Back-press on
     * sight with a brief "Blocked" pill, else let the overlays fade after a grace.
     */
    private fun handleBlockFullScreen(inReels: Boolean) {
        if (inReels) {
            mainHandler.removeCallbacks(hideRunnable)
            hideCatCover()
            engine.backThrottled()
            engine.renderBlocked()
        } else if (engine.overlayShown || catCoverShown) {
            mainHandler.removeCallbacks(hideRunnable)
            mainHandler.postDelayed(hideRunnable, hideDelayMs)
        }
    }

    /**
     * Block mode for Instagram. An accessibility event just kicks the self-scheduling
     * [coverTicker]; the actual decision lives in [refreshCover] so events and the
     * ticker share one code path. Starting the ticker here means the cover keeps
     * tracking (and hides itself) even after IG stops emitting events.
     */
    private fun handleBlockInstagram() {
        if (refreshCover()) startCoverTicker()
    }

    private fun startCoverTicker() {
        if (coverTickerRunning) return
        coverTickerRunning = true
        mainHandler.postDelayed(coverTicker, coverTickMs)
    }

    private fun stopCoverTicker() {
        coverTickerRunning = false
        mainHandler.removeCallbacks(coverTicker)
    }

    /**
     * One Block-mode decision for the CURRENT Instagram screen. Returns true while the
     * block is up (so the ticker keeps polling), false once we're clear.
     *  - Full-screen Reels player → Back-press (+ "Blocked" pill), stop covering.
     *  - On the home feed → blank the whole feed with the touch-eating cat cover.
     *  - A couple of empty scans in a row → uncover. This is what makes leaving the
     *    feed (or switching tabs) feel instant without flickering on a dropped frame.
     */
    /**
     * Keeps polling (returns true) the whole time Instagram is foreground, so the block
     * shows/hides within one tick (~55ms) of any screen change — including snapping back
     * the instant a story closes onto the feed. Returns false only when we've left IG or
     * block mode, which stops the ticker until the next event restarts it.
     */
    /**
     * Keeps polling (returns true) the whole time Instagram is foreground, so the block
     * shows/hides within one tick (~55ms) of any screen change. The decision is driven
     * by a single fast signal — the bottom-nav HOME TAB being selected — so switching to
     * Reels/Messages/Search/Profile (or opening a story) uncovers INSTANTLY: we don't do
     * any heavy tree work unless we're actually on the feed and about to draw the block.
     */
    private fun refreshCover(): Boolean {
        if (!engine.isBlockingNow()) { removeCatCover(); return false }
        if (engine.nudgeModalShown) return true // hold the cover while the limit alert is up
        val root = rootInActiveWindow ?: return true // transient; keep polling
        if (root.packageName?.toString() != instagramPackage) { removeCatCover(); return false }
        if (appGuarded(instagramPackage)) { removeCatCover(); engine.bounceHome(instagramPackage); return false }

        val win = Rect().also { root.getBoundsInScreen(it) }

        // A guarded story or full-screen reel → bounce out (and uncover). An
        // unguarded one is left alone. One direct lookup each.
        val bounce = when {
            anyVisible(root, "$instagramPackage:id/reel_viewer_root") ->
                Surfaces.IG_STORIES.takeIf { guarded(it) } ?: run { hideCatCover(); return true }
            isFullScreenReel(root, win) ->
                Surfaces.IG_REELS.takeIf { guarded(it) } ?: run { hideCatCover(); return true }
            else -> null
        }
        if (bounce != null) {
            bounceOut(bounce)
            return true
        }

        // On/off signal: the Home tab is selected, OR a real feed post is on screen.
        // Both are needed — the Home tab's `isSelected` flips reliably when you switch
        // tabs, but Instagram often DOESN'T set it on a freshly-opened feed (cold start),
        // where a visible `row_feed_profile_header` is the dependable tell instead. Either
        // way Explore/Reels/Profile/DMs and stories don't expose a visible feed post.
        var feedTabSelected = false
        var navTop = -1
        runCatching {
            root.findAccessibilityNodeInfosByViewId("$instagramPackage:id/feed_tab")
        }.getOrNull()?.forEach { n ->
            if (n.isVisibleToUser) {
                if (n.isSelected) feedTabSelected = true
                val b = Rect().also { n.getBoundsInScreen(it) }
                if (win.height() > 0 && b.top > win.top + win.height() / 2 &&
                    (navTop < 0 || b.top < navTop)
                ) navTop = b.top
            }
        }
        var feedContentTop = -1
        runCatching {
            root.findAccessibilityNodeInfosByViewId("$instagramPackage:id/row_feed_profile_header")
        }.getOrNull()?.forEach { n ->
            if (n.isVisibleToUser) {
                val b = Rect().also { n.getBoundsInScreen(it) }
                if (feedContentTop < 0 || b.top < feedContentTop) feedContentTop = b.top
            }
        }
        if (!feedTabSelected && feedContentTop < 0) {
            hideCatCover()
            // Off the feed: the only other thing to catch here is a guarded DM screen.
            if (guarded(Surfaces.IG_DMS) && onDms(root)) bounceOut(Surfaces.IG_DMS) else engine.hideOverlay()
            return true
        }
        if (!guarded(Surfaces.IG_FEED)) { hideCatCover(); return true }

        // On the home feed → work out the block bounds and show. With stories
        // guarded too, the cover takes the tray as well; otherwise the tray is left
        // out so its circles stay tappable.
        val appBarBottom = win.top + dp(85)
        val top = if (guarded(Surfaces.IG_STORIES)) appBarBottom else maxOf(appBarBottom, feedContentTop)
        val bottom = if (navTop > win.top + win.height() / 2) navTop else win.bottom - dp(60)
        if (win.width() <= 0 || bottom <= top) { hideCatCover(); return true }

        engine.hideOverlay() // the cover is the feedback here; don't also show the pill
        showBlockCover(Rect(win.left, top, win.right, bottom))
        // Guard the stories-tray strip against scroll while leaving the circles tappable.
        if (!guarded(Surfaces.IG_STORIES) && feedContentTop > appBarBottom + dp(36)) {
            showTrayCover(Rect(win.left, appBarBottom, win.right, feedContentTop))
        } else {
            hideTrayCover()
        }
        return true
    }

    /** Back out of a blocked Instagram surface with a brief "Blocked" pill. */
    private fun bounceOut(surface: String) {
        logSurface("blocked $surface")
        hideCatCover()
        engine.backThrottled()
        engine.renderBlocked()
        mainHandler.removeCallbacks(hideRunnable)
        mainHandler.postDelayed(hideRunnable, hideDelayMs)
    }

    /** Full-screen Reels player? One direct lookup of the clips pager, must cover the window. */
    private fun isFullScreenReel(root: AccessibilityNodeInfo, win: Rect): Boolean {
        val pagers = runCatching {
            root.findAccessibilityNodeInfosByViewId("$instagramPackage:id/clips_viewer_view_pager")
        }.getOrNull() ?: return false
        for (p in pagers) if (p.isVisibleToUser && coversScreen(root, p)) return true
        return false
    }

    private fun nodeText(node: AccessibilityNodeInfo): String? =
        node.text?.toString()?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }

    private fun debugText(root: AccessibilityNodeInfo, hit: Detected?): String {
        val ids = collectViewIdFragments(root, 6).joinToString(", ")
        return buildString {
            append("hit=").append(hit != null).append("  n=").append(engine.currentCount()).append('\n')
            append("key=").append(hit?.key ?: "—").append('\n')
            append("ids=").append(if (ids.isBlank()) "—" else ids)
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        mainHandler.removeCallbacks(hideRunnable)
        stopCoverTicker()
        removeCatCover()
        // The pill, the sheets, the timer, the installs watch and every callback.
        engine.release()
        // Precise mode is off: Standard mode takes over when its permissions are
        // there, without waiting for Wilt to be opened.
        UsageGuard.accessibilityConnected = false
        UsageGuard.ensureFromBackground(applicationContext)
        return super.onUnbind(intent)
    }

    // --- Detection heuristics (tuning lives here) ------------------------------

    /** A confirmed full-screen reel/short and its identity [key] (null until loaded). */
    private class Detected(val key: String?)

    /**
     * THE single source of truth for "are we on a full-screen Reel, and which one".
     * Every reel-related action — block-mode Back, guilt counting, the time meter —
     * consumes this one result, so they can never disagree on what a reel is.
     * Returns null unless the dedicated full-screen player actually fills the window.
     *
     * Anchor on ids that exist ONLY in the dedicated full-screen Reels player
     * (Instagram's ClipsViewerFragment), verified against a real device tree and
     * corroborated by every mature open-source IG reel-blocker (curbox, etc.):
     *
     *   - clips_viewer_view_pager: the vertical full-screen ReboundViewPager
     *     holding the swipeable reels. The home feed, Explore, and profile Reels
     *     grids are RecyclerViews and never have it; DM reel-preview bubbles don't.
     *   - clips_ufi_component / clips_author_username / clips_captions_component:
     *     per-reel chrome, present only once a reel has actually rendered. Requiring
     *     at least one rejects the transient/empty clips container, while OR-ing
     *     them survives IG's chrome-stripped fullscreen variants. The author +
     *     caption text double as the per-reel identity [key].
     *
     * We deliberately do NOT match the bottom-nav Reels tab (clips_tab, on every
     * screen), "Reel by" text (feed + DM-shared reels carry it too), nor the story
     * player (reel_viewer_root) — all historical false positives.
     *
     * The id pair alone is NOT enough: IG keeps recycled/off-screen pager nodes in
     * the tree during transitions, and embedded reels surface partial nodes. So we
     * additionally require the pager to be visible AND to physically fill the window
     * (coversScreen) — this is what stops Block mode from pressing Back on DM
     * bubbles, feed items, and the reel sliding away mid-transition.
     */
    private fun detectReel(root: AccessibilityNodeInfo): Detected? {
        var pager: AccessibilityNodeInfo? = null
        var hasReelChrome = false
        var author: String? = null
        var caption: String? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++
            node.viewIdResourceName?.let { id ->
                when {
                    // Stories - never the Reels player. Bail the whole detection.
                    id.endsWith("reel_viewer_root") -> return null
                    id.endsWith("clips_viewer_view_pager") ->
                        if (pager == null && node.isVisibleToUser) pager = node
                    id.endsWith("clips_ufi_component") ->
                        if (node.isVisibleToUser) hasReelChrome = true
                    id.endsWith("clips_author_username") -> {
                        hasReelChrome = true
                        if (author == null) author = nodeText(node)
                    }
                    id.endsWith("clips_captions_component") -> {
                        hasReelChrome = true
                        if (caption == null) caption = nodeText(node)
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        val visiblePager = pager ?: return null
        if (!hasReelChrome) return null
        if (!coversScreen(root, visiblePager)) return null
        // Identity: author + caption prefix (taken before IG's "… more" truncation
        // so an expanding caption doesn't read as a different reel). Null until loaded.
        val key = buildString {
            author?.trim()?.let { append(it) }
            append('|')
            caption?.trim()?.take(48)?.let { append(it) }
        }.trim('|').ifBlank { null }
        return Detected(key)
    }

    /**
     * Guilt-mode reel detection — broader than [detectReel]. Counts two cases the
     * strict full-screen detector misses, because in guilt mode we only measure, so
     * anything you're actually watching should count:
     *
     *   1. The dedicated Reels player, via its `clips_*` chrome (like the strict
     *      detector, but without requiring full-window coverage).
     *   2. A video playing inline in the HOME FEED — delegated to [detectFeedVideo],
     *      which is fenced tightly to the focused feed row (see its doc).
     */
    private fun detectReelGuilt(root: AccessibilityNodeInfo): Detected? {
        var hasReelChrome = false
        var author: String? = null
        var caption: String? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++
            node.viewIdResourceName?.let { id ->
                when {
                    id.endsWith("reel_viewer_root") -> return null // stories, not reels
                    id.endsWith("clips_ufi_component") ->
                        if (node.isVisibleToUser) hasReelChrome = true
                    id.endsWith("clips_author_username") ->
                        if (node.isVisibleToUser) {
                            hasReelChrome = true
                            if (author == null) author = nodeText(node)
                        }
                    id.endsWith("clips_captions_component") ->
                        if (node.isVisibleToUser) {
                            hasReelChrome = true
                            if (caption == null) caption = nodeText(node)
                        }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        // Case 1: dedicated Reels player. Unguarded reels count nothing, and
        // must not fall through to the feed-video case either.
        if (hasReelChrome) {
            if (!guarded(Surfaces.IG_REELS)) return null
            val key = buildString {
                author?.trim()?.let { append(it) }
                append('|')
                caption?.trim()?.take(48)?.let { append(it) }
            }.trim('|').ifBlank { null }
            return Detected(key)
        }

        // Case 2: inline home-feed video.
        if (!guarded(Surfaces.IG_FEED)) return null
        return detectFeedVideo(root)?.let { Detected(it.key) }
    }

    /** An inline home-feed video: its on-screen [bounds] and its identity [key]. */
    private class FeedVideo(val bounds: Rect, val key: String?)

    /**
     * Detect a video playing inline in the Instagram HOME FEED, returning the
     * playing `video_container`'s screen bounds (so Block mode can cover it) and a
     * stable per-post identity key. Shared by guilt counting and block-mode covering.
     *
     * Fenced tightly to the focused feed row so it never reacts to anything else:
     * it fires ONLY when the feed UFI bar (`row_feed_view_group_buttons`, which
     * renders only for the focused feed row) is present AND a `video_container`
     * fills the row's width. That excludes DMs/messages (those are `direct_*` with
     * no `row_feed_*`), Explore and profile reel grids (thumbnails, no large playing
     * video + no feed UFI), the suggested-reels carousel (small previews), and photo
     * posts (no `video_container`). Stories (`reel_viewer_root`) bail out.
     */
    private fun detectFeedVideo(root: AccessibilityNodeInfo): FeedVideo? {
        // "We're in the home-feed timeline" — ANY visible `row_feed_*` node proves it
        // (those ids exist only in feed rows, never DMs/Explore/grids). We use this
        // broad signal rather than the UFI bar specifically, because once a reel fills
        // the viewport its own like/comment bar scrolls off the bottom — the very
        // moment we most need to cover it. The post header usually stays on screen.
        var feedContext = false
        var videoBox: Rect? = null
        var author: String? = null
        var headerDesc: String? = null

        val win = Rect().also { root.getBoundsInScreen(it) }
        if (win.width() <= 0) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++
            node.viewIdResourceName?.let { id ->
                when {
                    id.endsWith("reel_viewer_root") -> return null // stories
                    id.contains("row_feed_profile_header") ->
                        if (node.isVisibleToUser) {
                            feedContext = true
                            if (headerDesc == null) headerDesc = node.contentDescription?.toString()
                        }
                    id.contains("row_feed_photo_profile_name") ->
                        if (node.isVisibleToUser) {
                            feedContext = true
                            if (author == null) author = nodeText(node)
                        }
                    id.contains("row_feed") ->
                        if (node.isVisibleToUser) feedContext = true
                    id.endsWith("video_container") ->
                        if (node.isVisibleToUser && videoBox == null) {
                            val box = Rect().also { node.getBoundsInScreen(it) }
                            if (onScreenLargeVideo(box, win)) videoBox = box
                        }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        if (!feedContext) return null
        val box = videoBox ?: return null
        // Identity = the feed header's description with its drifting relative
        // timestamp ("9 hours ago") stripped, falling back to the author handle.
        val key = (headerDesc?.let { stripRelativeTime(it) } ?: author)?.trim()?.ifBlank { null }
        return FeedVideo(box, key)
    }

    /**
     * Is [box] a large video that's actually ON this screen (not an off-screen
     * ViewPager neighbour)? IG keeps the feed tab alive beside Explore/Reels in a
     * horizontal pager, and its `video_container` still reports visible — just parked
     * at x≈-width. We require the box to fill the row's width AND straddle the visible
     * horizontal centre, which rejects those parked neighbours so the cover releases
     * the moment you leave the feed tab.
     */
    private fun onScreenLargeVideo(box: Rect, win: Rect): Boolean {
        if (win.width() <= 0) return false
        if (box.width() < win.width() * 0.90f) return false
        val cx = win.centerX()
        if (box.left > cx || box.right < cx) return false
        return box.bottom > win.top && box.top < win.bottom
    }

    /** Drop a trailing relative timestamp so a post's key doesn't drift as time passes. */
    private fun stripRelativeTime(s: String): String =
        s.replace(
            Regex(
                "\\s*\\d+\\s*(s|m|h|d|w|second|minute|hour|day|week|month|year)s?\\s*ago\\s*$",
                RegexOption.IGNORE_CASE
            ),
            ""
        ).replace(Regex("\\s*(just now|now)\\s*$", RegexOption.IGNORE_CASE), "").trim()

    /**
     * YouTube Shorts analog of [detectReel]. Anchors on `reel_recycler` — the
     * vertical RecyclerView of the full-screen Shorts player, which (unlike IG) is
     * absent from the home Shorts shelf, search, and watch page, so it alone
     * excludes those. We still require it to fill the window (coversScreen) to
     * reject any embedded variant and recycled/off-screen nodes.
     *
     * Identity: YouTube exposes no clean author/title nodes (heavy obfuscation), so
     * we concatenate all text under `reel_player_page_content` and cleanse the fixed
     * chrome strings, then de-dup by the same word-overlap as reels. Verified
     * against curbox + ReVanced, which both anchor on `reel_recycler`.
     */
    private fun detectShort(root: AccessibilityNodeInfo): Detected? {
        var recycler: AccessibilityNodeInfo? = null
        var pageContent: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++
            node.viewIdResourceName?.let { id ->
                when {
                    id.endsWith("reel_recycler") ->
                        if (recycler == null && node.isVisibleToUser) recycler = node
                    id.endsWith("reel_player_page_content") ->
                        if (pageContent == null && node.isVisibleToUser) pageContent = node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        val player = recycler ?: return null
        if (!coversScreen(root, player)) return null
        return Detected(shortKey(pageContent ?: player))
    }

    /**
     * Guilt-mode shorts detection — broader than [detectShort]. Same `reel_recycler`
     * anchor (which only exists in the full-screen Shorts player, so the home Shorts
     * shelf of thumbnails still won't count), but without the strict full-window
     * coverage gate, so transitions and slightly-inset players still accrue time.
     */
    private fun detectShortGuilt(root: AccessibilityNodeInfo): Detected? {
        var recycler: AccessibilityNodeInfo? = null
        var pageContent: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++
            node.viewIdResourceName?.let { id ->
                when {
                    id.endsWith("reel_recycler") ->
                        if (recycler == null && node.isVisibleToUser) recycler = node
                    id.endsWith("reel_player_page_content") ->
                        if (pageContent == null && node.isVisibleToUser) pageContent = node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        val player = recycler ?: return null
        return Detected(shortKey(pageContent ?: player))
    }

    /**
     * Per-Short identity: all text + content-descriptions under the page-content
     * node, with YouTube's fixed chrome stripped out. Null until the overlay has
     * loaded enough to be meaningful (or when it's clearly a non-Short layout).
     */
    private fun shortKey(node: AccessibilityNodeInfo): String? {
        val raw = StringBuilder()
        collectText(node, raw, 0)
        val s = raw.toString()
            .replace("Video Progress", "")
            .replace("Tap to watch live", "")
            .replace("Go to channel", "")
            .replace("SearchMoreHomeHomeShortsShortsCreateSubscriptions", "")
            .trim()
        if (s.contains("PostPostPostlike")) return null // not a Short layout
        if (s.length <= 15) return null // not loaded yet — wait for a later event
        return s
    }

    private fun collectText(node: AccessibilityNodeInfo, out: StringBuilder, depth: Int) {
        if (depth > 40) return
        node.text?.let { if (it.isNotBlank()) out.append(it) }
        node.contentDescription?.let { if (it.isNotBlank()) out.append(it) }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectText(it, out, depth + 1) }
        }
    }

    /**
     * The immersive Reels player fills its window; an embedded reel (a home-feed
     * item, a DM preview bubble) or a recycled/transitioning pager node does not.
     * Compare the pager's on-screen box to the active window's box rather than to a
     * fixed pixel size, so the test holds across devices, insets, and split-screen.
     */
    private fun coversScreen(root: AccessibilityNodeInfo, pager: AccessibilityNodeInfo): Boolean {
        val win = Rect().also { root.getBoundsInScreen(it) }
        val box = Rect().also { pager.getBoundsInScreen(it) }
        val w = win.width()
        val h = win.height()
        if (w <= 0 || h <= 0) return false
        // Off-screen / recycled pager parked outside the window.
        if (box.right <= win.left || box.left >= win.right) return false
        return box.width() >= w * 0.90f && box.height() >= h * 0.75f
    }

    // --- Block-mode cat cover (inline feed reels) ------------------------------

    /**
     * Show the full-feed block at [bounds] (the feed area, above the bottom nav). The
     * line rotates each time the block re-appears and the cat is dressed and wilted to
     * match today, then both stay put while it's up. We only push a layout when first
     * revealing or when the bounds actually change, so a steady block doesn't churn
     * updateViewLayout every tick.
     */
    private fun showBlockCover(bounds: Rect) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!Settings.canDrawOverlays(this)) return
        if (bounds.width() <= 0 || bounds.height() <= 0) return
        if (catLayers.isEmpty()) buildCatCover()
        if (catLayers.isEmpty()) return

        val fresh = !catCoverVisible
        if (fresh) {
            // The cat as it is right now, in what it wears, and the next line.
            val idx = blockShowSeq++
            catFigureView?.let { CatFigureLayers.bind(it, engine.catStage(), Closet.outfit(prefs)) }
            catTextView?.text = coverLines[idx % coverLines.size]
        }
        if (fresh || bounds != lastCoverBounds) {
            lastCoverBounds = Rect(bounds)
            for (layer in catLayers) {
                val lp = layer.layoutParams as WindowManager.LayoutParams
                lp.x = bounds.left
                lp.y = bounds.top
                lp.width = bounds.width()
                lp.height = bounds.height()
                lp.alpha = 1f
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                runCatching { windowManager?.updateViewLayout(layer, lp) }
            }
        }
        catCoverVisible = true
    }

    private fun buildCatCover() {
        // Bottom-to-top: plain dark layers for occlusion, the cat card only on top.
        for (i in 0 until catCoverLayerCount) {
            val cover = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor("#050507"))
                isClickable = true // swallow taps/scrolls inside the block
                setOnClickListener { /* eat */ }
            }
            if (i == catCoverLayerCount - 1) {
                val img = CatFigureLayers.figure(this)
                val label = TextView(this).apply {
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    typeface = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setLineSpacing(dp(3).toFloat(), 1f)
                }
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(24), dp(24), dp(24), dp(24))
                    addView(img, LinearLayout.LayoutParams(dp(110), dp(180)))
                    addView(
                        label,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(20) }
                    )
                }
                cover.addView(
                    card,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                    )
                )
                catFigureView = img
                catTextView = label
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                // No NOT_TOUCHABLE → the cover CONSUMES touches inside its bounds, so the
                // feed can't be scrolled. NOT_FOCUSABLE keeps it from grabbing the keyboard;
                // NOT_TOUCH_MODAL lets touches OUTSIDE its bounds (the bottom nav) through so
                // you can still leave. LAYOUT_IN_SCREEN/NO_LIMITS → absolute screen coords.
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                alpha = 0f // built hidden; showBlockCover reveals
            }
            runCatching {
                windowManager?.addView(cover, params)
                catLayers.add(cover)
            }
        }
    }

    /** Hide the cover by making the (persistent) layers transparent — no removeView.
     *  Does NOT touch the ticker; its lifecycle is driven by [refreshCover]'s return. */
    private fun hideCatCover() {
        hideTrayCover()
        if (!catCoverVisible) return
        catCoverVisible = false
        lastCoverBounds = null
        for (layer in catLayers) {
            val lp = layer.layoutParams as WindowManager.LayoutParams
            lp.alpha = 0f
            // Invisible must also mean intangible: alpha is visual-only, and a
            // hidden-but-touchable layer would keep eating taps inside its old bounds.
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { windowManager?.updateViewLayout(layer, lp) }
        }
    }

    /**
     * Real teardown of the cover + tray windows. Called whenever we are no longer
     * actively covering inside Instagram (leave-app, screen-off, block-mode-off,
     * unbind): payment apps refuse to run while any foreign overlay window exists,
     * so nothing may stay attached outside a tracked app. Layers rebuild lazily.
     */
    private fun removeCatCover() {
        for (layer in catLayers) runCatching { windowManager?.removeView(layer) }
        catLayers.clear()
        catFigureView = null
        catTextView = null
        catCoverVisible = false
        lastCoverBounds = null
        trayCover?.let { runCatching { windowManager?.removeView(it) } }
        trayCover = null
        trayCoverActive = false
    }

    // --- Stories-tray scroll guard --------------------------------------------

    /**
     * Show/move the transparent interceptor over the stories tray at [band]. It eats
     * drags (so the feed can't be scrolled from the tray) but forwards a genuine tap to
     * the story circle under it via an accessibility click — so stories stay watchable.
     */
    private fun showTrayCover(band: Rect) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!Settings.canDrawOverlays(this)) return
        if (band.width() <= 0 || band.height() <= 0) { hideTrayCover(); return }
        if (trayCover == null) buildTrayCover()
        val view = trayCover ?: return
        val lp = view.layoutParams as WindowManager.LayoutParams
        // Eat touches (so a vertical drag can't scroll the blocked feed) — but never
        // re-arm mid-tap: while a forwarded tap is in flight the cover must stay
        // pass-through, and this runs every ~180ms from the cover ticker.
        lp.flags = if (trayForwarding) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        lp.x = band.left
        lp.y = band.top
        lp.width = band.width()
        lp.height = band.height()
        runCatching { windowManager?.updateViewLayout(view, lp) }
        trayCoverActive = true
    }

    /** Toggle whether the tray cover eats touches (true) or lets them pass through (false). */
    private fun setTrayTouchable(touchable: Boolean) {
        val view = trayCover ?: return
        val lp = view.layoutParams as WindowManager.LayoutParams
        lp.flags = if (touchable) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager?.updateViewLayout(view, lp) }
    }

    private fun hideTrayCover() {
        if (!trayCoverActive) return
        trayCoverActive = false
        val view = trayCover ?: return
        val lp = view.layoutParams as WindowManager.LayoutParams
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE // pass through when idle
        runCatching { windowManager?.updateViewLayout(view, lp) }
    }

    private fun buildTrayCover() {
        val view = View(this).apply {
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        trayDownX = e.rawX; trayDownY = e.rawY
                        trayDownAt = System.currentTimeMillis()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        // Classify the gesture on release. The cover eats EVERY gesture
                        // (so a vertical drag can never scroll the blocked feed from up
                        // here), then replays only the story-tray-safe ones via
                        // accessibility actions — no synthetic touch, so the replay can't
                        // re-enter this same overlay:
                        //   - a near-stationary touch → tap → forward a click to the circle
                        //   - a mostly-horizontal drag → scroll the stories row itself
                        //   - anything else (a vertical drag) → swallow it
                        val dx = e.rawX - trayDownX
                        val dy = e.rawY - trayDownY
                        val dist = Math.hypot(dx.toDouble(), dy.toDouble())
                        val held = System.currentTimeMillis() - trayDownAt
                        // Looser than before (was 16dp/350ms): some users' taps drift a
                        // little or linger, and were being eaten as drags — so the story
                        // never opened.
                        if (dist < dp(24) && held < 600L) {
                            clickNodeAt(e.rawX.toInt(), e.rawY.toInt())
                        } else if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > dp(24)) {
                            // Swiping the finger LEFT (dx < 0) reveals later stories →
                            // scroll the row forward; RIGHT scrolls it back.
                            scrollTrayAt(trayDownX.toInt(), trayDownY.toInt(), forward = dx < 0)
                        }
                        true // always consume so a drag never scrolls the feed
                    }
                    else -> true
                }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, // built idle
            PixelFormat.TRANSPARENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        runCatching {
            windowManager?.addView(view, params)
            trayCover = view
        }
    }

    /**
     * Forward a tap to the story circle under (x, y). Prefer an accessibility click on
     * the clickable node when IG exposes one (cheap, no window churn). Many IG builds
     * DON'T mark the story ring clickable, though — there `deepestClickableAt` returns
     * null (or the click isn't accepted), and because the cover already ate the real
     * touch the story would never open. Fall back to a real synthetic tap through the
     * cover so it works regardless of IG's accessibility tree.
     */
    private fun clickNodeAt(x: Int, y: Int) {
        val node = rootInActiveWindow?.let { deepestClickableAt(it, x, y) }
        val clicked = node != null &&
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        if (!clicked) tapThrough(x, y)
    }

    /**
     * Land a REAL tap on Instagram at (x, y) by briefly making the tray cover
     * pass-through and dispatching a one-shot tap gesture, then re-arming the cover so
     * a later drag still can't scroll the blocked feed. Requires
     * `android:canPerformGestures="true"` on the accessibility service. The stroke
     * starts 50ms out so WindowManager has applied the pass-through flag before the tap
     * lands — otherwise it could re-hit this same overlay.
     */
    private fun tapThrough(x: Int, y: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        if (trayCover == null) return
        trayForwarding = true
        setTrayTouchable(false)
        val restore = Runnable {
            trayForwarding = false
            if (trayCoverActive) setTrayTouchable(true)
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 50L, 40L))
            .build()
        val dispatched = runCatching {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(d: GestureDescription?) = restore.run()
                    override fun onCancelled(d: GestureDescription?) = restore.run()
                },
                mainHandler,
            )
        }.getOrDefault(false)
        if (!dispatched) restore.run()
    }

    /** Deepest visible clickable node whose bounds contain (x, y), or null. */
    private fun deepestClickableAt(node: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val b = Rect().also { node.getBoundsInScreen(it) }
        if (!b.contains(x, y)) return null
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { deepestClickableAt(it, x, y)?.let { hit -> return hit } }
        }
        return if (node.isClickable) node else null
    }

    /**
     * Scroll the stories row under (x, y) by one step. Drives the tray's own
     * scrollable node through accessibility actions rather than synthesizing a swipe,
     * so it can't bounce off this overlay — the cover eats the real drag, this nudges
     * the underlying RecyclerView a page in the matching direction.
     */
    private fun scrollTrayAt(x: Int, y: Int, forward: Boolean) {
        val root = rootInActiveWindow ?: return
        val node = deepestScrollableAt(root, x, y) ?: return
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        runCatching { node.performAction(action) }
    }

    /** Deepest visible scrollable node whose bounds contain (x, y), or null. */
    private fun deepestScrollableAt(node: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val b = Rect().also { node.getBoundsInScreen(it) }
        if (!b.contains(x, y)) return null
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { deepestScrollableAt(it, x, y)?.let { hit -> return hit } }
        }
        return if (node.isScrollable) node else null
    }

    // --- Node-tree traversal helpers ------------------------------------------

    private fun findByIdFragment(
        root: AccessibilityNodeInfo,
        fragment: String,
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++
            node.viewIdResourceName?.let { if (it.contains(fragment, ignoreCase = true)) return node }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /** Debug aid: the trailing segment of the first few non-null view ids. */
    private fun collectViewIdFragments(
        root: AccessibilityNodeInfo,
        limit: Int,
    ): List<String> {
        val results = LinkedHashSet<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000 && results.size < limit) {
            val node = queue.removeFirst()
            visited++
            node.viewIdResourceName?.substringAfterLast('/')?.let {
                if (it.isNotBlank()) results.add(it)
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return results.toList()
    }
}
