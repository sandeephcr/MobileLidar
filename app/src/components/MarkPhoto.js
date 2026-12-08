import { useState } from 'react';
import { Image, Pressable, StyleSheet } from 'react-native';
import Svg, { Circle, Line } from 'react-native-svg';
import { plumbDirectionAt } from '../lib/tilt';
import { C } from '../theme';

/**
 * Shows the captured photo; the worker taps the pole BASE then the pole TOP.
 * Overlay: orange = the pole as marked, cyan dashed = true vertical through the base.
 * The SVG uses the photo's own pixel coordinates (viewBox), so drawing needs no scaling.
 */
export default function MarkPhoto({ shot, points, onTap, cam }) {
  const [layoutW, setLayoutW] = useState(0);
  const { width: w, height: h } = shot;
  const [base, top] = points;

  const handlePress = (e) => {
    if (!layoutW) return;
    const s = w / layoutW; // image px per screen px (aspect ratio is locked, so uniform)
    onTap({ x: e.nativeEvent.locationX * s, y: e.nativeEvent.locationY * s });
  };

  let plumb = null;
  if (base) {
    const up = plumbDirectionAt(shot.gravity, base.x, base.y, cam);
    const len = top ? Math.hypot(top.x - base.x, top.y - base.y) : h * 0.6;
    plumb = { x2: base.x + up.x * len, y2: base.y + up.y * len };
  }
  const sw = Math.max(w, h) / 220;

  return (
    <Pressable onPress={handlePress} onLayout={(e) => setLayoutW(e.nativeEvent.layout.width)} style={[styles.box, { aspectRatio: w / h }]}>
      <Image source={{ uri: shot.uri }} style={StyleSheet.absoluteFill} resizeMode="stretch" />
      <Svg style={StyleSheet.absoluteFill} viewBox={`0 0 ${w} ${h}`} pointerEvents="none">
        {plumb && <Line x1={base.x} y1={base.y} x2={plumb.x2} y2={plumb.y2} stroke={C.plumb} strokeWidth={sw} strokeDasharray={`${sw * 4},${sw * 3}`} />}
        {base && top && <Line x1={base.x} y1={base.y} x2={top.x} y2={top.y} stroke={C.pole} strokeWidth={sw * 1.4} />}
        {points.map((p, i) => (
          <Circle key={i} cx={p.x} cy={p.y} r={sw * 4} fill="none" stroke={i === 0 ? '#facc15' : C.pole} strokeWidth={sw} />
        ))}
      </Svg>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  box: { width: '100%', backgroundColor: '#000' },
});
