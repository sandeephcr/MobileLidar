// Codegen spec: ARCore live point-cloud scanner (android/.../scan/ScanModule.kt).
import type { TurboModule } from 'react-native';
import { TurboModuleRegistry } from 'react-native';

export type ScanState = {
  tracking: string; // "tracking" | "paused:<reason>" | "stopped" | "starting"
  points: number;
  capturing: boolean;
  depthSupported: boolean;
  full: boolean;
  mode: string; // "closeup" | "street"
  keyframes: number;
  skipped: number;
  aiMs: number;
  /** Median relative error of the AI depth scale fit (street mode), NaN until the first keyframe. */
  fitError: number;
  message: string | null;
};

export interface Spec extends TurboModule {
  /** "supported" | "needs_install" | "unknown" | "unsupported:<reason>" */
  availability(): string;
  setCapturing(on: boolean): void;
  /** "closeup" (ARCore depth, ≤ ~5 m, 1 cm) or "street" (AI depth to ~25 m, 3 cm). Clears the cloud. */
  setMode(mode: string): void;
  reset(): void;
  setInfo(poleId: string, lat: number, lng: number, accuracy: number): void;
  /** Writes .pcd/.ply/.json; resolves with the metadata JSON (includes "base" path without extension). */
  save(): Promise<string>;
  getState(): ScanState;

  // ---- measurements in the 3D viewer currently on screen ----
  /** Removes the half-placed point, or else the last measurement. */
  measureUndo(): void;
  measureClear(): void;
  /** JSON: { pending: boolean, items: [{ a, b, distanceM, verticalM, horizontalM }] } */
  getMeasurements(): string;
  /** JSON: { status: 'idle'|'running'|'done'|'error', segments: [{ id, kind, color, points, sizeM }] } */
  getSegments(): string;
}

export default TurboModuleRegistry.get<Spec>('NativeScan');
