const {
  withAndroidManifest,
  withDangerousMod,
  withStringsXml,
  AndroidConfig,
} = require("@expo/config-plugins");
const fs = require("fs");
const path = require("path");

const ACCESSIBILITY_CONFIG_RES = "@xml/wilt_accessibility_config";

/**
 * Shown under the service name in Settings > Accessibility.
 *
 * Keep these truthful and specific. They are the user-facing justification for
 * a service that can read window content, and Play reviewers read them when
 * assessing an Accessibility API declaration. Avoid apostrophes: strings.xml
 * treats them as escape characters.
 */
const ACCESSIBILITY_SUMMARY =
  "Precise mode, optional: times or blocks only Reels and Shorts, not the whole app.";

const ACCESSIBILITY_DESCRIPTION =
  "This is Precise mode, and it is optional: without it Wilt still works, " +
  "guarding whole apps. When you turn it on, Wilt uses this service to tell " +
  "when Instagram Reels or YouTube Shorts is on screen, so it can count the " +
  "time you spend there and, once you reach the daily limit you set, close " +
  "the feed. It reads screen content only inside Instagram and YouTube. It " +
  "also sees which app is open, so it can time any app you choose to block. " +
  "Only daily totals are kept, on your phone; no data is sent anywhere or " +
  "shared. Some payment apps, Google Pay among them, refuse payments while " +
  "this service is on.";

/**
 * Wires up the native Reel-counter:
 *  1. Declares SYSTEM_ALERT_WINDOW + the AccessibilityService (Precise mode)
 *     in the manifest, plus Usage access and the foreground UsageGuardService
 *     (Standard mode), the home-screen widget receiver, the restore-check
 *     receiver, and the receivers that restore the service and start Standard
 *     mode after a reboot or update.
 *  2. Copies the Kotlin sources, the accessibility config XML, and the widget
 *     resources (layout/drawable/xml) into the generated Android project during
 *     prebuild.
 *
 * Kept as a config plugin (rather than a committed android/ tree) so the project
 * stays prebuild- and EAS-friendly.
 */
function withReelCounter(config) {
  config = withReelCounterManifest(config);
  config = withReelCounterStrings(config);
  config = withReelCounterNativeFiles(config);
  return config;
}

/** The summary/description the accessibility config XML points at. */
function withReelCounterStrings(config) {
  return withStringsXml(config, (config) => {
    config.modResults = AndroidConfig.Strings.setStringItem(
      [
        {
          $: { name: "wilt_accessibility_summary" },
          _: ACCESSIBILITY_SUMMARY,
        },
        {
          $: { name: "wilt_accessibility_description" },
          _: ACCESSIBILITY_DESCRIPTION,
        },
      ],
      config.modResults
    );
    return config;
  });
}

function withReelCounterManifest(config) {
  return withAndroidManifest(config, (config) => {
    const manifest = config.modResults;

    // Permission: draw the pill over other apps.
    const permissions = manifest.manifest["uses-permission"] || [];
    const hasOverlayPermission = permissions.some(
      (p) => p.$["android:name"] === "android.permission.SYSTEM_ALERT_WINDOW"
    );
    if (!hasOverlayPermission) {
      permissions.push({
        $: { "android:name": "android.permission.SYSTEM_ALERT_WINDOW" },
      });
    }
    // WRITE_SECURE_SETTINGS: never granted by the system to a normal install,
    // only over adb (`pm grant`). When present, the app turns its own
    // accessibility service on (onboarding, and after a reboot or update)
    // instead of sending the user to Settings. Harmless without the grant.
    // RECEIVE_BOOT_COMPLETED: put the service back after a reboot.
    // Standard mode (no Accessibility): FOREGROUND_SERVICE and its
    // SPECIAL_USE type keep UsageGuardService polling; POST_NOTIFICATIONS lets
    // its silent "Wilt is on" notification show (it is never asked for; the
    // service runs without it).
    for (const name of [
      "android.permission.WRITE_SECURE_SETTINGS",
      "android.permission.RECEIVE_BOOT_COMPLETED",
      "android.permission.FOREGROUND_SERVICE",
      "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
      "android.permission.POST_NOTIFICATIONS",
    ]) {
      if (!permissions.some((p) => p.$["android:name"] === name)) {
        permissions.push({ $: { "android:name": name } });
      }
    }
    // PACKAGE_USAGE_STATS: Usage access, which Standard mode reads to see which
    // app is in front. The user grants it in Settings (Special app access).
    // A protected permission, hence tools:ignore.
    AndroidConfig.Manifest.ensureToolsAvailable(manifest);
    if (!permissions.some((p) => p.$["android:name"] === "android.permission.PACKAGE_USAGE_STATS")) {
      permissions.push({
        $: {
          "android:name": "android.permission.PACKAGE_USAGE_STATS",
          "tools:ignore": "ProtectedPermissions",
        },
      });
    }
    manifest.manifest["uses-permission"] = permissions;

    // The app is locked to portrait, from which Android infers a required
    // android.hardware.screen.portrait feature. Play flags that as limiting
    // availability (landscape-only devices, Android XR), so declare it optional.
    const features = manifest.manifest["uses-feature"] || [];
    if (!features.some((f) => f.$["android:name"] === "android.hardware.screen.portrait")) {
      features.push({
        $: { "android:name": "android.hardware.screen.portrait", "android:required": "false" },
      });
    }
    manifest.manifest["uses-feature"] = features;

    // Package visibility (Android 11+): the Apps sheet lists launcher apps so
    // any of them can be added and guarded. Declaring the launcher intent is
    // the narrow alternative to QUERY_ALL_PACKAGES.
    const queries = manifest.manifest.queries || [];
    const hasLauncherQuery = queries.some((q) =>
      (q.intent || []).some((i) =>
        (i.category || []).some((c) => c.$["android:name"] === "android.intent.category.LAUNCHER")
      )
    );
    if (!hasLauncherQuery) {
      queries.push({
        intent: [
          {
            action: [{ $: { "android:name": "android.intent.action.MAIN" } }],
            category: [{ $: { "android:name": "android.intent.category.LAUNCHER" } }],
          },
        ],
      });
    }
    // The service drops its overlays over payment apps and never lets one be
    // blocked as an added app. Every UPI app (and most bank apps) takes upi://
    // links, so that is how they are found.
    const hasUpiQuery = queries.some((q) =>
      (q.intent || []).some((i) => (i.data || []).some((d) => d.$["android:scheme"] === "upi"))
    );
    if (!hasUpiQuery) {
      queries.push({
        intent: [
          {
            action: [{ $: { "android:name": "android.intent.action.VIEW" } }],
            data: [{ $: { "android:scheme": "upi" } }],
          },
        ],
      });
    }
    manifest.manifest.queries = queries;

    // The AccessibilityService declaration.
    const application = AndroidConfig.Manifest.getMainApplicationOrThrow(manifest);
    application.service = application.service || [];
    const alreadyDeclared = application.service.some(
      (s) => s.$["android:name"] === ".ReelAccessibilityService"
    );
    if (!alreadyDeclared) {
      application.service.push({
        $: {
          "android:name": ".ReelAccessibilityService",
          "android:exported": "false",
          "android:label": "Wilt Reel Counter",
          "android:permission": "android.permission.BIND_ACCESSIBILITY_SERVICE",
        },
        "intent-filter": [
          {
            action: [
              {
                $: {
                  "android:name":
                    "android.accessibilityservice.AccessibilityService",
                },
              },
            ],
          },
        ],
        "meta-data": [
          {
            $: {
              "android:name": "android.accessibilityservice",
              "android:resource": ACCESSIBILITY_CONFIG_RES,
            },
          },
        ],
      });
    }

    // Standard mode's watcher: a long-lived foreground service that polls
    // usage events for the app in front. Play asks for the special-use reason.
    const guardDeclared = application.service.some(
      (s) => s.$["android:name"] === ".UsageGuardService"
    );
    if (!guardDeclared) {
      application.service.push({
        $: {
          "android:name": ".UsageGuardService",
          "android:exported": "false",
          "android:foregroundServiceType": "specialUse",
        },
        property: [
          {
            $: {
              "android:name": "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE",
              "android:value":
                "Counts time in the apps the user chose and shows a timer over them",
            },
          },
        ],
      });
    }

    // The home-screen widget receiver (reads the same counts the service writes).
    application.receiver = application.receiver || [];
    const widgetDeclared = application.receiver.some(
      (r) => r.$["android:name"] === ".WiltWidgetProvider"
    );
    if (!widgetDeclared) {
      application.receiver.push({
        $: {
          "android:name": ".WiltWidgetProvider",
          // Exported so every launcher's widget host (incl. Samsung One UI)
          // reliably lists + binds the widget.
          "android:exported": "true",
          "android:label": "Wilt",
        },
        "intent-filter": [
          {
            action: [
              {
                $: {
                  "android:name": "android.appwidget.action.APPWIDGET_UPDATE",
                },
              },
            ],
          },
        ],
        "meta-data": [
          {
            $: {
              "android:name": "android.appwidget.provider",
              "android:resource": "@xml/wilt_widget_info",
            },
          },
        ],
      });
    }

    // Alarm target that checks a restore took and retries it (only acts when
    // WRITE_SECURE_SETTINGS has been granted over adb).
    const verifyDeclared = application.receiver.some(
      (r) => r.$["android:name"] === ".ServiceVerifyReceiver"
    );
    if (!verifyDeclared) {
      application.receiver.push({
        $: {
          "android:name": ".ServiceVerifyReceiver",
          "android:exported": "false",
        },
      });
    }

    // Puts the service back after a reboot or an app update (again only with
    // WRITE_SECURE_SETTINGS). Both broadcasts are system-only.
    const restoreDeclared = application.receiver.some(
      (r) => r.$["android:name"] === ".ServiceRestoreReceiver"
    );
    if (!restoreDeclared) {
      application.receiver.push({
        $: {
          "android:name": ".ServiceRestoreReceiver",
          "android:exported": "true",
        },
        "intent-filter": [
          {
            action: [
              { $: { "android:name": "android.intent.action.BOOT_COMPLETED" } },
              { $: { "android:name": "android.intent.action.MY_PACKAGE_REPLACED" } },
            ],
          },
        ],
      });
    }

    // Starts Standard mode's watcher after a reboot or an app update, so
    // guarding resumes without opening Wilt. Both broadcasts are system-only.
    const guardStartDeclared = application.receiver.some(
      (r) => r.$["android:name"] === ".GuardStartReceiver"
    );
    if (!guardStartDeclared) {
      application.receiver.push({
        $: {
          "android:name": ".GuardStartReceiver",
          "android:exported": "true",
        },
        "intent-filter": [
          {
            action: [
              { $: { "android:name": "android.intent.action.BOOT_COMPLETED" } },
              { $: { "android:name": "android.intent.action.MY_PACKAGE_REPLACED" } },
            ],
          },
        ],
      });
    }

    return config;
  });
}

function withReelCounterNativeFiles(config) {
  return withDangerousMod(config, [
    "android",
    async (config) => {
      const androidPackage = config.android?.package;
      if (!androidPackage) {
        throw new Error(
          "withReelCounter: expo.android.package must be set in app.json"
        );
      }

      const projectRoot = config.modRequest.projectRoot;
      const platformRoot = config.modRequest.platformProjectRoot; // .../android
      const sourceDir = path.join(projectRoot, "plugin", "native");
      const resRoot = path.join(platformRoot, "app", "src", "main", "res");

      // Every Kotlin source -> app/src/main/java/<package path>/, with its
      // package line rewritten to the app's package so R + cross-class refs resolve.
      const javaDir = path.join(
        platformRoot,
        "app",
        "src",
        "main",
        "java",
        ...androidPackage.split(".")
      );
      fs.mkdirSync(javaDir, { recursive: true });

      for (const file of fs.readdirSync(sourceDir)) {
        if (!file.endsWith(".kt")) continue;
        const kotlin = fs
          .readFileSync(path.join(sourceDir, file), "utf8")
          .replace(/^package .*$/m, `package ${androidPackage}`);
        fs.writeFileSync(path.join(javaDir, file), kotlin);
      }

      // Accessibility config -> app/src/main/res/xml/
      const xmlDir = path.join(resRoot, "xml");
      fs.mkdirSync(xmlDir, { recursive: true });
      fs.copyFileSync(
        path.join(sourceDir, "wilt_accessibility_config.xml"),
        path.join(xmlDir, "wilt_accessibility_config.xml")
      );

      // Widget resources (layout/drawable/xml) -> app/src/main/res/<type>/
      const resSource = path.join(sourceDir, "res");
      if (fs.existsSync(resSource)) {
        for (const resType of fs.readdirSync(resSource)) {
          const fromDir = path.join(resSource, resType);
          if (!fs.statSync(fromDir).isDirectory()) continue;
          const toDir = path.join(resRoot, resType);
          fs.mkdirSync(toDir, { recursive: true });
          for (const file of fs.readdirSync(fromDir)) {
            fs.copyFileSync(path.join(fromDir, file), path.join(toDir, file));
          }
        }
      }

      return config;
    },
  ]);
}

module.exports = withReelCounter;
