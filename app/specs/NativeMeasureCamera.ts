// Codegen spec: control + state polling for the live measurement camera (MeasureCameraModule.kt).
import type { TurboModule } from 'react-native';
import { TurboModuleRegistry } from 'react-native';

export type MeasureState = {
  modelLoaded: boolean;
  modelError: string | null;
  recording: boolean;
  seconds: number;
  detected: boolean;
  confidence: number | null;
  tiltDeg: number | null;
  aiFps: number;
  error: string | null;
};

export interface Spec extends TurboModule {
  /** Text burned into the video header. Pass NaN for lat/lng/accuracy when there is no fix. */
  setInfo(poleId: string, lat: number, lng: number, accuracy: number): void;
  /** true = record with NO overlay (for 3D photogrammetry on the PC). */
  setClean(clean: boolean): void;
  /** Resolves once recording has started. */
  startRecording(): Promise<void>;
  /** Resolves with the saved video's content:// URI (Gallery → Movies/PoleCheck). */
  stopRecording(): Promise<string>;
  getState(): MeasureState;
}

export default TurboModuleRegistry.get<Spec>('NativeMeasureCamera');
