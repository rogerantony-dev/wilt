package com.rogerantony.wilt

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import expo.modules.wiltnative.UsageGuard

/**
 * After a reboot or an app update, start Standard mode's [UsageGuardService]
 * when it should run, so guarding resumes without opening Wilt. Both
 * broadcasts are system-only, and both let an app start a foreground service
 * from the background.
 */
class GuardStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Log.d("Wilt", "guard start: ${action.substringAfterLast('.')}")
        UsageGuard.ensure(context)
    }
}
