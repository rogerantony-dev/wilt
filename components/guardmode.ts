import type { WiltStatus } from "../modules/wiltnative";

/**
 * How Wilt is guarding right now. Derived from the permissions, never stored:
 *  - "precise": the accessibility service is on. It tells Reels and Shorts from
 *    the rest of Instagram and YouTube, and counts them.
 *  - "standard": no accessibility service, but Usage access and the overlay are
 *    granted. Wilt sees which app is open and guards whole apps.
 *  - "none": not set up yet (or a permission was taken away).
 * Mirrors UsageGuard on the native side, which starts and stops Standard
 * mode's watcher by the same rule. Both modes need the overlay for the pill.
 */
export type GuardMode = "precise" | "standard" | "none";

type ModeInputs = Pick<WiltStatus, "overlay" | "usageAccess" | "accessibilityEnabled" | "accessibilityRunning">;

export function guardMode(s: ModeInputs | null): GuardMode {
  if (!s || !s.overlay) return "none";
  // Enabled is enough: the native watcher stops the moment the service is on,
  // even before the service's heartbeat lands.
  if (s.accessibilityEnabled || s.accessibilityRunning) return "precise";
  if (s.usageAccess) return "standard";
  return "none";
}

/** Parts shown in the Apps sheet: every part in precise, none in standard. */
export function showsParts(mode: GuardMode): boolean {
  return mode === "precise";
}
