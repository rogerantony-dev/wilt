import { useState } from "react";
import { View } from "react-native";

import { Kicker } from "./console";
import { GhostButton, GlassButton, PrimaryButton } from "./kit";
import { AccessibilityDisclosure } from "./Onboarding";
import { Sheet } from "./Sheet";
import { Typography } from "./ui/typography";

/**
 * Precise mode, from the Apps sheet's first row. Off: what it does and its
 * one catch (Google Pay), then Play's accessibility disclosure before the
 * service goes on. On: how to turn it off, which only Settings can do.
 *
 * The disclosure is its own sheet, shown in this one's place, so the two are
 * never up together.
 */
export function PreciseSheet({
  visible,
  on,
  canTurnOn,
  onTurnOn,
  onOpenSettings,
  onClose,
}: {
  visible: boolean;
  /** Precise mode is on (the accessibility service is enabled). */
  on: boolean;
  /** The app can switch its own service on (WRITE_SECURE_SETTINGS over adb). */
  canTurnOn: boolean;
  /** The existing turn-on path: on directly when it can, else Settings. */
  onTurnOn: () => void;
  /** Settings > Accessibility, where Precise mode is turned off. */
  onOpenSettings: () => void;
  onClose: () => void;
}) {
  const [disclosing, setDisclosing] = useState(false);

  const close = () => {
    setDisclosing(false);
    onClose();
  };

  return (
    <>
      <Sheet visible={visible && !disclosing} onDismiss={close}>
        <View className="gap-5">
          <View className="gap-2">
            <Kicker>Precise mode</Kicker>
            {on ? (
              <>
                <Typography type="h3" style={{ letterSpacing: -0.5 }}>
                  Precise mode is on.
                </Typography>
                <Typography type="body-sm" muted className="leading-6">
                  Wilt is guarding the parts you picked. To use Google Pay, turn this off and restart
                  your phone. Wilt keeps guarding whole apps meanwhile.
                </Typography>
              </>
            ) : (
              <>
                <Typography type="h3" style={{ letterSpacing: -0.5 }}>
                  Guard only the Reels.
                </Typography>
                <Typography type="body-sm" muted className="leading-6">
                  Precise mode uses Android's Accessibility service to tell Reels and Shorts from the
                  rest of the app, and to count them. One catch: Google Pay blocks payments while it is
                  on, and stays blocked until you turn it off and restart your phone.
                </Typography>
              </>
            )}
          </View>
          <View className="gap-2.5">
            {on ? (
              <>
                <GlassButton
                  onPress={() => {
                    close();
                    onOpenSettings();
                  }}
                >
                  Turn off in Settings
                </GlassButton>
                <GhostButton onPress={close}>Leave it on</GhostButton>
              </>
            ) : (
              <>
                <PrimaryButton onPress={() => setDisclosing(true)}>Turn on Precise mode</PrimaryButton>
                <GhostButton onPress={close}>Keep it simple</GhostButton>
              </>
            )}
          </View>
        </View>
      </Sheet>

      <AccessibilityDisclosure
        visible={visible && disclosing}
        canTurnOn={canTurnOn}
        onAgree={() => {
          close();
          onTurnOn();
        }}
        onDecline={close}
      />
    </>
  );
}
