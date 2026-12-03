package expo.modules.wiltnative

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.View
import android.view.WindowManager

/**
 * Which of Wilt's two watchers should run. The mode is derived, never stored:
 *  - Precise: Wilt's accessibility service is enabled. It does all the work.
 *  - Standard: it is not, and Usage access and the overlay permission are
 *    granted. The app's UsageGuardService (a foreground service) watches which
 *    app is in front and guards whole apps.
 *  - Neither: not set up.
 * The JS side keeps the same rule in components/guardmode.ts.
 *
 * Lives in the module so the bridge and the app's services share it; the app's
 * service is reached by class name, which this module cannot import.
 */
object UsageGuard {
  private const val TAG = "Wilt"

  /** Set by UsageGuardService itself while it is up in this process. */
  @Volatile
  var running = false

  /** Usage access (GET_USAGE_STATS) granted, in Settings or over adb. */
  fun hasUsageAccess(context: Context): Boolean {
    val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
    } else {
      @Suppress("DEPRECATION")
      ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
    }
    return mode == AppOpsManager.MODE_ALLOWED || (
      mode == AppOpsManager.MODE_DEFAULT &&
        context.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) ==
        PackageManager.PERMISSION_GRANTED
      )
  }

  /** Wilt's accessibility service is in the enabled list (Precise mode). */
  fun accessibilityEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getString(
      context.contentResolver,
      Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ) ?: return false
    val pkg = context.packageName
    val target = "$pkg/$pkg.ReelAccessibilityService"
    val splitter = TextUtils.SimpleStringSplitter(':')
    splitter.setString(enabled)
    while (splitter.hasNext()) {
      if (splitter.next().equals(target, ignoreCase = true)) return true
    }
    return false
  }

  /**
   * Set by the accessibility service while it is actually connected in this
   * process. Enabled in Settings is not enough: a service can sit in the
   * enabled list without ever being bound (after a reinstall, or a crash the
   * system has not recovered from), and then nothing would be guarding.
   */
  @Volatile
  var accessibilityConnected = false

  /** Standard mode's two permissions are granted. */
  fun standardPermitted(context: Context): Boolean =
    Settings.canDrawOverlays(context) && hasUsageAccess(context)

  /**
   * Standard mode should be the one guarding: its permissions are granted and
   * Precise is not doing the work (off, or enabled but not connected).
   */
  fun shouldRun(context: Context): Boolean =
    standardPermitted(context) && !(accessibilityConnected && accessibilityEnabled(context))

  private fun serviceIntent(context: Context): Intent =
    Intent().setClassName(context.packageName, "${context.packageName}.UsageGuardService")

  /**
   * Start the service if it should run and is not running; stop it if it
   * should not. Cheap to call often: a settings read, an AppOps check and a
   * flag, and nothing else when the service is already where it should be.
   */
  fun ensure(context: Context) {
    val should = shouldRun(context)
    if (should == running) return
    val intent = serviceIntent(context)
    if (should) {
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
        else context.startService(intent)
      }.onFailure { Log.w(TAG, "could not start the usage guard", it) }
    } else {
      runCatching { context.stopService(intent) }
    }
  }

  /**
   * Hand over to Standard mode from the background, when the accessibility
   * service is switched off (Precise mode off) and Wilt is not on screen.
   *
   * Android 15 lets an app start a foreground service from the background on
   * the strength of the overlay permission only while one of its overlay
   * windows is visible. So put up a 1px transparent, untouchable one, start
   * the service once it has been drawn, and take it straight down again.
   * Settings can still list the service for a moment after it unbinds, so
   * look again a few times before giving up. Main thread only.
   */
  fun ensureFromBackground(context: Context, triesLeft: Int = 6) {
    val app = context.applicationContext
    val main = Handler(Looper.getMainLooper())
    if (running) return
    if (!shouldRun(app)) {
      if (triesLeft > 0) main.postDelayed({ ensureFromBackground(app, triesLeft - 1) }, 500L)
      return
    }
    val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    val probe = View(app)
    val params = WindowManager.LayoutParams(
      1, 1,
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
      PixelFormat.TRANSPARENT,
    )
    val shown = runCatching { wm?.addView(probe, params) }.isSuccess && wm != null
    main.postDelayed({
      ensure(app)
      if (shown) runCatching { wm?.removeView(probe) }
    }, if (shown) 250L else 0L)
  }
}
