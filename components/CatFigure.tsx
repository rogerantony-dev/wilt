import { memo, type ReactNode } from "react";
import { StyleSheet, View } from "react-native";
import Animated, { useAnimatedStyle, type SharedValue } from "react-native-reanimated";
import Svg, {
  Circle,
  type CircleProps,
  Defs,
  Ellipse,
  type EllipseProps,
  G,
  Path,
  type PathProps,
  Pattern,
  Rect,
  type RectProps,
} from "react-native-svg";

import { CatHead } from "./CatHead";
import { EYE_Y } from "./catdecay";
import {
  baseShapes,
  bodyPattern,
  FIGURE_BODY_TF,
  FIGURE_BOX,
  FIGURE_HEAD_TF,
  itemShapes,
  pawsShapes,
  PILL_BOX,
  TOP_PIVOT,
  topTilt,
  type Shape,
} from "./catshapes";
import type { Outfit } from "./closet";

/**
 * The eyes' idle motion: `dart` 0..1 looks left to right, `blink` 0..1 shuts
 * them. The eyes move as a layer of their own, by a native transform, so the
 * cat under and over them is drawn once rather than on every frame.
 */
export type EyeMotion = { dart: SharedValue<number>; blink: SharedValue<number> };

/** FIGURE_HEAD_TF's scale and y offset, for placing the eyes' layer. */
const [HEAD_SCALE, , , , , HEAD_TY] = (FIGURE_HEAD_TF.match(/-?[\d.]+/g) ?? []).map(Number);

/**
 * The dressed cat: base, bottom, body, paws, head, top, stacked in one SVG in the
 * figure box, in the outfit's fur colour (or, with `headOnly`, the head and top in the pill box). The head
 * keeps its own 0..256 coordinates, so `eyes` and `children` (drawn over the
 * head, under the top item) work in head coordinates as they do with CatHead;
 * in the figure box the chibi transforms from catshapes.ts place the parts.
 * `clipId` must be unique per mounted instance; the SVG ids derive from it.
 * `viewBox` overrides the box, to crop the drawing (the closet's slot tiles),
 * and `head` drops the parts of the head such a crop cuts away.
 * `eyeMotion` makes the eyes dart and blink; it splits the drawing into three
 * stacked SVGs (under the eyes, the eyes, over them) so only the middle one
 * moves. react-native-svg on Android redraws a whole SVG into a bitmap when
 * any prop inside it animates, which is what this avoids.
 */
export const CatFigure = memo(function CatFigure({
  t,
  outfit,
  eyes,
  eyeMotion,
  head = "all",
  clipId,
  width,
  height,
  headOnly = false,
  viewBox,
  children,
}: {
  t: number;
  outfit: Outfit;
  eyes?: (children: ReactNode) => ReactNode;
  eyeMotion?: EyeMotion;
  /** How much of the head to draw; a crop that hides it can skip it. Ignored with `eyeMotion`. */
  head?: "all" | "under" | "none";
  clipId: string;
  width: number;
  height: number;
  headOnly?: boolean;
  viewBox?: string;
  children?: ReactNode;
}) {
  const box = headOnly ? PILL_BOX : FIGURE_BOX;
  const vb = viewBox ?? `${box.x} ${box.y} ${box.w} ${box.h}`;
  const patternId = `${clipId}-stripes`;
  const pattern = headOnly ? null : bodyPattern(outfit.body, t);
  const top = itemShapes("top", outfit.top, t);
  const fur = outfit.fur;
  const headTf = headOnly ? undefined : FIGURE_HEAD_TF;

  const defs = pattern ? (
    <Defs>
      <Pattern id={patternId} width={10} height={16} patternUnits="userSpaceOnUse">
        <Rect width={10} height={16} fill={pattern.light} />
        <Rect width={10} height={8} fill={pattern.dark} />
      </Pattern>
    </Defs>
  ) : null;
  const body = headOnly ? null : (
    <G transform={FIGURE_BODY_TF}>
      <Shapes shapes={baseShapes(t, fur)} />
      <Shapes shapes={itemShapes("bottom", outfit.bottom, t)} />
      <Shapes shapes={itemShapes("body", outfit.body, t, patternId)} />
      <Shapes shapes={pawsShapes(outfit.body, t, fur)} />
    </G>
  );
  const topItem = top.length ? (
    <G transform={`rotate(${topTilt(t, outfit.top)} ${TOP_PIVOT.x} ${TOP_PIVOT.y})`}>
      <Shapes shapes={top} />
    </G>
  ) : null;

  if (!eyeMotion) {
    return (
      <Svg width={width} height={height} viewBox={vb}>
        {defs}
        {body}
        <G transform={headTf}>
          {head === "none" ? null : <CatHead t={t} fur={fur} eyes={eyes} clipId={`${clipId}-head`} part={head} />}
          {children}
          {topItem}
        </G>
      </Svg>
    );
  }

  return (
    <View style={{ width, height }}>
      <Svg width={width} height={height} viewBox={vb} style={StyleSheet.absoluteFill}>
        {defs}
        {body}
        <G transform={headTf}>
          <CatHead t={t} fur={fur} clipId={`${clipId}-head`} part="under" />
        </G>
      </Svg>
      <MovingEyes motion={eyeMotion} width={width} height={height} viewBox={vb} headOnly={headOnly}>
        <Svg width={width} height={height} viewBox={vb}>
          <G transform={headTf}>
            <CatHead t={t} fur={fur} part="eyes" />
          </G>
        </Svg>
      </MovingEyes>
      <Svg width={width} height={height} viewBox={vb} style={StyleSheet.absoluteFill}>
        <G transform={headTf}>
          <CatHead t={t} fur={fur} part="over" />
          {children}
          {topItem}
        </G>
      </Svg>
    </View>
  );
});

/**
 * The eyes' layer, moved as a view: darting is a sideways shift of up to 6
 * head units each way, and a blink squashes it about the eyes' centre line,
 * as the old animated SVG matrix did, but without redrawing anything.
 */
function MovingEyes({
  motion,
  width,
  height,
  viewBox,
  headOnly,
  children,
}: {
  motion: EyeMotion;
  width: number;
  height: number;
  viewBox: string;
  headOnly: boolean;
  children: ReactNode;
}) {
  // Head units to layout units: the head transform's scale, then the
  // viewBox's fit into the view (react-native-svg's default, xMidYMid meet).
  const [, vy, vw, vh] = viewBox.split(/[\s,]+/).map(Number);
  const fit = Math.min(width / vw, height / vh);
  const scale = headOnly ? 1 : HEAD_SCALE;
  const ty = headOnly ? 0 : HEAD_TY;
  const unit = scale * fit;
  // The eyes' centre line, measured from the view's centre (the transform origin).
  const pivot = (height - vh * fit) / 2 + (scale * EYE_Y + ty - vy) * fit - height / 2;
  const { dart, blink } = motion;
  const style = useAnimatedStyle(() => ({
    transform: [
      { translateX: (-6 + dart.value * 12) * unit },
      { translateY: pivot },
      { scaleY: Math.max(0.02, 1 - blink.value) },
      { translateY: -pivot },
    ],
  }));
  return (
    <Animated.View pointerEvents="none" style={[StyleSheet.absoluteFill, style]}>
      {children}
    </Animated.View>
  );
}

function Shapes({ shapes }: { shapes: Shape[] }) {
  return (
    <>
      {shapes.map((s, i) => {
        // Props are named as react-native-svg props (see catshapes.ts).
        const p: unknown = s.props;
        switch (s.kind) {
          case "path":
            return <Path key={i} {...(p as PathProps)} />;
          case "circle":
            return <Circle key={i} {...(p as CircleProps)} />;
          case "ellipse":
            return <Ellipse key={i} {...(p as EllipseProps)} />;
          case "rect":
            return <Rect key={i} {...(p as RectProps)} />;
        }
      })}
    </>
  );
}
