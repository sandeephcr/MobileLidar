// Inspection vocabulary and risk rules.
// Thresholds are PLACEHOLDERS — confirm against the utility's own maintenance standards before use.

export const TILT_WARN_DEG = 3;
export const TILT_CRITICAL_DEG = 7;

// Long-side field of view assumed for the phone's main camera (typical 24–28 mm equivalent lens).
export const CAMERA_LONG_FOV_DEG = 70;

// Warn the user when the camera is pitched this far up/down: perspective error grows off-centre.
export const MAX_GOOD_PITCH_DEG = 35;

export const POLE_TYPES = ['PSC concrete', 'PCC concrete', 'Steel tubular', 'Rail pole', 'Wooden', 'Lattice / structure', 'Other'];
export const VOLTAGES = ['LT (≤ 1 kV)', '11 kV', '33 kV', 'Telecom / other'];

export const DEFECTS = [
  { id: 'crack', label: 'Cracks / spalling', severity: 'warn' },
  { id: 'rebar', label: 'Exposed / corroded rebar', severity: 'critical' },
  { id: 'rust', label: 'Rust / corrosion', severity: 'warn' },
  { id: 'base', label: 'Base erosion / loose foundation', severity: 'critical' },
  { id: 'crossarm', label: 'Bent or broken cross-arm', severity: 'warn' },
  { id: 'insulator', label: 'Broken / missing insulator', severity: 'critical' },
  { id: 'sag', label: 'Low or sagging conductor', severity: 'critical' },
  { id: 'loose', label: 'Loose / dangling wires', severity: 'critical' },
  { id: 'earthing', label: 'Missing / broken earthing', severity: 'warn' },
  { id: 'stay', label: 'Missing / slack stay wire', severity: 'warn' },
  { id: 'vegetation', label: 'Vegetation touching lines', severity: 'warn' },
  { id: 'hooking', label: 'Illegal hooking (kunda)', severity: 'warn' },
];

export const RISK = {
  ok: { label: 'OK', color: '#15803d' },
  warn: { label: 'Needs attention', color: '#c2410c' },
  critical: { label: 'Critical', color: '#b91c1c' },
  unknown: { label: 'Incomplete', color: '#64748b' },
};

export function assessRisk(tiltDeg, defectIds) {
  const sev = defectIds.map((id) => DEFECTS.find((d) => d.id === id)?.severity);
  const t = tiltDeg == null ? null : Math.abs(tiltDeg);
  if (sev.includes('critical') || (t != null && t >= TILT_CRITICAL_DEG)) return 'critical';
  if (sev.includes('warn') || (t != null && t >= TILT_WARN_DEG)) return 'warn';
  if (t == null && defectIds.length === 0) return 'unknown';
  return 'ok';
}

// Google Maps needs an API key on Android. Set MAPS_API_KEY in android/gradle.properties,
// then flip this to true. While false the Map tab shows a summary instead of a map,
// because the Google Maps SDK crashes the app when the key is missing.
export const MAPS_ENABLED = false;
