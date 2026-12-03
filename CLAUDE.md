@AGENTS.md

# Wilt

Android app (Expo + React Native) that counts and blocks Instagram Reels, YouTube Shorts and the other surfaces picked in the Apps sheet. Two native watchers, one at a time (see "Modes" below). The React Native app is the dashboard and settings.

## Modes

The mode is derived from permissions, never stored: **Precise** when Wilt's accessibility service is enabled; otherwise **Standard** when Usage access and the overlay are granted; otherwise not set up. Native (`UsageGuard.kt` in `modules/wiltnative`) and JS (`components/guardmode.ts`) keep the same rule.

- **Standard** (default): `UsageGuardService`, a `specialUse` foreground service, polls `UsageEvents` once a second for the app in front and guards whole apps only. Instagram/YouTube are guarded whole when any of their parts is (`Surfaces.isAnyGuarded`). Block goes home with an activity intent (allowed because the overlay permission is granted) plus the toast. No Reel/Short counts. It never touches an AccessibilityService API, so Google Pay keeps working.
- **Precise** (opt-in from the Apps sheet's first row, `PreciseSheet`): `ReelAccessibilityService`, per part, exactly as before. Google Pay blocks payments while it is on and until the phone restarts with it off.
- The two never run together. The accessibility service connecting stops `UsageGuardService`; unbinding hands back with `UsageGuard.ensureFromBackground` (Android 15 only lets a background app start a foreground service while one of its overlay windows is visible, so it shows a 1px one for a moment). `GuardStartReceiver` starts Standard after a reboot or an update, and `getStatus` in the bridge starts it when Wilt opens. `PaymentPause.restore` (adb-only) no longer turns the service back on when Standard can run.

## Where things live

- `App.tsx`: the home screen (dashboard), and it owns every sheet.
- `components/`: screens and pieces (`Onboarding`, `HistoryScreen`, `ClosetSheet`, `AppsSheet`, `MilestoneModal`). Pure logic sits next to them with Jest tests (`progress.ts`, `timeleft.ts`, `limitramp.ts`, `nudges.ts`, ...).
- `components/ui/`: vendored PanelUI primitives (Button, Tabs, Switch, Slider, BottomSheet, Text, Typography...). Add more with `npx panelui-cli@latest add <name> --yes`. Never run `init` again, because it rewrites `global.css`.
- `components/kit.tsx`: Wilt's button levels and surfaces. `components/console.tsx`: colour constants `C`, `Brand`, `Kicker`, `Segmented`. `components/icons.tsx`: the only icon set.
- `lib/haptics.ts`: the haptic vocabulary.
- The dressed cat: `components/closet.ts` is the catalogue and prices (mirrored by value in `modules/wiltnative/.../Closet.kt`); `components/catshapes.ts` is the pure figure geometry, drawn by `components/CatFigure.tsx`. `catshapes.ts` is the RN port of `design-previews/cat-figure.js`, which is canonical and renders the PNG layers the service draws (`bash scripts/render-cat-layers.sh`, into `plugin/native/res/drawable-nodpi` so Android never rescales them, read by `plugin/native/CatFigureLayers.kt`). **Change `catshapes.ts` and `cat-figure.js` together**, then re-render the layers. The fur colour (`FURS` in `catdecay.ts` and `rot-cat.js`, the closet's `fur` slot) recolours only the base, paws and head layers, so clothes never draw fur: a sleeved body item gets its paws back from the separate paws layer (`SLEEVED`). Coins live in `components/progress.ts` (`GoldCoin.tsx`, `CoinExplainer.tsx` for the UI); they depend on minutes used only, never on the limit.
- `modules/wiltnative/`: the JS to native bridge (`index.ts`, `WiltnativeModule.kt`), `Surfaces.kt`, which holds the per-surface guard toggles shared with both watchers, and `UsageGuard.kt`, the mode rule and the start/stop of Standard mode's service (by class name, since the module can't import app classes).
- `plugin/native/`: `GuardEngine.kt` is everything both modes share and needs only a Context (day rollover and archive, counts and seconds, the timer, the pill, the nudge and limit sheets with their `sheet*` helpers, `feel`, the widget push, `bounceHome`); each watcher drives it and implements its `Host` (home, back). `ReelAccessibilityService.kt` is Precise mode (node-tree detection, the Instagram cover and tray, back-bounces), `UsageGuardService.kt` is Standard mode, `GuardStartReceiver.kt` starts Standard after boot or update, plus payment-app detection (`PaymentPause.kt`), widget and resources.
- `components/guardmode.ts`: the mode rule in JS (`guardMode`, `showsParts`). Onboarding asks for the overlay and Usage access; `PreciseSheet.tsx` explains Precise mode and shows `AccessibilityDisclosure` (exported from `Onboarding.tsx`) before turning it on. **`android/` is generated and gitignored.** Edit `plugin/native/`. `plugin/withReelCounter.js` copies these files in at prebuild.
- State: one SharedPreferences file, `wilt_reels`. The service writes it, the bridge reads it, and JS never stores its own copy.

## Design system ("Quiet")

Dark first, minimal, a lot of empty space. There is one meaningful colour per screen and everything else is bone on ink.

**Colour** (tokens in `global.css`, mirrored as `C` in `console.tsx`):
- ink `#0D0D0C` background, bone `#F2F1EC` text, ash `#9A9A92` muted text, dim `#62625B` captions and quiet actions.
- green `#38C786` (`success`, `C.toxic`): healthy budget, Block mode, "on", the choice the app wants.
- waste `#E0913C`: time burned. over `#D2542F`: past the limit.
- The day's accent is `timeLeftState()` (green, then amber, then red) or green in Block. `App.tsx` provides it once as the `DayAccent` context (above `PanelUIProvider`, so it reaches the sheet portal). Home's `AmbientField` uses it, and every sheet, `Sheet` and `TallSheet` alike, draws `SheetGlow` (a tinted image, not SVG) from it. That glow behind `GLASS` surfaces is the glass look, so a new sheet gets it by using one of those two components. Never hard-code green where the accent belongs.

**Surfaces:** `GLASS` (bone at 6% with a 10% hairline) is the secondary surface everywhere: tiles, tray buttons, grouped rows, tab tracks. Sheets use `SHEET_BG #161615` with a `HAIRLINE` top edge over `SCRIM` (black at 62%). Solid panel is only for tracks (slider, the Guilt/Block island).

**Shape:** buttons, cards and grouped lists are 16 (`rounded-2xl`). Tab tracks are 16 with 12 cells. Sheets are 28 on the top corners. Pills are fully round.

**Type:** PanelUI `Typography` and `Text`. Sheet title `h4`, sheet headline `h3` with `letterSpacing -0.5`, body `body-sm muted leading-6`. `Kicker` is the label voice: uppercase, 12, semibold, tracking 1.1, dim or coloured. Numbers use `fontVariant: ["tabular-nums"]`. An inline `fontSize` above about 20 needs an explicit `lineHeight` or the glyphs clip.

**Icons:** Hugeicons only, through `components/icons.tsx` (stroke 1.8, default 18). Add new glyphs there. Don't import icon libraries in screens.

**Buttons** (`kit.tsx`), all 56 high with radius 16:
- `PrimaryButton`: bone on ink. At most one per screen (Continue, a commit).
- `AccentButton`: green with ink text. The choice the app wants (Keep blocking, Nice, Lower to X).
- `GlassButton`: the secondary action.
- `GhostButton`: dim text with no surface. The quiet way out (I'll give in, Leave it off for now).

**Sheets:** `Sheet` (short) and `TallSheet` (full height, scrolling body), both on PanelUI's BottomSheet. Don't hand-roll sheets or modals. Content order is Kicker, then `h3` headline, then body, then actions (`gap-5`, actions `gap-2.5`). The icon or cat goes above the Kicker.

**Rows with a switch:** the whole row is the tap target (`Pressable` with `accessibilityRole="switch"`), not only the switch.

**Apps sheet:** the first row is Precise mode; it shows the mode and opens `PreciseSheet`, never toggles. In Standard, Instagram and YouTube are plain app switches like an added app, with no "Entire app" row (on when any part is guarded; flipping one sets every part), and one "Picking parts needs Precise mode." caption. In Precise, each app leads with an "Entire app" switch. There is no separate setting behind it: it is on exactly when every part below it is (`Surfaces.isAppGuarded`), and flipping it sets all the parts. A wholly guarded app counts all of its time in Guilt, and Block sends you to the home screen with a system toast rather than an overlay. "Other apps" holds any app the user adds (`Surfaces.addCustomApp`, key `app:<package>`): always guarded whole, same midnight rule for switching off, and "Remove" only appears once it is fully off. Added apps are handled from window-switch events alone (plus the pill ticker), never the content-event stream, and payment apps are checked first so they can never be blocked. Listing launcher apps needs the `<queries>` launcher intent the plugin adds to the manifest.

**Choices:** segmented `Tabs` via `Segmented` (console.tsx) or the home `ModeSwitch`. Sliders use `LimitSlider`.

**Native overlays match the app.** The nudge and limit sheets drawn over guarded apps are built from the `sheet*` helpers in `GuardEngine.kt`. They copy the tokens above by value, so change the two together. Overlay windows must never stay attached outside a guarded app, in either mode, because payment apps refuse to work while one exists. Payment apps are never counted or blocked in either mode. Precise mode's service stays on in payment apps: Paytm only objects to accessibility services the Play Store did not install, so test local builds with `pm install -i com.android.vending`; Google Pay objects to any, which is why Standard is the default. The in-app pill, cover and tray follow the same palette.

**Layout:** the home screen never scrolls. The hero takes the free height and the controls anchor to the bottom. Side padding is `px-6`.

## Haptics

Use `lib/haptics.ts` only. Never call `expo-haptics` or `Vibration` directly. On Android the feels map to the system's `performHapticFeedback` constants. The native overlays mirror them with `feel(view, kind)`.

| Feel | Use |
|---|---|
| `tick` | moving between choices: tabs, slider steps, pages |
| `tap` | any button press (the `Button` default) |
| `toggleOn` / `toggleOff` | a switch or switch row |
| `settle` | something coming to rest (a sheet catching after a drag) |
| `confirm` | a commitment: Block on, limit lowered, Wilt back on, milestones, Accent buttons |
| `reject` | giving in or being refused: I'll give in, Keep scrolling, a blocked bounce |

A control owns its haptic (`Button haptic=...`, `Switch haptics`), so don't add a second one in the handler. Near-simultaneous feels collapse, and only a stronger one gets through.

## Copy

Short, direct, a little cheeky, and the cat is the mascot. **No em dashes in anything a user reads.** Use periods, commas or semicolons. (Code comments and "—" as a no-data placeholder are fine.)

## Practices

- Don't add `useEffect` in new code. Derive state, handle it in the event, or use `useMountEffect` for mount-only work.
- Sheet performance: nothing expensive to draw inside a sheet. A full-size SVG gradient behind the sheets made every open and close stutter (51% janky frames on the emulator), so `SheetGlow` is a pre-rendered white radial PNG (`assets/glow.png`) tinted with the accent (1.8% janky). Measure sheet changes with `dumpsys gfxinfo` over a few open/close cycles before and after.
- Keep business rules in pure `components/*.ts` with Jest tests, and run `npx jest` and `npx tsc --noEmit -p .` before calling anything done.
- New per-surface or state rules go through prefs and the bridge (`WiltnativeModule.kt` plus `modules/wiltnative/index.ts`), with a safe default for old installs.
- Compile-check Kotlin: copy `plugin/native/*.kt` into `android/app/src/main/java/com/rogerantony/wilt/`, then run `./gradlew :app:compileDebugKotlin` from `android/` with `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`. A new `.kt` file or manifest entry needs `npx expo prebuild -p android` first.
- Standard mode on the emulator: `adb -s emulator-5554 shell appops set com.rogerantony.wilt GET_USAGE_STATS allow`, accessibility off (`settings delete secure enabled_accessibility_services`), then open Wilt once or reboot. `dumpsys activity services com.rogerantony.wilt` shows `UsageGuardService`. The emulator is arm64: `-PreactNativeArchitectures=arm64-v8a`.
- Test on the emulator (`emulator-5554`) with the debug dev client. Metro goes on port 8082 if 8081 is taken (`npx expo start --dev-client --port 8082`, `adb reverse tcp:8082 tcp:8082`). Don't drive the user's phone.
- Installing on the user's phone: `./gradlew assembleRelease` signs with the upload key (`~/.wilt/upload.keystore`), which matches the installed app, then `adb install -r` keeps their data. A reinstall can drop the accessibility service from the enabled list, so check it and re-add it (clear the setting, then put it back) if it's gone.
