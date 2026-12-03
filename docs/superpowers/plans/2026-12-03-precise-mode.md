# Standard Mode (Usage Access) With Opt-in Precise Mode: Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Wilt works without the Accessibility service by default, so Google Pay keeps working on Play installs, and today's Accessibility behaviour becomes an opt-in "Precise mode" with a Google Pay warning.

**Architecture:** The mode is derived, never stored: Precise when Wilt's accessibility service is enabled, otherwise Standard when Usage access and the overlay permission are granted. A new foreground service (`UsageGuardService`) polls `UsageEvents` for the app in front and guards whole apps only. The mode-independent half of `ReelAccessibilityService` (day accounting, timer, pill, nudge and limit sheets, widget) moves into a shared `GuardEngine` that both services drive.

**Tech Stack:** Kotlin (accessibility service, foreground service, Expo module), Expo SDK 56 config plugin, React Native + PanelUI, Jest.

**Spec:** the Design section below. Read `CLAUDE.md` first; its rules apply to every task.

## Why

Google Pay 359 shows "Payments blocked for safety" whenever a non-assistive accessibility service is enabled, and keeps the block until the phone restarts even after the service is switched off. Wilt 1.10.5 from Play triggers it. A pause inside GPay cannot fix it. Only running with the service not enabled avoids it.

## Design

**Modes**

| | Standard (default) | Precise (opt-in) |
|---|---|---|
| Needs | Draw over apps + Usage access | Draw over apps + Accessibility service |
| Runs in | `UsageGuardService` (foreground service) | `ReelAccessibilityService` (unchanged behaviour) |
| Instagram / YouTube | Guarded whole when ANY of the app's parts is guarded | Per part, as today |
| Added apps | Guarded whole, as today | As today |
| Guilt | Counts all time in a guarded app, pill up | As today |
| Block / over limit | Home screen plus the existing toast | As today (cover, back-bounce, or home) |
| Reel and Short counts | Not collected | As today |
| Google Pay | Works | Blocked until restart; the user is warned first |

- Mode rule (native and JS agree): `precise = accessibilityEnabled`; `standard = !precise && overlay && usageAccess`; else not set up.
- Existing users have the service enabled, so they stay in Precise with no migration. They see the Google Pay warning on the Precise row in the Apps sheet.
- The two services never run together. Accessibility connecting stops `UsageGuardService`; accessibility unbinding starts it if Standard's permissions are there.
- Payment apps (`PaymentPause.isPaymentApp`) are never blocked or counted in either mode, and no overlay window stays attached outside a guarded app in either mode.
- Standard must not call any AccessibilityService API. Home is reached with a `CATEGORY_HOME` activity intent (allowed from the background because the overlay permission is granted).

**Standard-mode polling**

- `UsageStatsManager.queryEvents(lastPollAt, now)` every 1000 ms; the app in front is the package of the latest `ACTIVITY_RESUMED` event. Seed on start from the last hour of events.
- Polling stops on `ACTION_SCREEN_OFF` (tear down overlays, stop the timer) and restarts on `ACTION_SCREEN_ON`.
- Each tick also checks the mode rule and calls `stopSelf()` if accessibility got enabled or Usage access was revoked.
- `git show 3a9ee98^:plugin/native/PaymentWatchService.kt` is the removed service that polled usage events; use it as the reference for the AppOps check, the foreground start and Samsung Freecess notes. This one is long-lived, so it uses foreground service type `specialUse`, not `shortService`.

## Global Constraints

- Edit `plugin/native/` and `modules/wiltnative/`, never `android/` (generated). New `.kt` files in `plugin/native/` are copied by `plugin/withReelCounter.js`; new manifest entries are added there too.
- No em dashes in anything a user reads. Copy is short, direct, a little cheeky.
- No new `useEffect`. Haptics only through `lib/haptics.ts`; a control owns its haptic. Icons only through `components/icons.tsx`.
- Sheets use `Sheet` / `TallSheet`; switch rows make the whole row the tap target with `accessibilityRole="switch"`.
- New state goes through prefs (`wilt_reels`) and the bridge with a safe default for old installs. JS stores no copy.
- Native overlays copy the design tokens by value; do not restyle them in this work.
- Before calling anything done: `npx jest`, `npx tsc --noEmit -p .`, and the Kotlin compile check from `CLAUDE.md`.
- Test only on `emulator-5554`. Never drive, install on, or reboot the phone (`RZCWA170EFF`).
- Work on a new branch `precise-mode`. Do not commit, push or open a PR; leave the changes in the working tree for review.
- Expo has changed: read https://docs.expo.dev/versions/v56.0.0/ before touching config-plugin or module API code.

## Review Focus

1. Accessibility is switched on while a guarded app is in front in Standard: the usage service must drop its pill and stop, and the timer must not double count (Task 2 emulator check).
2. Usage access revoked in Settings while Wilt runs: service stops, the app returns to the setup page instead of a dead dashboard (Task 4 Jest test `guardMode` returns `"none"`).
3. Reboot or app update in Standard: guarding resumes without opening Wilt (Task 2 emulator check with `adb reboot` on the emulator).
4. A payment app added to "Other apps" in Standard is still never bounced (Task 2 emulator check with the stand-in app, or a unit of logic review if no stand-in is built).
5. An old install with accessibility on and Usage access never granted stays fully working and is never sent to onboarding (Task 4 Jest test).

---

### Task 1: Extract `GuardEngine` from the accessibility service (no behaviour change)

**Files:**
- Create: `plugin/native/GuardEngine.kt`
- Modify: `plugin/native/ReelAccessibilityService.kt`

**Interfaces:**
- Produces:
  ```kotlin
  class GuardEngine(private val ctx: Context, private val host: Host) {
      interface Host {
          /** Leave the app in front for the home screen. */
          fun goHome()
          /** Step back out of a full-screen player. Standard mode goes home instead. */
          fun goBack()
      }
      val prefs: SharedPreferences
      fun ensureToday()
      fun currentMode(): String
      fun isBlockingNow(): Boolean
      fun limitMinutes(): Int
      fun currentSeconds(): Int
      fun appLabel(pkg: String?): String
      /** A wholly guarded app is in front: bounce it home when blocking, else count it with the pill up. */
      fun onWholeApp(pkg: String)
      /** Nothing guarded is in front: drop every overlay, stop the timer, refresh the widget. */
      fun onLeft()
      fun bounceHome(pkg: String)
      fun release()   // remove every window and callback; called from onUnbind / onDestroy
  }
  ```
  Plus whatever else the accessibility service needs from the moved code (pill render, timer start/stop, nudge and limit sheets, `sheet*` helpers, `feel`, widget update, counters' pref writes). Expose those as `internal` members; the list above is what Task 2 relies on.

- [x] **Step 1:** Move, verbatim, everything in `ReelAccessibilityService.kt` that needs only a `Context` into `GuardEngine`: prefs, day rollover and archive (`ensureToday`, `archiveDay`, `dayKey`, week and yesterday sums), seconds and count writes, `limitMinutes`, mode and auto-block rules, the reel timer, pill build/render/hide, nudge selection and sheets, the limit sheet, all `sheet*` helpers and colour constants, `feel`, `updateWidget`, `appLabel`, `bounceHome`, pill and nudge copy. Replace `performGlobalAction(GLOBAL_ACTION_HOME)` with `host.goHome()` and `GLOBAL_ACTION_BACK` inside moved code with `host.goBack()`.
- [x] **Step 2:** Keep in the accessibility service everything that touches the node tree or accessibility APIs: event handling, `setTrackedEvents`, `activeWindowPackage`, `handleWindowSwitch`, all `detect*` and surface functions, the Instagram cat cover and tray cover with their tickers and gesture forwarding, `refreshPill`'s node checks. It owns one `GuardEngine` and implements `Host` with `performGlobalAction`.
- [x] **Step 3:** `onCustomApp(pkg)` becomes a call to `engine.onWholeApp(pkg)`; `onLeftTrackedApp()` calls `engine.onLeft()` after its own cover teardown.
- [x] **Step 4:** Kotlin compile check (see `CLAUDE.md`). Expected: `BUILD SUCCESSFUL`.
- [x] **Step 5:** Emulator regression in Precise mode with the debug dev client: pill appears on YouTube Shorts and counts seconds, Block bounces a Short, an added app is sent home in Block, leaving a tracked app removes every Wilt window (`adb shell dumpsys window windows | grep -c com.rogerantony.wilt` shows no overlay windows on the launcher). _(Run partially: the emulator's YouTube 19.17 forces an update with no Play account, and Instagram is absent, so Shorts detection and the Short bounce could not be exercised. Ran instead: whole-YouTube pill and 1 s/s, whole-YouTube and added-app bounce home in Block, no windows on the launcher.)_

### Task 2: `UsageGuardService` and its lifecycle

**Files:**
- Create: `plugin/native/UsageGuardService.kt`, `plugin/native/UsageGuard.kt`, `plugin/native/GuardStartReceiver.kt` _(Deviation: `UsageGuard` lives in `modules/wiltnative/.../UsageGuard.kt` so the bridge can call it; it starts the service by class name. It also has `ensureFromBackground`, see Step 5.)_
- Modify: `modules/wiltnative/android/src/main/java/expo/modules/wiltnative/Surfaces.kt`, `plugin/native/ReelAccessibilityService.kt`, `plugin/withReelCounter.js`

**Interfaces:**
- Consumes: `GuardEngine` and `GuardEngine.Host` from Task 1.
- Produces:
  ```kotlin
  // Surfaces.kt
  /** Standard mode guards an app whole when any of its parts is guarded. */
  fun isAnyGuarded(prefs: SharedPreferences, parts: List<String>): Boolean

  // UsageGuard.kt (package com.rogerantony.wilt)
  object UsageGuard {
      fun hasUsageAccess(context: Context): Boolean          // AppOps OPSTR_GET_USAGE_STATS == MODE_ALLOWED
      fun accessibilityEnabled(context: Context): Boolean    // Wilt's service is in enabled_accessibility_services
      fun shouldRun(context: Context): Boolean               // !accessibilityEnabled && canDrawOverlays && hasUsageAccess
      /** Start the service if it should run and is not running; stop it if it should not. Cheap to call often. */
      fun ensure(context: Context)
  }
  ```

- [x] **Step 1:** `Surfaces.isAnyGuarded` as `parts.any { isGuarded(prefs, it) }`.
- [x] **Step 2:** `UsageGuardService`: a started, `START_STICKY` foreground service, type `specialUse`. Notification channel id `wilt_guard`, name "Wilt is on", importance MIN, no badge; title "Wilt is on.", text "Watching the apps you picked." Tapping it opens Wilt. It owns a `GuardEngine` whose `Host.goHome()` and `goBack()` both start the `CATEGORY_HOME` intent with `FLAG_ACTIVITY_NEW_TASK`.
- [x] **Step 3:** The poll loop from the Design section. Per tick, with `pkg` the app in front: payment app → `engine.onLeft()`; Instagram with `Surfaces.isAnyGuarded(prefs, Surfaces.INSTAGRAM)`, YouTube with `isAnyGuarded(prefs, Surfaces.YOUTUBE)`, or `Surfaces.isCustomGuarded(prefs, pkg)` → `engine.onWholeApp(pkg)` on entry (and again when blocking starts while inside, so crossing the limit sends the user home); anything else → `engine.onLeft()`. Call `engine.ensureToday()` every tick so a day with no guarded app still archives.
- [x] **Step 4:** `onDestroy` and screen-off call `engine.onLeft()` then, on destroy, `engine.release()`. No window may outlive the service.
- [x] **Step 5:** `UsageGuard.ensure` call sites: `ReelAccessibilityService.onServiceConnected` (stops it), `ReelAccessibilityService.onUnbind` (starts it), `GuardStartReceiver` for `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`, and the bridge (Task 3). _(Deviation: `onUnbind` calls `UsageGuard.ensureFromBackground`, which shows a 1px overlay for 250 ms so Android 15 allows the background FGS start; a plain `ensure` there was refused with ForegroundServiceStartNotAllowedException when no Wilt window was visible.)_
- [x] **Step 6:** `withReelCounter.js`: add permissions `PACKAGE_USAGE_STATS` (with `tools:ignore="ProtectedPermissions"`), `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`; declare the service (`exported=false`, `foregroundServiceType="specialUse"`, `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Counts time in the apps the user chose and shows a timer over them"/>`) and `GuardStartReceiver`. Do not prompt for the notification permission; the service runs without it.
- [x] **Step 7:** Kotlin compile check, then `npx expo prebuild -p android` and confirm the merged manifest has the service, receiver and permissions.
- [x] **Step 8:** Emulator checks in Standard (accessibility off: `adb shell settings delete secure enabled_accessibility_services`; `adb shell appops set com.rogerantony.wilt GET_USAGE_STATS allow`; overlay granted). Each must pass:
  - Open YouTube in Guilt: pill within 2 s, `todaySeconds` rises; go home: no Wilt overlay windows.
  - Block mode: YouTube goes to the home screen with the toast within 2 s.
  - Add an app in the Apps sheet: same two behaviours.
  - Enable accessibility while YouTube is in front: the usage service stops (`dumpsys activity services com.rogerantony.wilt`), one pill only, seconds advance at 1 per second.
  - Disable accessibility: the usage service is back within a few seconds without opening Wilt.
  - `adb reboot` the emulator: after boot, guarding works without opening Wilt.
  - Screen off then on inside YouTube: timer pauses and resumes.

### Task 3: Bridge

**Files:**
- Modify: `modules/wiltnative/android/src/main/java/expo/modules/wiltnative/WiltnativeModule.kt`, `modules/wiltnative/index.ts`

**Interfaces:**
- Produces (JS):
  ```ts
  type WiltStatus = { /* existing fields */ usageAccess: boolean };  // false when missing (old native build)
  export function openUsageAccessSettings(): void;      // ACTION_USAGE_ACCESS_SETTINGS, package URI where the OEM honours it
  export function openAccessibilitySettings(): void;    // reuse the existing Settings path turnOnService falls back to
  ```
- [x] **Step 1:** `getStatus` adds `usageAccess` and calls `UsageGuard.ensure(context)` behind a cheap in-memory "already running" check, so opening Wilt after granting Usage access starts the service. `UsageGuard` lives in the app package, which the module cannot import: mirror the pattern the module already uses to reach app-package code (see how `turnOnService` and the receivers are reached), or put the three predicate functions in `modules/wiltnative` next to `Surfaces.kt` and start the service by class name.
- [x] **Step 2:** `defaultStatus()` and the JS fallback include `usageAccess: false`.
- [x] **Step 3:** `npx tsc --noEmit -p .` passes.

### Task 4: Mode logic in JS

**Files:**
- Create: `components/guardmode.ts`, `components/guardmode.test.ts`
- Modify: `App.tsx`

**Interfaces:**
- Produces:
  ```ts
  export type GuardMode = "precise" | "standard" | "none";
  export function guardMode(s: Pick<WiltStatus, "overlay" | "usageAccess" | "accessibilityEnabled" | "accessibilityRunning"> | null): GuardMode;
  /** Parts shown in the Apps sheet: every part in precise, none in standard. */
  export function showsParts(mode: GuardMode): boolean;
  ```
- [x] **Step 1: Failing tests** in `guardmode.test.ts`:
  - overlay + accessibilityEnabled + accessibilityRunning, usageAccess false → `"precise"` (old install, Review Focus 5)
  - overlay + usageAccess, accessibility off → `"standard"`
  - overlay + usageAccess + accessibilityRunning → `"precise"`
  - overlay + accessibilityEnabled true, accessibilityRunning false (enabled, heartbeat not written yet) → `"precise"`, with or without usageAccess. The native rule keys on enabled, and the usage service has already stopped, so JS must agree.
  - overlay false with anything → `"none"`
  - overlay only → `"none"` (Review Focus 2)
  - `null` → `"none"`
  - `showsParts("precise") === true`, `showsParts("standard") === false`
- [x] **Step 2:** Run `npx jest components/guardmode.test.ts`; expect failures. Implement; expect passes.
- [x] **Step 3:** `App.tsx`: `allReady` becomes `guardMode(status) !== "none"`, and `syncStatus`'s early-stop uses the same. Provide the mode to the Apps sheet, Onboarding and any count display.
- [x] **Step 4:** Reel and Short counts are not collected in Standard. Wherever a count is shown (home, History's count metric, widget text if any), hide the count when the mode is Standard and the value is 0, and keep time as the only metric. Past days that have counts still show them.

### Task 5: Onboarding

**Files:**
- Modify: `components/Onboarding.tsx`, `App.tsx`

- [x] **Step 1:** The permissions page ("Almost there.") keeps "Draw over apps" and replaces the Accessibility row with:
  - title "Usage access", body "So Wilt knows when a guarded app is open.", action "Open usage access", `on={status.usageAccess}`, `onPress` → `feel("tap"); openUsageAccessSettings()`.
  - Caption under the rows: "Wilt sees which app is open, never what is in it. Nothing leaves your phone."
  - A quiet line below: "Want it to guard only Reels and Shorts? Turn on Precise mode in Apps later."
- [x] **Step 2:** Onboarding completes when `guardMode(status) !== "none"`. The `AccessibilityDisclosure` component stays exported for Task 6 and is no longer shown here.
- [x] **Step 3:** Sweep the earlier pages for promises Standard cannot keep and reword them to speak about apps, for example "Instagram and YouTube still open. Only the reels are covered." becomes "Block keeps you out of the apps you picked." and "Reels and Shorts stay walled, all day." becomes "Your apps stay walled, all day." Keep the page count, layout and animations as they are.

### Task 6: Apps sheet and the Precise mode sheet

**Files:**
- Create: `components/PreciseSheet.tsx`
- Modify: `components/AppsSheet.tsx`, `App.tsx` (it owns every sheet)

- [x] **Step 1:** Apps sheet, first row above Instagram: a switch row "Precise mode", body in Standard "Guard only Reels, Shorts and the parts you pick.", in Precise "On. Google Pay may block payments until you turn this off and restart." The row's switch reflects `mode === "precise"`; pressing it opens `PreciseSheet` either way (it never toggles directly). Haptic: the row's `toggleOn` / `toggleOff` is replaced by `tap`, since nothing changes yet.
- [x] **Step 2:** In Standard, each of Instagram and YouTube shows only its "Entire app" switch, which is on when any part is guarded and sets all parts when flipped (existing `setSurface` per part; the midnight rule for switching off is unchanged). Part rows are hidden (`showsParts`), with one caption per sheet: "Picking parts needs Precise mode." In Precise the sheet is exactly as today.
- [x] **Step 3:** `PreciseSheet` (a `Sheet`), when off: Kicker "Precise mode"; h3 "Guard only the Reels."; body "Precise mode uses Android's Accessibility service to tell Reels and Shorts from the rest of the app, and to count them. One catch: Google Pay blocks payments while it is on, and stays blocked until you turn it off and restart your phone."; `PrimaryButton` "Turn on Precise mode" → shows `AccessibilityDisclosure`, whose agree calls the existing turn-on path; `GhostButton` "Keep it simple".
- [x] **Step 4:** `PreciseSheet` when on: Kicker "Precise mode"; h3 "Precise mode is on."; body "Wilt is guarding the parts you picked. To use Google Pay, turn this off and restart your phone. Wilt keeps guarding whole apps meanwhile."; `GlassButton` "Turn off in Settings" → `openAccessibilitySettings()`; `GhostButton` "Leave it on".
- [x] **Step 5:** If Precise is turned off and Usage access was never granted (old installs), the app lands on the setup page asking for Usage access; confirm this on the emulator.

### Task 7: Words, docs and version

**Files:**
- Modify: `plugin/withReelCounter.js` (accessibility summary and description strings), `components/Onboarding.tsx` (`AccessibilityDisclosure` text stays in step with it), `docs/privacy-policy.md`, `docs/play-listing.md`, `README.md`, `CLAUDE.md`, `app.json`

- [x] **Step 1:** Accessibility strings and the disclosure say the service is optional ("Precise mode") and what it reads; keep the two in step.
- [x] **Step 2:** Privacy policy and Play listing: Standard uses Usage access to see which app is in front and a foreground service to keep the timer running; Accessibility only in Precise mode. No em dashes.
- [x] **Step 3:** `CLAUDE.md`: add the two modes, `GuardEngine`, `UsageGuardService`, the mode rule and `guardmode.ts` under "Where things live"; correct the lines that say the accessibility service is the only watcher.
- [x] **Step 4:** `app.json`: version `1.11.0`, versionCode `26`.

### Task 8: Full verification

- [x] `npx jest` and `npx tsc --noEmit -p .` pass.
- [x] Kotlin compile check passes.
- [x] Fresh install on the emulator: onboarding completes with overlay + Usage access only, Standard checks from Task 2 Step 8 pass again through the real UI.
- [x] Turn Precise on through the Apps sheet: per-part rows return, Task 1 Step 5 checks pass; turn it off in Settings: Standard resumes.
- [x] Sheet performance: `dumpsys gfxinfo` over three open/close rounds of the Apps sheet is no worse than `main`.
- [x] Report what passed, what failed with output, and anything not tested.

## Only the user can do

- Play Console: declare the `specialUse` foreground service (description plus a short video) and update the Accessibility declaration to say it is optional.
- On the A54 after a release build is installed with the service off and the phone restarted: confirm Google Pay reaches the UPI PIN screen in Standard mode.
