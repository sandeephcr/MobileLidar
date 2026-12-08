// Renders a binary PLY point cloud (e.g. COLMAP fused.ply) to PNG previews from several angles.
// Usage: node render_preview.mjs <cloud.ply> <outPrefix>
// Needs the "sharp" package (only used to write PNGs).
import fs from 'node:fs';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const sharp = require(process.env.SHARP_PATH || 'sharp');

const [, , plyPath, outPrefix] = process.argv;
const buf = fs.readFileSync(plyPath);
const headerEnd = buf.indexOf('\n', buf.indexOf('end_header')) + 1; // works for LF and CRLF headers
const header = buf.slice(0, headerEnd).toString('ascii').split('\n');
const sizes = { float: 4, float32: 4, double: 8, uchar: 1, uint8: 1, char: 1, int: 4, int32: 4, uint: 4, short: 2, ushort: 2 };
let count = 0;
const props = [];
let inVertex = false;
for (const line of header) {
  const p = line.trim().split(/\s+/);
  if (p[0] === 'element') { inVertex = p[1] === 'vertex'; if (inVertex) count = +p[2]; }
  else if (p[0] === 'property' && inVertex) props.push({ type: p[1], name: p[2] });
}
if (!header.some((l) => l.includes('binary_little_endian'))) throw new Error('only binary_little_endian PLY supported');
let stride = 0;
const off = {};
for (const pr of props) { off[pr.name] = { o: stride, t: pr.type }; stride += sizes[pr.type]; }
const dv = new DataView(buf.buffer, buf.byteOffset + headerEnd);
const rd = (base, f) => {
  const { o, t } = off[f];
  if (t.startsWith('float')) return dv.getFloat32(base + o, true);
  if (t === 'double') return dv.getFloat64(base + o, true);
  return dv.getUint8(base + o);
};
const P = new Float32Array(count * 3);
const C = new Uint8Array(count * 3);
const hasColor = 'red' in off;
for (let i = 0; i < count; i++) {
  const b = i * stride;
  P[i * 3] = rd(b, 'x'); P[i * 3 + 1] = rd(b, 'y'); P[i * 3 + 2] = rd(b, 'z');
  if (hasColor) { C[i * 3] = rd(b, 'red'); C[i * 3 + 1] = rd(b, 'green'); C[i * 3 + 2] = rd(b, 'blue'); }
  else { C[i * 3] = 255; C[i * 3 + 1] = 215; C[i * 3 + 2] = 0; }
}
// Robust centre/extent (ignore far outliers): 2nd–98th percentile per axis.
const pct = (axis, q) => { const a = []; for (let i = 0; i < count; i += Math.max(1, (count / 20000) | 0)) a.push(P[i * 3 + axis]); a.sort((x, y) => x - y); return a[Math.floor(q * (a.length - 1))]; };
const lo = [0, 1, 2].map((k) => pct(k, 0.02)); const hi = [0, 1, 2].map((k) => pct(k, 0.98));
const ctr = lo.map((v, k) => (v + hi[k]) / 2);
const ext = Math.max(...hi.map((v, k) => v - lo[k])) || 1;

const W = 900, H = 900;
async function render(yawDeg, pitchDeg, name) {
  const img = Buffer.alloc(W * H * 3, 12); // dark background
  const zb = new Float32Array(W * H).fill(Infinity);
  const yaw = (yawDeg * Math.PI) / 180, pitch = (pitchDeg * Math.PI) / 180;
  const cy = Math.cos(yaw), sy = Math.sin(yaw), cp = Math.cos(pitch), sp = Math.sin(pitch);
  const scale = (W * 0.8) / ext;
  for (let i = 0; i < count; i++) {
    let x = P[i * 3] - ctr[0], y = P[i * 3 + 1] - ctr[1], z = P[i * 3 + 2] - ctr[2];
    // COLMAP: x right, y DOWN, z forward (first camera). Rotate about y (yaw), then x (pitch).
    const x1 = cy * x + sy * z, z1 = -sy * x + cy * z;
    const y2 = cp * y - sp * z1, z2 = sp * y + cp * z1;
    const u = Math.round(W / 2 + x1 * scale), v = Math.round(H / 2 + y2 * scale);
    for (let du = 0; du < 2; du++) for (let dv2 = 0; dv2 < 2; dv2++) {
      const uu = u + du, vv = v + dv2;
      if (uu < 0 || vv < 0 || uu >= W || vv >= H) continue;
      const k = vv * W + uu;
      if (z2 < zb[k]) { zb[k] = z2; img[k * 3] = C[i * 3]; img[k * 3 + 1] = C[i * 3 + 1]; img[k * 3 + 2] = C[i * 3 + 2]; }
    }
  }
  await sharp(img, { raw: { width: W, height: H, channels: 3 } }).png().toFile(`${outPrefix}_${name}.png`);
}
await render(0, 0, 'front');
await render(45, -20, 'angle');
await render(90, 0, 'side');
await render(0, -80, 'top');
console.log(`${count} points rendered -> ${outPrefix}_{front,angle,side,top}.png`);
