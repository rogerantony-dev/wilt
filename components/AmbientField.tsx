import { createContext, memo, useContext, useRef } from "react";
import { Image, StyleSheet, View } from "react-native";
import Animated, { Easing, useAnimatedStyle, useSharedValue, withTiming } from "react-native-reanimated";

const GLOW = require("../assets/glow.png");

/**
 * A soft colour field that rises from the bottom of the screen in the rung
 * colour. `level` (0..1) is how far the day has burned: the field is a faint
 * glow at the foot of the screen when nothing has been scrolled and climbs to
 * fill most of it as the limit approaches, so the mood is readable before
 * any number is. It sits behind everything and ignores touches. Colour and
 * height ease to each new reading.
 *
 * Drawn as the pre-rendered glow image the system tints (as SheetGlow is),
 * and grown with a native scale. It was a full-screen SVG gradient whose
 * ellipse animated, which react-native-svg on Android redraws in software
 * into a screen-sized bitmap on every frame of the change.
 */
export const AmbientField = memo(function AmbientField({ color, level }: { color: string; level: number }) {
  const k = Math.max(0, Math.min(1, level));
  // Visible from the first minute: opacity 0.42 -> 0.72 and reach 0.50 -> 0.88
  // of the screen as the day burns.
  const alpha = useSharedValue(0.42 + 0.3 * k);
  const reach = useSharedValue(0.5 + 0.38 * k);
  // Ease only when the level moves, not on every render.
  const shown = useRef(k);
  if (shown.current !== k) {
    shown.current = k;
    const ease = { duration: 900, easing: Easing.out(Easing.cubic) };
    alpha.value = withTiming(0.42 + 0.3 * k, ease);
    reach.value = withTiming(0.5 + 0.38 * k, ease);
  }

  // The box is the old ellipse at full reach: centre x 50%, y 104%, radii
  // 110% x 100%. Scaling it about its centre sets the vertical radius.
  const field = useAnimatedStyle(() => ({
    opacity: alpha.value,
    transform: [{ scaleY: reach.value }],
  }));

  return (
    <View pointerEvents="none" style={StyleSheet.absoluteFill}>
      <View style={{ position: "absolute", left: "-60%", width: "220%", top: "4%", height: "200%" }}>
        <Animated.View style={[StyleSheet.absoluteFill, field]}>
          <Image source={GLOW} tintColor={color} resizeMode="stretch" style={{ width: "100%", height: "100%" }} />
        </Animated.View>
      </View>
    </View>
  );
});

/**
 * The day's accent: green, amber or red by how the budget stands, green in
 * Block. Set once on the home screen (above PanelUIProvider, so it reaches
 * the portal every sheet renders into) and read by every glowing surface.
 */
export const DayAccent = createContext("#38C786");

/**
 * The glass sheets' backdrop: the same low field as the home screen's, in the
 * day's accent, but drawn as one pre-rendered image the system tints. An SVG
 * gradient here made every sheet stutter as it slid open or shut; a tinted
 * bitmap costs next to nothing to draw. The box below is AmbientField's
 * ellipse at level 0.25: centre x 50%, y 104%, radii 110% x 59.5%.
 */
export function SheetGlow() {
  return (
    <View pointerEvents="none" style={StyleSheet.absoluteFill}>
      <Image
        source={GLOW}
        tintColor={useContext(DayAccent)}
        resizeMode="stretch"
        style={{ position: "absolute", left: "-60%", width: "220%", top: "44.5%", height: "119%", opacity: 0.495 }}
      />
    </View>
  );
}
