// Run: npm test   (plain Node test runner — pure geometry, no device needed)
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { combineViews, deviceAngles, focalPx, poleTiltDeg } from '../src/lib/tilt.js';
import { assessRisk } from '../src/lib/config.js';

const W = 3000, H = 4000;
const cam = { cx: W / 2, cy: H / 2, f: focalPx(W, H, 70) };
const rad = (d) => (d * Math.PI) / 180;
const near = (a, b, tol = 0.05) => assert.ok(Math.abs(a - b) <= tol, `expected ${b}, got ${a}`);

// Project a camera-frame 3D point (device axes, camera looks along −z) to pixels.
const project = (P) => ({ x: cam.cx + (cam.f * P.x) / -P.z, y: cam.cy - (cam.f * P.y) / -P.z });
// Build a scene: world-up vector `up` in device frame, pole base at P0, length L along `dir`.
const scene = (up, P0, dir, L = 8) => {
  const g = { x: up.x * 9.81, y: up.y * 9.81, z: up.z * 9.81 };
  const top = { x: P0.x + dir.x * L, y: P0.y + dir.y * L, z: P0.z + dir.z * L };
  return { g, base: project(P0), top: project(top) };
};

test('upright phone, plumb pole → 0°', () => {
  const up = { x: 0, y: 1, z: 0 };
  const s = scene(up, { x: 0, y: -2, z: -10 }, up);
  near(poleTiltDeg(s.base, s.top, s.g, cam), 0);
});

test('pole leaning 5° to the right reads +5°', () => {
  const up = { x: 0, y: 1, z: 0 };
  const lean = { x: Math.sin(rad(5)), y: Math.cos(rad(5)), z: 0 };
  const s = scene(up, { x: 0, y: -2, z: -10 }, lean);
  near(poleTiltDeg(s.base, s.top, s.g, cam), 5);
});

test('phone rolled 12° does not create fake tilt', () => {
  const up = { x: -Math.sin(rad(12)), y: Math.cos(rad(12)), z: 0 };
  const s = scene(up, { x: 0.5, y: -2, z: -10 }, up);
  near(poleTiltDeg(s.base, s.top, s.g, cam), 0);
});

test('camera pitched up 30°, pole off-centre: perspective corrected', () => {
  const up = { x: 0, y: Math.cos(rad(30)), z: -Math.sin(rad(30)) };
  const s = scene(up, { x: 2.5, y: -3, z: -10 }, up);
  near(poleTiltDeg(s.base, s.top, s.g, cam), 0);
  // sanity: a naive "image vertical" comparison would report a large false lean here
  const naive = (Math.atan2(s.top.x - s.base.x, s.base.y - s.top.y) * 180) / Math.PI;
  assert.ok(Math.abs(naive) > 3, `naive error should be visible, got ${naive}`);
  near(deviceAngles(s.g).pitchDeg, 30, 0.01);
});

test('inverted gravity sign (Expo Android / some iOS) gives same answer', () => {
  const up = { x: 0, y: 1, z: 0 };
  const lean = { x: Math.sin(rad(4)), y: Math.cos(rad(4)), z: 0 };
  const s = scene(up, { x: 0, y: -2, z: -10 }, lean);
  const inv = { x: -s.g.x, y: -s.g.y, z: -s.g.z };
  near(poleTiltDeg(s.base, s.top, inv, cam), 4);
});

test('no sensor → assumes upright', () => {
  near(poleTiltDeg({ x: 100, y: 1000 }, { x: 100, y: 200 }, null, cam), 0);
});

test('two perpendicular views combine into true tilt', () => {
  // pole leaning 5° toward 45° azimuth → each view sees atan(tan5·cos45)
  const a = (Math.atan(Math.tan(rad(5)) * Math.SQRT1_2) * 180) / Math.PI;
  near(combineViews(a, -a), 5, 1e-9);
});

test('risk rules', () => {
  assert.equal(assessRisk(1, []), 'ok');
  assert.equal(assessRisk(4, []), 'warn');
  assert.equal(assessRisk(-8, []), 'critical');
  assert.equal(assessRisk(1, ['insulator']), 'critical');
  assert.equal(assessRisk(null, []), 'unknown');
  assert.equal(assessRisk(null, ['rust']), 'warn');
});
