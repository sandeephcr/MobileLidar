// Tilt geometry. Pure functions, no DOM — unit tested in test/tilt.test.mjs.
//
// Coordinate conventions
//   Device frame (W3C DeviceMotion): x → right edge, y → top edge, z → out of the screen toward the user.
//   `accelerationIncludingGravity` at rest points UP (reaction to gravity), e.g. ≈ (0, 9.81, 0) when the
//   phone is held upright in portrait on Android. Some iOS versions report the inverse; we normalise by
//   the sign of y, which is safe because inspections are always shot in upright portrait.
//   Image frame: pixels, u → right, v → down. The rear camera looks along device −z.

const DEG = 180 / Math.PI;

/** Unit "world-up" vector in the device frame, or null if no usable reading. */
export function upInDevice(g) {
  if (!g || !Number.isFinite(g.x) || !Number.isFinite(g.y)) return null;
  const z = Number.isFinite(g.z) ? g.z : 0;
  const s = g.y >= 0 ? 1 : -1; // handle platforms that report the inverted vector
  const n = Math.hypot(g.x, g.y, z);
  if (n < 1) return null; // free fall / garbage
  return { x: (s * g.x) / n, y: (s * g.y) / n, z: (s * z) / n };
}

/** How the phone is being held: roll = rotation in the screen plane, pitch = camera tilted up/down. */
export function deviceAngles(g) {
  const d = upInDevice(g);
  if (!d) return null;
  return {
    rollDeg: Math.atan2(d.x, d.y) * DEG,
    // positive = camera pointing above the horizon
    pitchDeg: Math.atan2(-d.z, Math.hypot(d.x, d.y)) * DEG,
  };
}

/** Focal length in pixels from an assumed field of view across the image's long side. */
export function focalPx(width, height, longSideFovDeg = 70) {
  return Math.max(width, height) / 2 / Math.tan(longSideFovDeg / 2 / DEG);
}

/**
 * Image-space direction of a true vertical line passing through pixel (u, v).
 * Accounts for perspective when the camera is pitched up to fit the pole in frame:
 * world verticals then converge toward a vanishing point instead of staying parallel.
 * Returns a unit vector in pixel coordinates (v grows downward, so "up" has negative y).
 */
export function plumbDirectionAt(g, u, v, cam) {
  const d = upInDevice(g) ?? { x: 0, y: 1, z: 0 }; // no sensor → assume phone upright
  const { cx, cy, f } = cam;
  const x = d.x + ((u - cx) * d.z) / f;
  const y = -d.y + ((v - cy) * d.z) / f;
  const n = Math.hypot(x, y) || 1;
  return { x: x / n, y: y / n };
}

/**
 * Signed apparent tilt of the pole in this view, in degrees.
 * 0 = plumb. Positive = top leans to the RIGHT of the photo, negative = to the LEFT.
 */
export function poleTiltDeg(base, top, g, cam) {
  const up = plumbDirectionAt(g, base.x, base.y, cam);
  const px = top.x - base.x;
  const py = top.y - base.y;
  if (Math.hypot(px, py) < 1) return null;
  const cross = up.x * py - up.y * px;
  const dot = up.x * px + up.y * py;
  return Math.atan2(cross, dot) * DEG;
}

/**
 * Combine apparent tilts from two views taken ~90° apart around the pole
 * into the true 3D tilt magnitude. One view alone underestimates tilt when the
 * pole leans toward or away from the camera.
 */
export function combineViews(tiltA, tiltB) {
  const a = Math.tan(tiltA / DEG);
  const b = Math.tan(tiltB / DEG);
  return Math.atan(Math.hypot(a, b)) * DEG;
}
